package com.mszlu.blog.config;

import com.mszlu.blog.dao.mapper.DocumentChunkMapper;
import com.mszlu.blog.dao.mapper.MemoryMapper;
import com.mszlu.blog.impl.MilvusVectorStore;
import com.mszlu.blog.impl.MysqlVectorStore;
import com.mszlu.blog.impl.SdkMilvusGateway;
import com.mszlu.blog.service.vector.MilvusGateway;
import com.mszlu.blog.service.vector.VectorStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 向量存储装配：dev 默认 MySQL（零外部依赖），prod 默认 Milvus（见 application-prod.yml）。
 * <p>
 * 两个实现同时存在时用 {@link Primary} 选出 Milvus；业务层注入的是 {@link VectorStore} 接口，
 * 所以切换不需要改任何调用点。
 * <p>
 * 是否真的装配 Milvus 由 {@link MilvusEnabledCondition} 判定：开关打开且连接信息齐备才启用，
 * 否则退回 MySQL。这样 prod 可以放心把默认值写成 milvus——没注入 Zilliz 环境变量的部署
 * 不会每次检索先撞一次连接超时，也不会因为向量库没起来而无法启动。
 */
@Configuration
@Slf4j
public class VectorStoreConfig {

    /** 回填是纯 DB + 向量库的批量写，单独用一个守护线程，避免和 aiExecutor 抢线程 */
    private static final ExecutorService BACKFILL_EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "milvus-backfill");
        thread.setDaemon(true);
        return thread;
    });

    @Bean
    @Primary
    @Conditional(MilvusEnabledCondition.class)
    public VectorStore milvusVectorStore(
            MysqlVectorStore relational,
            MemoryMapper memoryMapper,
            DocumentChunkMapper chunkMapper,
            @Value("${rag.milvus.host:127.0.0.1}") String host,
            @Value("${rag.milvus.port:19530}") int port,
            @Value("${rag.milvus.database:}") String database,
            @Value("${rag.milvus.username:}") String username,
            @Value("${rag.milvus.password:}") String password,
            @Value("${rag.milvus.token:}") String token,
            @Value("${rag.milvus.secure:false}") boolean secure,
            @Value("${rag.milvus.timeout-ms:3000}") long timeoutMs,
            @Value("${rag.milvus.metric:COSINE}") String metric,
            @Value("${rag.milvus.hnsw.m:16}") int hnswM,
            @Value("${rag.milvus.hnsw.ef-construction:200}") int hnswEfConstruction,
            @Value("${rag.milvus.search.ef:64}") int searchEf,
            @Value("${rag.similarity-threshold:0.3}") double similarityThreshold,
            @Value("${rag.decay-tau-days:30}") int decayTauDays,
            @Value("${rag.importance-floor:0.8}") double importanceFloor,
            @Value("${rag.recall.memory:200}") int memoryRecallLimit,
            @Value("${rag.recall.diary:300}") int diaryRecallLimit,
            @Value("${rag.recall.lore:500}") int loreRecallLimit) {

        MilvusGateway gateway = new SdkMilvusGateway(host, port, database, username, password, token,
                secure, timeoutMs, metric, hnswM, hnswEfConstruction, searchEf);
        // 启动时探活只打日志：Milvus 没起来不应该导致应用起不来，运行期会逐次降级到 MySQL
        if (gateway.ping()) {
            log.info("向量存储使用 Milvus: {}:{} tls={}", host, port, secure);
        } else {
            log.warn("Milvus 不可达({}:{}, tls={})，向量检索将自动降级为 MySQL 全量检索", host, port, secure);
        }
        return new MilvusVectorStore(relational, memoryMapper, chunkMapper, gateway,
                similarityThreshold, decayTauDays, importanceFloor,
                memoryRecallLimit, diaryRecallLimit, loreRecallLimit);
    }

    /**
     * 启动回填：把 MySQL 里的历史向量灌进 Milvus。
     * 异步执行，失败不影响启动；默认开启，可用 rag.milvus.backfill-on-startup=false 关闭。
     */
    @Bean
    @Conditional(MilvusEnabledCondition.class)
    public ApplicationRunner milvusBackfillRunner(
            VectorStore vectorStore,
            @Value("${rag.milvus.backfill-on-startup:true}") boolean backfillOnStartup) {
        return args -> {
            if (!backfillOnStartup || !(vectorStore instanceof MilvusVectorStore milvusStore)) {
                return;
            }
            BACKFILL_EXECUTOR.execute(() -> {
                try {
                    milvusStore.backfillAll();
                } catch (Exception e) {
                    log.warn("Milvus 启动回填失败，等待下一次回填: {}", e.getMessage());
                }
            });
        };
    }
}
