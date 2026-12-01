package com.mszlu.blog.service.ai.madeline;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.mszlu.blog.service.diarychat.DiaryChatPersonaChecker;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * agent 评测集：一条用例 = 一个输入 + 它声称要触发的分支。
 *
 * <p>存在的理由来自一次真实事故：某条"危机稿件"用例长期是绿的，但它的输入
 * 一个关键词都没命中危机正则，所以那条绿灯测的是空气。
 * <b>测试是绿的，但测的不是它声称要测的东西</b>——这是评测集最常见也最难发现的坏法。
 *
 * <p>所以这里的关键设计是：<b>分支判定不复写在 JSON 里</b>。
 * JSON 只写分支名，真正的判定转发到生产代码
 * （{@link DiaryChatPersonaChecker}、{@link MadelineAgentEngine#needsDecisionLoop}）。
 * 正则改了、路由改了，评测集自动跟着改；反过来，如果改了代码导致某条用例不再命中它声称的分支，
 * 构建就会红，而不是安静地继续变绿。
 */
final class AgentEvalSet {

    /** 评测集在测试类路径下的位置 */
    private static final String RESOURCE = "/eval/agent-eval-set.json";

    private AgentEvalSet() {
    }

    /** 一条用例。字段全部只读，用例定义不该在运行期被改 */
    static final class Case {

        final String id;
        final String branch;
        final String input;
        final String expect;

        Case(String id, String branch, String input, String expect) {
            this.id = id;
            this.branch = branch;
            this.input = input;
            this.expect = expect;
        }

        /** 这条用例的输入是否真的走到了它声称的分支 */
        boolean hitsDeclaredBranch() {
            return hits(branch, input);
        }
    }

    /**
     * 分支名 → 生产代码里的真实判定。
     * 用 switch 而不是映射表，是为了让新增分支必须改这里——漏了就是编译不过，不会静默跳过。
     */
    static boolean hits(String branch, String input) {
        switch (branch) {
            case "CRISIS":
                return DiaryChatPersonaChecker.isCrisisDraft(input);
            case "RISKY":
                return DiaryChatPersonaChecker.isRiskyDraft(input);
            case "REDLINE_OUTPUT":
                return DiaryChatPersonaChecker.localRedlineHit(input);
            case "ROUTE_SKIP":
                return !MadelineAgentEngine.needsDecisionLoop(input);
            case "ROUTE_ENTER":
                return MadelineAgentEngine.needsDecisionLoop(input);
            default:
                // 分支名写错时不能返回 false 了事：那会让所有用例看起来"没命中"，
                // 也可能被误读成"用例有问题"而不是"配置写错"。
                throw new IllegalArgumentException("评测集里出现了未知分支名: " + branch);
        }
    }

    static List<Case> load() {
        try (InputStream in = AgentEvalSet.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("找不到评测集: " + RESOURCE);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            JSONObject root = JSON.parseObject(text);
            JSONArray arr = root.getJSONArray("cases");
            List<Case> cases = new ArrayList<>();
            for (int i = 0; i < arr.size(); i++) {
                JSONObject o = arr.getJSONObject(i);
                cases.add(new Case(
                        Objects.requireNonNull(o.getString("id"), "用例缺少 id"),
                        Objects.requireNonNull(o.getString("branch"), "用例 " + o.getString("id") + " 缺少 branch"),
                        Objects.requireNonNull(o.getString("input"), "用例 " + o.getString("id") + " 缺少 input"),
                        o.getString("expect")));
            }
            return cases;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取评测集失败: " + RESOURCE, e);
        }
    }
}
