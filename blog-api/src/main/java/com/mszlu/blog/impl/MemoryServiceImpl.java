package com.mszlu.blog.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mszlu.blog.dao.mapper.MemoryMapper;
import com.mszlu.blog.dao.mapper.DocumentChunkMapper;
import com.mszlu.blog.dao.pojo.Memory;
import com.mszlu.blog.dao.pojo.DocumentChunk;
import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.service.MemoryService;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.service.ai.AiTraceRecorder;
import com.mszlu.blog.service.ai.ChunkMeta;
import com.mszlu.blog.service.ai.ChunkReusePlanner;
import com.mszlu.blog.service.ai.DiaryChunker;
import com.mszlu.blog.service.ai.PromptBuilder;
import com.mszlu.blog.service.ai.TokenEstimator;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorHit;
import com.mszlu.blog.service.vector.VectorQuery;
import com.mszlu.blog.service.vector.VectorRecord;
import com.mszlu.blog.service.vector.VectorStore;
import com.mszlu.blog.utils.UserThreadLocal;
import com.mszlu.blog.vo.ContextChunk;
import com.mszlu.blog.vo.RagMetrics;
import com.mszlu.blog.vo.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.AbstractMap;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Slf4j
public class MemoryServiceImpl implements MemoryService {

    /** 拼进 prompt 的记忆上限，防止 token 膨胀 */
    private static final int MAX_CONTEXT_MEMORIES = 15;

    // ================= P1/P2：向量检索抽象 + 重排参数 =================
    // 相似度阈值、时间衰减、召回上限与向量缓存均下沉到 VectorStore 实现
    @Value("${rag.quota.memory:0.4}")
    private double memoryQuota;
    
    @Value("${rag.quota.diary:0.4}")
    private double diaryQuota;
    
    @Value("${rag.quota.lore:0.2}")
    private double loreQuota;

    /**
     * 拼进 prompt 的参考资料 token 上限（三个来源合计）。&le;0 表示不限制。
     *
     * <p>在它之前唯一的限制是「最多几条」——5 条分片可能只有 300 token，
     * 也可能因为某条记忆特别长而到 3000。按条数限流在长文本上等于没有上限。
     * 默认 1200 留足余量：正常一次召回约 300–600 token，不会误杀；
     * 真正拦住的是「一条记忆写了 2000 字」这种情况，而它恰好最该被截。
     */
    @Value("${rag.context.token-budget:1200}")
    private int contextTokenBudget;

    @Autowired
    private MemoryMapper memoryMapper;
    @Autowired
    private DocumentChunkMapper chunkMapper;
    @Autowired
    private VectorStore vectorStore;
    @Autowired
    private AiClient aiClient;
    @Autowired
    private AiTraceRecorder aiTraceRecorder;

    @Override
    public List<Memory> getRelevant(String userId, String userContent) {
        boolean owner = aiTraceRecorder.begin("memory_retrieval", userId, null);
        boolean ok = false;
        try {
            List<Memory> result = doGetRelevant(userId, userContent);
            ok = true;
            return result;
        } finally {
            if (owner) {
                aiTraceRecorder.end(ok, null);
            }
        }
    }

    private List<Memory> doGetRelevant(String userId, String userContent) {
        long startMs = System.currentTimeMillis();
        // 用 LinkedHashMap 按插入顺序去重（key = memory id）
        Map<String, Memory> picked = new LinkedHashMap<>();
        // 向量命中项的融合分：只用于最终排序/截断，非向量来源不参与打分
        Map<String, Double> vectorScores = new HashMap<>();

        // 1. open 的 promise/event 全取 —— 未完结的事，是"翻旧账"的素材
        LambdaQueryWrapper<Memory> openWrapper = new LambdaQueryWrapper<>();
        openWrapper.eq(Memory::getUserId, userId);
        openWrapper.eq(Memory::getStatus, "open");
        openWrapper.in(Memory::getType, Arrays.asList("promise", "event"));
        openWrapper.orderByDesc(Memory::getImportance);
        openWrapper.last("limit 10");
        for (Memory m : memoryMapper.selectList(openWrapper)) {
            picked.put(m.getId(), m);
        }

        // 2. RAG：当前消息向量化，交给 VectorStore 取 Top 8（内部含缓存 + 时间衰减 × 重要性融合）
        boolean vectorHit = false;
        List<Map<String, Object>> traceHits = new ArrayList<>();
        if (userContent != null && !userContent.isEmpty()) {
            float[] queryVec = aiClient.embed(userContent, userId);
            if (queryVec != null) {
                List<VectorHit> hits = vectorStore.search(
                        VectorQuery.of(VectorCollection.MEMORY, userId, queryVec, 8));
                for (VectorHit hit : hits) {
                    picked.putIfAbsent(hit.getId(), hit.getMemory());
                    vectorScores.put(hit.getId(), hit.getScore());
                    vectorHit = true;
                    Map<String, Object> traceHit = new LinkedHashMap<>();
                    traceHit.put("source", "memory");
                    traceHit.put("score", hit.getScore());
                    traceHit.put("content", hit.getMemory() == null ? null : hit.getMemory().getContent());
                    traceHits.add(traceHit);
                }
                aiTraceRecorder.retrieval("记忆向量检索", userContent, 8, traceHits, startMs,
                        "collection=MEMORY");
            }
        }

        // 3. 向量 0 命中时的降级：按剩余槽位取关键词命中，只捞 open 记忆
        if (!vectorHit && userContent != null) {
            for (String keyword : extractKeywords(userContent)) {
                int remaining = MAX_CONTEXT_MEMORIES - picked.size();
                if (remaining <= 0) {
                    break;
                }
                LambdaQueryWrapper<Memory> kw = new LambdaQueryWrapper<>();
                kw.eq(Memory::getUserId, userId);
                kw.eq(Memory::getStatus, "open");
                kw.like(Memory::getContent, keyword);
                kw.last("limit " + Math.min(3, remaining));
                for (Memory m : memoryMapper.selectList(kw)) {
                    picked.putIfAbsent(m.getId(), m);
                }
            }
        }

        // 4. 兜底：importance 最高的几条，保证 AI 至少"记得点什么"
        if (picked.size() < 5) {
            LambdaQueryWrapper<Memory> top = new LambdaQueryWrapper<>();
            top.eq(Memory::getUserId, userId);
            top.eq(Memory::getStatus, "open");
            top.orderByDesc(Memory::getImportance);
            top.last("limit 5");
            for (Memory m : memoryMapper.selectList(top)) {
                picked.putIfAbsent(m.getId(), m);
            }
        }

        List<Memory> result = new ArrayList<>(picked.values());
        // 截断前先排序：向量命中按融合分倒序排在最前，其余来源保持插入顺序排在后面，
        // 这样 15 条上限砍掉的是尾部（最低分/无分）条目，而不是最后插入的条目
        result.sort((a, b) -> {
            Double sa = vectorScores.get(a.getId());
            Double sb = vectorScores.get(b.getId());
            if (sa == null && sb == null) return 0;
            if (sa == null) return 1;
            if (sb == null) return -1;
            return Double.compare(sb, sa);
        });
        
        // P2：提取检索指标（召回数/耗时/向量命中），记日志供监控
        RagMetrics metrics = extractMetrics(startMs, result.size(), vectorHit, userContent);
        log.info("RAG检索完成: userId={}, recalled={}, elapsed={}ms, vectorHit={}", 
                 userId, metrics.getTotalRecalled(), metrics.getElapsedMs(), metrics.isVectorHit());
        
        return result.size() > MAX_CONTEXT_MEMORIES
                ? result.subList(0, MAX_CONTEXT_MEMORIES) : result;
    }

    /** P1 重排：把 searchContext 的全量 scored 列表按 分源配额 × 时间衰减 × 重要性融合 重新组装 */
    /**
     * 日记分片的位置文案：「《雪》第 2 段」。
     *
     * <p>段序只在能确定时才写。迁移前的历史分片 seqInDoc 为 NULL，
     * 此时退化成「《雪》里写过」——不知道就说不知道，不要编一个 0 段。
     */
    private String diaryLabel(DocumentChunk c) {
        StringBuilder sb = new StringBuilder();
        sb.append(c.getTitle() != null ? "《" + c.getTitle() + "》" : "日记");
        if (c.getSeqInDoc() != null) {
            sb.append("第").append(c.getSeqInDoc() + 1).append("段");
        }
        return sb.append("里写过").toString();
    }

    /** 设定分片的章节文案。来源名由 sourceLabel 提供，这里只补章节，避免「设定·设定」重复 */
    private String loreLabel(DocumentChunk c) {
        String heading = c.getHeadingPath();
        return (heading == null || heading.isBlank()) ? null : "章节「" + heading + "」";
    }

    /** 分片 token：优先用写入时算好的，历史数据没存过就现算 */
    private int chunkTokens(DocumentChunk c) {
        return (c.getTokenCount() != null && c.getTokenCount() > 0)
                ? c.getTokenCount() : TokenEstimator.of(c.getContent());
    }

    /**
     * 按 token 预算截断召回结果。
     *
     * <p>保留第一条是刻意的：即使单条就超预算，也应该给模型至少一条参考资料，
     * 而不是因为「装不下」返回空——空结果的代价（模型完全不知道相关往事）
     * 远大于多花几百 token。
     */
    private List<ContextChunk> fitTokenBudget(List<ContextChunk> chunks) {
        if (chunks == null || chunks.isEmpty() || contextTokenBudget <= 0) {
            return chunks == null ? new ArrayList<>() : chunks;
        }
        List<ContextChunk> out = new ArrayList<>(chunks.size());
        int used = 0;
        int trimmed = 0;
        for (ContextChunk c : chunks) {
            int t = c.getTokenCount() > 0 ? c.getTokenCount() : TokenEstimator.of(c.getText());
            if (!out.isEmpty() && used + t > contextTokenBudget) {
                trimmed++;
                continue;
            }
            out.add(c);
            used += t;
        }
        if (trimmed > 0) {
            log.info("参考资料超出 token 预算，截掉 {} 条（{} token / 上限 {}）",
                    trimmed, used, contextTokenBudget);
        }
        return out;
    }

    private List<ContextChunk> reRank(List<Map.Entry<ContextChunk, Double>> scored, int limit) {
        if (scored == null || scored.isEmpty()) return new ArrayList<>();

        int cap = Math.max(1, limit);
        int memQuota;
        int diaQuota;
        int lorQuota;
        if (cap <= 2) {
            // 小配额优先保证 lore 至少 1 条，剩余给 memory
            memQuota = cap - 1;
            diaQuota = 0;
            lorQuota = 1;
        } else {
            // 用 floor 而非 ceil：避免 memory+diary 把槽位吃满，导致 lore 恒为 0
            memQuota = (int) Math.floor(cap * memoryQuota);
            diaQuota = (int) Math.floor(cap * diaryQuota);
            lorQuota = Math.max(1, cap - memQuota - diaQuota);
        }

        List<Map.Entry<ContextChunk, Double>> mem = new ArrayList<>();
        List<Map.Entry<ContextChunk, Double>> dia = new ArrayList<>();
        List<Map.Entry<ContextChunk, Double>> lor = new ArrayList<>();

        for (Map.Entry<ContextChunk, Double> e : scored) {
            String src = e.getKey().getSource();
            if ("memory".equals(src)) mem.add(e);
            else if ("diary".equals(src)) dia.add(e);
            else lor.add(e);
        }

        mem.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        dia.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        lor.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));

        List<ContextChunk> out = new ArrayList<>();
        int mi = 0, di = 0, li = 0;

        // 先按分源配额取
        for (int i = 0; i < memQuota && mi < mem.size() && out.size() < cap; i++) {
            out.add(mem.get(mi++).getKey());
        }
        for (int i = 0; i < diaQuota && di < dia.size() && out.size() < cap; i++) {
            out.add(dia.get(di++).getKey());
        }
        for (int i = 0; i < lorQuota && li < lor.size() && out.size() < cap; i++) {
            out.add(lor.get(li++).getKey());
        }

        // 某个源为空时用其余源补齐，保证返回条数尽量接近 limit
        while (out.size() < cap && (mi < mem.size() || di < dia.size() || li < lor.size())) {
            if (mi < mem.size()) out.add(mem.get(mi++).getKey());
            else if (di < dia.size()) out.add(dia.get(di++).getKey());
            else if (li < lor.size()) out.add(lor.get(li++).getKey());
        }

        // 配额只决定「谁入选」；入选后统一按 score 倒序输出，避免低分记忆排在高分日记前面
        out.sort(Comparator.comparingDouble(ContextChunk::getScore).reversed());
        return out;
    }

    @Override
    @Async("aiExecutor")
    public void extractAsync(String userId, String userContent, String aiReply) {
        doExtract(userId, PromptBuilder.memoryExtract(userContent, aiReply), "对话");
    }

    @Override
    @Async("aiExecutor")
    public void extractDiaryAsync(String userId, String diaryContent) {
        if (diaryContent == null || diaryContent.trim().isEmpty()) return;
        // 日记可能较长，提取时只送前 1500 字（与情绪分析一致）
        String snippet = diaryContent.length() > 1500 ? diaryContent.substring(0, 1500) : diaryContent;
        doExtract(userId, PromptBuilder.memoryExtractDiary(snippet), "日记");
    }

    /** 记忆提取公共流程：按 prompt 让 AI 抽 JSON → 入库 → 顺手向量化；任何失败都不影响主流程 */
    private void doExtract(String userId, String prompt, String source) {
        try {
            String json = aiClient.chat(
                    Arrays.asList(new AiMessage("user", prompt)), true, aiClient.getModel(), userId);
            if (json == null) {
                return;
            }
            JSONArray memories = JSON.parseObject(json).getJSONArray("memories");
            if (memories == null) {
                return;
            }
            for (int i = 0; i < memories.size(); i++) {
                JSONObject item = memories.getJSONObject(i);
                Memory memory = new Memory();
                memory.setUserId(userId);
                memory.setContent(item.getString("content"));
                memory.setType(item.getString("type"));
                memory.setStatus("open");
                memory.setImportance(item.getIntValue("importance"));
                memory.setCreateDate(System.currentTimeMillis());
                // 顺手向量化（失败不影响记忆入库，下次 reindex 可补）
                float[] vec = aiClient.embed(memory.getContent(), userId);
                if (vec != null) memory.setEmbedding(JSON.toJSONString(vec));
                memoryMapper.insert(memory);
            }
            // 这里不整片失效：新记忆是新 id，缓存里本来就没有它。
            // 摘整片只会让下一轮检索把上千行向量重新解析（400ms+），却什么都换不到。
        } catch (Exception e) {
            // 记忆提取失败只记日志，绝不影响主流程
            log.error("{}记忆提取失败, userId={}", source, userId, e);
        }
    }

    @Override
    public void markMentioned(List<Memory> memories) {
        long now = System.currentTimeMillis();
        for (Memory m : memories) {
            Memory update = new Memory();
            update.setLastMentionedTime(now);
            LambdaQueryWrapper<Memory> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(Memory::getId, m.getId());
            memoryMapper.update(update, wrapper);
        }
        // 只改了 lastMentionedTime，向量一个 bit 没动。时间衰减是拿每次查出来的行现算的，
        // 缓存里存的只是向量本身——所以这里没有需要失效的东西。
    }

    @Override
    public Result listOpen() {
        SysUser user = UserThreadLocal.get();
        LambdaQueryWrapper<Memory> wrapper = new LambdaQueryWrapper<>();
        // 只查展示字段：embedding 是 1024 维向量的 JSON 文本，单条约 10KB，
        // 而前端只用 content/createDate/id。查全列会让返回体积放大上百倍，
        // 日记页每次加载都预热调用这个接口（4s 超时），是「铭记加载慢」的主因。
        wrapper.select(Memory::getId, Memory::getUserId, Memory::getContent, Memory::getType,
                Memory::getStatus, Memory::getImportance, Memory::getLastMentionedTime,
                Memory::getCreateDate);
        wrapper.eq(Memory::getUserId, user.getId());
        wrapper.eq(Memory::getStatus, "open");
        wrapper.orderByDesc(Memory::getImportance);
        return Result.success(memoryMapper.selectList(wrapper));
    }

    @Override
    public Result resolve(String memoryId) {
        SysUser user = UserThreadLocal.get();
        Memory update = new Memory();
        update.setStatus("resolved");
        LambdaQueryWrapper<Memory> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Memory::getId, memoryId);
        wrapper.eq(Memory::getUserId, user.getId()); // 防越权
        memoryMapper.update(update, wrapper);
        // status 是展示/过滤字段，检索侧的相似度只看向量；向量没变就不动缓存
        return Result.success(null);
    }

    @Override
    public Result reindex() {
        SysUser user = UserThreadLocal.get();
        LambdaQueryWrapper<Memory> qw = new LambdaQueryWrapper<>();
        qw.eq(Memory::getUserId, user.getId());
        qw.isNull(Memory::getEmbedding);
        int done = 0;
        for (Memory m : memoryMapper.selectList(qw)) {
            float[] vec = aiClient.embed(m.getContent(), user.getId());
            if (vec != null) {
                vectorStore.upsert(VectorRecord.forMemory(m.getId(), user.getId(), vec));
                done++;
            }
        }
        // 每条 upsert 内部已经按 recordId 精确摘掉了自己那条，不用再整片清
        return Result.success(done);
    }

    // ================= 日记分片：保存日记后建"日记知识库" =================
    /**
     * 单篇日记最多切几片。
     *
     * <p>原值是硬编码的 8（约 880 字），且切割循环里一旦攒够就直接 return——
     * 长日记的后半段从来没进过知识库，也不留一行日志。这里提到 24（约 2600 字）
     * 覆盖绝大多数日记；仍超限时 {@link DiaryChunker} 会打 WARN 带上被丢弃的字数。
     * 具体切分与上限逻辑在 DiaryChunker，此处只负责把配置传进去。
     */
    @Value("${rag.chunk.max-per-diary:24}")
    private int maxChunksPerDiary;
    /** 同一篇日记的「替换分片 / 删除分片」互斥，固定数量避免锁对象无限增长 */
    private static final Object[] DIARY_LOCKS = new Object[64];
    /**
     * 已删除日记的墓碑：拦住删除之后才被调度执行的异步分片任务。
     * 日记 id 为插入时生成、永不复用，因此墓碑常驻进程内、不设过期——
     * 一旦按时间过期，积压超过该时长的异步任务就会把已删日记的分片重新写回去。
     * 条目数只与「删除过的日记数」同阶，每个仅一个 id 字符串。
     */
    private static final Set<String> DELETED_DIARIES = ConcurrentHashMap.newKeySet();

    static {
        for (int i = 0; i < DIARY_LOCKS.length; i++) {
            DIARY_LOCKS[i] = new Object();
        }
    }

    private static Object diaryLock(String diaryId) {
        return DIARY_LOCKS[Math.floorMod(diaryId.hashCode(), DIARY_LOCKS.length)];
    }

    @Override
    @Async("aiExecutor")
    public void chunkDiary(String userId, String diaryId, String title, String content) {
        boolean traceOwner = aiTraceRecorder.begin("diary_index", userId, title);
        boolean failed = false;
        try {
            if (diaryId == null) return;
            List<VectorRecord> records = new ArrayList<>();
            // 阶段一：先全部嵌入成功；任一失败直接放弃，旧分片保持不动
            if (content != null && content.trim().length() >= 20) {
                String prefix = title != null ? title + "：" : "";
                List<String> pieces = DiaryChunker.chunk(content, maxChunksPerDiary);
                List<ChunkMeta> metas = new ArrayList<>(pieces.size());
                for (int i = 0; i < pieces.size(); i++) {
                    metas.add(ChunkMeta.of(pieces.get(i), prefix + pieces.get(i), null, i));
                }

                // 改动日记的一个错别字，原先要重算全篇 8 片向量。按指纹复用后只重算真正变了的那片。
                // 迁移前写入的历史分片没有 contentHash，首次重存仍会全量重算——收益从第二次保存开始。
                ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(metas, loadExistingChunks(userId, diaryId));
                int reused = 0;
                long now = System.currentTimeMillis();
                for (ChunkReusePlanner.Step step : plan.steps()) {
                    ChunkMeta meta = step.meta();
                    float[] vec = step.reusable() ? parseVector(step.reusableEmbedding()) : null;
                    if (vec != null) {
                        reused++;
                    } else {
                        // 复用分支里 vec 为 null 只有两种可能：没有可复用的旧向量，或旧向量 JSON 坏了。
                        // 后者绝不能当成「空向量入库」——那会让这条分片永远检索不到，且看起来一切正常。
                        vec = aiClient.embed(meta.embedText(), userId);
                        if (vec == null) {
                            log.warn("日记分片嵌入失败，保留旧分片 diaryId={}", diaryId);
                            return;
                        }
                    }
                    records.add(VectorRecord.forChunk(VectorCollection.DIARY, userId, "diary",
                            diaryId, title, meta.content(), now, vec,
                            meta.headingPath(), meta.contentHash(), meta.tokenCount(), meta.seqInDoc()));
                }
                if (reused > 0) {
                    log.info("日记分片复用向量 diaryId={} 复用 {}/{} 片，省 {} 次嵌入调用",
                            diaryId, reused, metas.size(), reused);
                }
            }
            // 阶段二：与删除互斥地替换；日记已删除则不再回写
            synchronized (diaryLock(diaryId)) {
                if (DELETED_DIARIES.contains(diaryId)) return;
                vectorStore.delete(VectorCollection.DIARY, userId, diaryId);
                for (VectorRecord record : records) {
                    vectorStore.upsert(record);
                }
            }
        } catch (Exception e) {
            failed = true;
            log.error("日记分片失败, diaryId={}", diaryId, e);
        } finally {
            // 分片是「先删这篇旧分片、再插入新 id」，旧 id 不会再被查到、新 id 天然 miss，
            // 所以缓存不需要任何动作；这里以前整片清，等于每存一次日记就让下轮对话多付 400ms。
            if (traceOwner) {
                aiTraceRecorder.end(!failed, null);
            }
        }
    }

    @Override
    public void deleteDiaryChunks(String userId, String diaryId) {
        if (userId == null || diaryId == null) return;
        synchronized (diaryLock(diaryId)) {
            vectorStore.delete(VectorCollection.DIARY, userId, diaryId);
            DELETED_DIARIES.add(diaryId);
        }
        // 行已经删了，缓存里那几个 id 再也不会被查到（检索是按库里查出的行去取向量），
        // 留着只是占点内存，等 TTL 自然过期即可
    }

    /**
     * 取这篇日记现有的分片，用于判断哪些可以复用向量。
     *
     * <p>查库失败只降级为「全部重算」而不是让整次分片失败：分片的价值在于内容进得了知识库，
     * 少省几次嵌入调用不值得拿它去换。
     */
    private List<DocumentChunk> loadExistingChunks(String userId, String diaryId) {
        try {
            LambdaQueryWrapper<DocumentChunk> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(DocumentChunk::getUserId, userId)
                   .eq(DocumentChunk::getSource, "diary")
                   .eq(DocumentChunk::getRefId, diaryId);
            List<DocumentChunk> list = chunkMapper.selectList(wrapper);
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            log.warn("读取旧分片失败，本次全量重算 diaryId={}", diaryId, e);
            return new ArrayList<>();
        }
    }

    /** 旧向量反序列化；数据坏了返回 null，调用方会走重新嵌入，不会写入空向量 */
    private float[] parseVector(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            float[] v = JSON.parseObject(json, float[].class);
            return (v == null || v.length == 0) ? null : v;
        } catch (Exception e) {
            log.warn("旧分片向量解析失败，改为重新嵌入");
            return null;
        }
    }

    // ================= RAG 统一检索工具 =================
    @Override
    public List<ContextChunk> searchContext(String userId, String query, int limit) {
        boolean owner = aiTraceRecorder.begin("rag_retrieval", userId, query);
        boolean ok = false;
        try {
            List<ContextChunk> result = doSearchContext(userId, query, limit);
            ok = true;
            return result;
        } finally {
            if (owner) {
                aiTraceRecorder.end(ok, null);
            }
        }
    }

    private List<ContextChunk> doSearchContext(String userId, String query, int limit) {
        long startedAt = System.currentTimeMillis();
        float[] qv = aiClient.embed(query, userId);
        if (qv == null) return new ArrayList<>();

        List<Map.Entry<ContextChunk, Double>> scored = new ArrayList<>();

        // 源1：记忆 —— sim × 时间衰减 × 重要性融合（由 VectorStore 实现）
        for (VectorHit hit : vectorStore.search(VectorQuery.of(VectorCollection.MEMORY, userId, qv, 0))) {
            Memory mem = hit.getMemory();
            double finalScore = hit.getScore();
            scored.add(new AbstractMap.SimpleEntry<>(
                    new ContextChunk("memory", mem.getContent(),
                            org.apache.commons.lang3.time.DateFormatUtils.format(mem.getCreateDate(), "M月d日记下的事"),
                            finalScore, TokenEstimator.of(mem.getContent())),
                    finalScore));
        }

        // 源2：日记分片 —— sim × 时间衰减
        for (VectorHit hit : vectorStore.search(VectorQuery.of(VectorCollection.DIARY, userId, qv, 0))) {
            DocumentChunk c = hit.getChunk();
            double finalScore = hit.getScore();
            scored.add(new AbstractMap.SimpleEntry<>(
                    new ContextChunk("diary", c.getContent(), diaryLabel(c), finalScore,
                            chunkTokens(c)),
                    finalScore));
        }

        // 源3：Celeste 公共设定知识库（userId 为空，source=lore）—— sim 直接用，公共设定不随时间过时
        for (VectorHit hit : vectorStore.search(VectorQuery.of(VectorCollection.LORE, null, qv, 0))) {
            DocumentChunk c = hit.getChunk();
            double finalScore = hit.getScore();
            scored.add(new AbstractMap.SimpleEntry<>(
                    new ContextChunk("lore", c.getContent(), loreLabel(c), finalScore,
                            chunkTokens(c)),
                    finalScore));
        }

        // P1 新：分源配额重排（memory 40% / diary 40% / lore 20%）
        List<Map<String, Object>> traceHits = new ArrayList<>();
        for (Map.Entry<ContextChunk, Double> entry : scored) {
            ContextChunk chunk = entry.getKey();
            Map<String, Object> traceHit = new LinkedHashMap<>();
            traceHit.put("source", chunk.getSource());
            traceHit.put("score", entry.getValue());
            traceHit.put("content", chunk.getText());
            traceHits.add(traceHit);
        }
        List<ContextChunk> ranked = fitTokenBudget(reRank(scored, limit));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("memory", scored.stream().filter(e -> "memory".equals(e.getKey().getSource())).count());
        meta.put("diary", scored.stream().filter(e -> "diary".equals(e.getKey().getSource())).count());
        meta.put("lore", scored.stream().filter(e -> "lore".equals(e.getKey().getSource())).count());
        meta.put("returned", ranked.size());
        meta.put("tokenBudget", contextTokenBudget);
        meta.put("tokens", ranked.stream().mapToInt(c -> c.getTokenCount() > 0
                ? c.getTokenCount() : TokenEstimator.of(c.getText())).sum());
        aiTraceRecorder.retrieval("RAG 混合检索", query, limit, traceHits, startedAt, meta);
        return ranked;
    }

    /** 最简 2-gram 关键词提取：连续中文/英文段切成长度 2 的片 */
    private List<String> extractKeywords(String content) {
        List<String> keywords = new ArrayList<>();
        String cleaned = content.replaceAll("[\\p{P}\\s]", "");
        for (int i = 0; i + 2 <= cleaned.length() && keywords.size() < 5; i += 2) {
            keywords.add(cleaned.substring(i, i + 2));
        }
        return keywords;
    }

    /**
     * P2 新增：提取检索指标，用于监控和调优。
     * @param startMs 检索开始时间戳
     * @param recalledCount 召回记录数
     * @param vectorHit 是否命中向量检索
     * @param query 查询文本
     */
    private RagMetrics extractMetrics(long startMs, int recalledCount, boolean vectorHit, String query) {
        RagMetrics m = new RagMetrics();
        m.setTotalRecalled(recalledCount);
        m.setElapsedMs(System.currentTimeMillis() - startMs);
        m.setVectorHit(vectorHit);
        
        // 查询文本脱敏：只取前 20 字
        if (query != null && !query.isEmpty()) {
            m.setQuerySnippet(query.length() > 20 ? query.substring(0, 20) + "..." : query);
        }
        
        // 源分布和相似度分位数留给 searchContext 实现（getRelevant 只返回 Memory 列表，无源信息）
        m.setSourceDistribution(new HashMap<>());
        return m;
    }
}
