package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@link PromptBudget} 的硬规则测试。
 *
 * <p>裁剪是最容易写出"看起来对、其实悄悄丢错东西"的一段代码：
 * 少留一条消息没人会发现，多裁一条人设模型就变味。所以这里断言的都不是"结果大致合理"，
 * 而是不变量——首条在不在、末条在不在、丢了是不是成对、有没有告知。
 */
class PromptBudgetTest {

    private static AiMessage msg(String role, String content) {
        return new AiMessage(role, content);
    }

    /** 造一段对话：system + n 轮 user/assistant + 当前 user */
    private static List<AiMessage> conversation(int rounds, String filler) {
        List<AiMessage> list = new ArrayList<>();
        list.add(msg("system", "你是玛德琳。这是人设，绝不裁剪。"));
        for (int i = 0; i < rounds; i++) {
            list.add(msg("user", "第" + i + "轮" + filler));
            list.add(msg("assistant", "第" + i + "轮" + filler));
        }
        list.add(msg("user", "现在这句话是必须保留的当前消息"));
        return list;
    }

    @Test
    void underBudget_returnsAsIs_withoutNotice() {
        List<AiMessage> in = conversation(3, "短");
        PromptBudget.Result r = PromptBudget.fit(in, 10_000);

        assertFalse(r.trimmed());
        assertFalse(r.overBudget());
        assertEquals(0, r.droppedMessages());
        assertEquals(in.size(), r.messages().size());
        assertEquals(r.beforeTokens(), r.afterTokens());
        for (int i = 0; i < in.size(); i++) {
            assertEquals(in.get(i).getContent(), r.messages().get(i).getContent(),
                    "未超预算时消息内容和顺序都不能变");
        }
    }

    @Test
    void overBudget_trimsUntilUnderBudget() {
        List<AiMessage> in = conversation(6, "这是一段比较长的对话内容用来把预算顶上去");
        int budget = 200;
        assertTrue(TokenEstimator.ofAll(in) > budget, "前置条件：原始列表必须超预算");

        PromptBudget.Result r = PromptBudget.fit(in, budget);

        assertTrue(r.trimmed());
        assertFalse(r.overBudget(), "after=" + r.afterTokens() + " budget=" + budget
                + " kept=" + r.messages().size() + " dropped=" + r.droppedMessages());
        assertTrue(r.afterTokens() <= budget,
                "裁剪后必须达标，实际 " + r.afterTokens() + " > " + budget);
        assertEquals(r.afterTokens(), TokenEstimator.ofAll(r.messages()),
                "report 里的数字必须和真实列表一致，否则账本自己就不准");
    }

    @Test
    void headSystemPrompt_isNeverDropped() {
        List<AiMessage> in = conversation(6, "很长很长的历史内容占位置");
        PromptBudget.Result r = PromptBudget.fit(in, 60);

        assertSame(in.get(0), r.messages().get(0), "首条 system 必须原对象保留");
        assertEquals("system", r.messages().get(0).getRole());
    }

    @Test
    void lastUserMessage_isNeverDropped() {
        List<AiMessage> in = conversation(6, "很长很长的历史内容占位置");
        PromptBudget.Result r = PromptBudget.fit(in, 60);

        AiMessage tail = r.messages().get(r.messages().size() - 1);
        assertEquals(in.get(in.size() - 1).getContent(), tail.getContent(),
                "当前用户消息被裁掉，模型就不知道要回什么了");
    }

    @Test
    void dropsInPairs_soHistoryNeverStartsWithAssistant() {
        List<AiMessage> in = conversation(6, "很长很长的历史内容占位置");
        PromptBudget.Result r = PromptBudget.fit(in, 200);

        assertEquals(0, r.droppedMessages() % 2, "成对丢弃，否则会出现孤立的 assistant 消息");
        // 结构必须是 [system 人设] [system 提示] [user...] [user 当前]
        int idx = 1;
        if (r.trimmed()) {
            assertEquals("system", r.messages().get(idx).getRole(), "裁剪提示紧跟人设之后");
            idx = 2;
        }
        assertTrue(r.messages().size() > idx, "至少还剩一条历史或当前消息");
        assertEquals("user", r.messages().get(idx).getRole(),
                "被裁过的历史必须以 user 开头");
    }

    @Test
    void noticeIsInserted_andTellsTheTruth() {
        List<AiMessage> in = conversation(6, "很长很长的历史内容占位置");
        PromptBudget.Result r = PromptBudget.fit(in, 200);

        AiMessage notice = r.messages().get(1);
        assertEquals("system", notice.getRole());
        assertTrue(notice.getContent().contains("上文已节选"), "必须明确告知是节选");
        assertTrue(notice.getContent().contains(String.valueOf(r.droppedMessages())),
                "条数必须是真实丢弃数，不能写死");
        assertTrue(notice.getContent().contains("不要编"),
                "提示里必须有行为约束，否则模型会把缺失当成记得");
    }

    @Test
    void noNotice_whenNothingDropped() {
        List<AiMessage> in = conversation(2, "短");
        PromptBudget.Result r = PromptBudget.fit(in, 10_000);
        for (AiMessage m : r.messages()) {
            assertFalse(m.getContent().contains("上文已节选"),
                    "没裁就不该插提示，否则每轮都多一条噪声");
        }
    }

    @Test
    void overBudget_whenEvenHeadAndTailDoNotFit() {
        List<AiMessage> in = conversation(3, "内容");
        // 预算小到连「人设 + 一句话」都放不下
        PromptBudget.Result r = PromptBudget.fit(in, 5);

        assertTrue(r.overBudget(), "救不回来必须如实标记，不能静默返回一个超预算的列表");
        assertEquals(3, r.messages().size(), "只剩 [人设][节选提示][当前消息] 三条");
        assertTrue(r.messages().get(1).getContent().contains("上文已节选"),
                "即使超预算，也要让模型知道自己看到的是节选");
    }

    @Test
    void invalidBudget_isReportedNotTreatedAsUnlimited() {
        List<AiMessage> in = conversation(2, "内容");
        PromptBudget.Result r = PromptBudget.fit(in, 0);

        assertTrue(r.overBudget(), "预算 <= 0 是配置错误，不能当成无限预算悄悄放行");
        assertEquals(in.size(), r.messages().size(), "配置错的时候不擅自裁，原样交回");
    }

    @Test
    void singleMessageOverBudget_isReported() {
        List<AiMessage> in = new ArrayList<>();
        in.add(msg("user", "只有一句话".repeat(200)));
        PromptBudget.Result r = PromptBudget.fit(in, 10);

        assertTrue(r.overBudget());
        assertEquals(1, r.messages().size());
    }

    @Test
    void emptyOrNull_returnsEmpty() {
        assertEquals(0, PromptBudget.fit(null, 100).messages().size());
        assertEquals(0, PromptBudget.fit(new ArrayList<>(), 100).messages().size());
        assertFalse(PromptBudget.fit(null, 100).overBudget(), "空输入不是超预算");
    }

    @Test
    void keptMessages_areNotModified() {
        List<AiMessage> in = conversation(4, "这是一段中等长度的内容");
        PromptBudget.Result r = PromptBudget.fit(in, 120);

        // 丢掉的是前面几轮，保留下来的必须逐字原样（没被截半句）
        for (int i = 2; i < r.messages().size(); i++) {
            String content = r.messages().get(i).getContent();
            boolean found = false;
            for (AiMessage origin : in) {
                if (origin.getContent().equals(content)) {
                    found = true;
                    break;
                }
            }
            assertTrue(found, "保留下来的消息内容必须与原始完全一致，不能是截断版：" + content);
        }
    }

    @Test
    void looserBudget_neverKeepsLess() {
        // 单调性：预算越大，留下的历史不能更少。这条能抓出循环条件写反之类的错误
        List<AiMessage> in = conversation(6, "占位置的历史内容占位置");
        int prev = 0;
        for (int budget : new int[]{120, 200, 400, 800, 5_000}) {
            PromptBudget.Result r = PromptBudget.fit(in, budget);
            assertTrue(r.messages().size() >= prev,
                    "预算 " + budget + " 比上一档更大，留下的条数却变少了（" + prev + " -> "
                            + r.messages().size() + "）");
            prev = r.messages().size();
        }
    }

    @Test
    void resultIsImmutable() {
        PromptBudget.Result r = PromptBudget.fit(conversation(1, "短"), 10_000);
        try {
            r.messages().add(msg("user", "偷偷加一条"));
            fail("返回的列表必须只读");
        } catch (UnsupportedOperationException expected) {
            // 调用方不该能改已经被判过账的列表，否则 afterTokens 立刻失真
        }
    }

    @Test
    void nullElements_areIgnoredNotCrashed() {
        List<AiMessage> in = Arrays.asList(msg("system", "人设"), null, msg("user", "当前"));
        PromptBudget.Result r = PromptBudget.fit(in, 10_000);
        assertEquals(3, r.messages().size(), "不擅自删 null，但也不能因为 null 崩掉");
    }

    // ================= 分层：摘要受保护 =================

    /** 造一段对话：人设 + 摘要 + n 轮历史 + 当前消息 */
    private static List<AiMessage> withSummary(int rounds) {
        List<AiMessage> list = new ArrayList<>();
        list.add(msg("system", "你是玛德琳。"));
        list.add(msg("system", "以下是之前对话的摘要：\n她说她怕冷，别推荐朝北的房子。"));
        for (int i = 0; i < rounds; i++) {
            list.add(msg("user", "第" + i + "轮这段历史很长很长很长很长很长很长很长很长"));
            list.add(msg("assistant", "第" + i + "轮这段历史很长很长很长很长很长很长很长很长"));
        }
        list.add(msg("user", "当前消息"));
        return list;
    }

    /**
     * 摘要必须活下来。
     *
     * <p>这是被实测抓出来的一个真 bug：摘要排在索引 1，而旧的实现从索引 0 之后开始丢，
     * 于是摘要成了全场第一个被丢的东西——而它是压缩过的精华，信息密度比任何一条原始历史都高。
     * 基准里这一条让关键事实保留率从 100% 掉到 20.8%。
     */
    @Test
    void summary_isKeptWhenDeclaredProtected() {
        List<AiMessage> in = withSummary(6);
        PromptBudget.Result r = PromptBudget.fit(in, 200, 2);

        assertTrue(r.trimmed(), "前置条件：这段对话必须真的被裁过");
        assertEquals(in.get(1).getContent(), r.messages().get(1).getContent(),
                "摘要被当成普通历史丢掉了——它比任何一条原文都值钱");
    }

    /** 不声明保护时，摘要仍然会被裁。两版行为必须能区分开，否则加这个参数等于没加 */
    @Test
    void summary_isNotSpecial_unlessDeclaredProtected() {
        List<AiMessage> in = withSummary(6);
        PromptBudget.Result r = PromptBudget.fit(in, 200, 1);

        assertTrue(r.trimmed());
        boolean summarySurvived = false;
        for (AiMessage m : r.messages()) {
            if (m.getContent() != null && m.getContent().contains("她说她怕冷")) {
                summarySurvived = true;
                break;
            }
        }
        assertFalse(summarySurvived, "protectedPrefix=1 时摘要属于可裁范围，不该被特殊对待");
    }

    // ================= 按价值丢：长期事实优先 =================

    /**
     * 造一段"开场是寒暄、第二轮才交代长期事实"的对话。
     *
     * <p>为什么要把事实挪到第二轮：{@link PromptBudget} 现在有 U 型位置分，开场块本身
     * 就受保护。如果事实放在开场，这条测试靠位置分也能过，就测不出"信号是否起作用"了。
     * 事实放在第二轮（既不是开场也不是最新），只有信号能救它。
     */
    private static List<AiMessage> factBuriedInTheMiddle() {
        List<AiMessage> list = new ArrayList<>();
        list.add(msg("system", "你是玛德琳。"));
        list.add(msg("user", "今天下班挺晚的"));
        list.add(msg("assistant", "先歇会儿"));
        list.add(msg("user", "我老家在晋城，我怕冷，别给我推荐朝北的房子"));
        list.add(msg("assistant", "记下了"));
        for (int i = 0; i < 5; i++) {
            list.add(msg("user", "第" + i + "轮闲聊内容占位置占位置占位置占位置"));
            list.add(msg("assistant", "第" + i + "轮闲聊内容占位置占位置占位置占位置"));
        }
        list.add(msg("user", "当前消息"));
        return list;
    }

    /**
     * 第二轮那句"我怕冷"必须比中间几轮闲聊活得久——它既不是开场也不是最新，
     * 位置分帮不上忙，唯一能救它的是长期事实信号。
     *
     * <p>这条是"按位置丢"和"按价值丢"的分界线。只按位置丢会把它第一个删掉，
     * 然后模型在下一轮推荐一个朝北的房子——用户会觉得"她根本没在听我说话"。
     */
    @Test
    void longTermFact_survivesEvenThoughItIsNotTheNewest() {
        List<AiMessage> in = factBuriedInTheMiddle();
        PromptBudget.Result r = PromptBudget.fit(in, 150, 1);

        assertTrue(r.trimmed(), "前置条件：必须真的裁过，否则这条测试什么都没测");
        boolean factSurvived = false;
        for (AiMessage m : r.messages()) {
            if (m.getContent() != null && m.getContent().contains("我怕冷")) {
                factSurvived = true;
                break;
            }
        }
        assertTrue(factSurvived, "含长期事实的那一轮被当成闲聊丢了");
    }

    /**
     * 开场那一块（第一条用户消息 + 它的回复）不能用"最旧"这个身份参与淘汰。
     *
     * <p>位置分假设"越新越重要"，它在第一条用户消息上失效——开场恰恰是用户交代
     * "我是谁、现在什么状况"的地方。这里用同一段输入、同一个预算跑两遍，
     * 只切 {@code uShapedPosition} 一个开关，确认差别只来自位置策略本身。
     */
    @Test
    void openingBlock_isTreatedAsNewest() {
        List<AiMessage> in = new ArrayList<>();
        in.add(msg("system", "你是玛德琳。"));
        in.add(msg("user", "它叫豆豆，是只三花，去年冬天接回来的"));
        in.add(msg("assistant", "记住了"));
        for (int i = 0; i < 8; i++) {
            in.add(msg("user", "第" + i + "轮闲聊内容占位置占位置占位置占位置"));
            in.add(msg("assistant", "第" + i + "轮闲聊内容占位置占位置占位置占位置"));
        }
        in.add(msg("user", "当前消息"));
        int budget = TokenEstimator.ofAll(in) - 80;

        PromptBudget.Result linear = PromptBudget.fit(in, budget, 1, false);
        PromptBudget.Result uShaped = PromptBudget.fit(in, budget, 1, true);

        assertTrue(linear.trimmed() && uShaped.trimmed(), "前置条件：两版都必须真的裁过");
        assertFalse(contains(linear, "豆豆"), "前置条件不成立：线性位置分本该把开场第一个丢掉");
        assertTrue(contains(uShaped, "豆豆"), "U 型位置分下开场块没被保住");
    }

    private static boolean contains(PromptBudget.Result r, String needle) {
        for (AiMessage m : r.messages()) {
            if (m.getContent() != null && m.getContent().contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** 留哪块不能打乱顺序：模型看到的对话必须还是时间正序 */
    @Test
    void keptBlocks_stayInChronologicalOrder() {
        List<AiMessage> in = factBuriedInTheMiddle();
        PromptBudget.Result r = PromptBudget.fit(in, 110, 1);

        // 逐条检查：保留下来的消息在原始列表里的下标必须严格递增
        int prev = -1;
        int matched = 0;
        for (AiMessage m : r.messages()) {
            String c = m.getContent();
            for (int i = 0; i < in.size(); i++) {
                if (in.get(i).getContent().equals(c)) {
                    assertTrue(i > prev, "保留下来的消息顺序被打乱了：" + c);
                    prev = i;
                    matched++;
                    break;
                }
            }
        }
        assertTrue(matched >= 3, "至少要认出人设、若干历史、当前消息，实际 " + matched);
    }
}
