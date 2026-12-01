package com.mszlu.blog.service.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

/**
 * agent 决策协议的解析结果。
 *
 * <p>把 {@code decision.getString("action")} 这类散在引擎里的裸取值收进一个对象，
 * 换来三件以前做不到的事：
 *
 * <ol>
 *   <li><b>协议能演进。</b> 输出里带 {@code v}，老格式（没有 v）按 v1 处理，
 *       比当前版本新的按「不认识」降级而不是硬解。以前加字段只能靠「模型会不会老实输出」赌。</li>
 *   <li><b>缺字段有确定默认值。</b> {@code action} 缺失按 reply、{@code args} 缺失是空对象。
 *       以前是各处 {@code null} 判断，漏一处就 NPE 或者静默走错分支。</li>
 *   <li><b>不认识的取值会留痕。</b> {@link #unknownAction()} 让引擎能记一条日志再降级，
 *       而不是悄悄落进 reply 分支——出问题时没人知道模型到底说了什么。</li>
 * </ol>
 *
 * <p>解析失败仍然返回 {@code null}，由引擎决定怎么降级：这是调用方的产品判断，
 * 不该由解析器替它决定「解析不出来就假装是 reply」。
 */
public final class AgentDecision {

    /** 当前协议版本。改动字段语义时 +1，并同步 PromptBuilder 里的协议说明 */
    public static final int CURRENT_VERSION = 2;

    /** 没有 v 字段的输出按这一版解释（v1 只有 action/tool/args/say/plan/mood） */
    public static final int LEGACY_VERSION = 1;

    public static final String ACTION_REPLY = "reply";

    public static final String ACTION_TOOL = "tool";

    private final int version;

    private final String action;

    private final String tool;

    private final JSONObject args;

    private final String plan;

    private final String mood;

    private final String say;

    private final String raw;

    private AgentDecision(JSONObject obj, String raw) {
        this.version = readVersion(obj);
        String a = trimToNull(obj.getString("action"));
        this.action = a == null ? ACTION_REPLY : a;
        this.tool = trimToNull(obj.getString("tool"));
        this.args = readArgs(obj);
        this.plan = trimToNull(obj.getString("plan"));
        this.mood = trimToNull(obj.getString("mood"));
        this.say = trimToNull(obj.getString("say"));
        this.raw = raw;
    }

    /**
     * 从模型输出里抠出 JSON 并解析。允许被 ``` 包裹、允许前后有解释性文字——
     * 这两种在真实上游响应里都出现过。
     *
     * @return 解析不出对象时返回 null
     */
    public static AgentDecision parse(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.startsWith("```")) {
            s = s.replaceFirst("^```(json)?", "").replaceFirst("```$", "").trim();
        }
        int l = s.indexOf('{');
        int r = s.lastIndexOf('}');
        if (l == -1 || r <= l) {
            return null;
        }
        JSONObject obj;
        try {
            obj = JSON.parseObject(s.substring(l, r + 1));
        } catch (Exception e) {
            return null;
        }
        return obj == null ? null : new AgentDecision(obj, raw);
    }

    /**
     * 读协议版本。
     *
     * <p>模型经常把数字写成字符串（{@code "v":"2"}），所以两种都要认。
     * 读不出来时按 v1 处理而不是当成错误：v1 的字段集是当前字段集的子集，
     * 按 v1 解释一定不会读错，最多是没享受到新字段。
     */
    private static int readVersion(JSONObject obj) {
        Object v = obj.get("v");
        if (v == null) {
            // 有些模型会写 "version"，读它成本极低，比让它重答一次便宜
            v = obj.get("version");
        }
        if (v == null) {
            return LEGACY_VERSION;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return LEGACY_VERSION;
        }
    }

    /** args 缺失给空对象，调用方永远不用判 null；类型不对也降级为空，不让一次脏输出炸掉整轮 */
    private static JSONObject readArgs(JSONObject obj) {
        try {
            JSONObject a = obj.getJSONObject("args");
            return a == null ? new JSONObject() : a;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String trimToNull(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    public int version() {
        return version;
    }

    /** 输出来自比当前更新的协议版本 */
    public boolean futureVersion() {
        return version > CURRENT_VERSION;
    }

    public String action() {
        return action;
    }

    public String tool() {
        return tool;
    }

    /**
     * 永不为 null。
     *
     * <p>返回的是副本而不是内部对象：调用方（工具）拿到后有可能往里塞字段，
     * 那时 {@code raw()} 和 {@code args()} 就会不一致，回注给模型的原文和实际执行参数对不上。
     * 复制成本可忽略——每次决策只取一次。
     */
    public JSONObject args() {
        return new JSONObject(args);
    }

    public String plan() {
        return plan;
    }

    public String mood() {
        return mood;
    }

    public String say() {
        return say;
    }

    /** 原始输出，回注给模型时用它（保留它自己的措辞，别改写后再喂回去） */
    public String raw() {
        return raw;
    }

    /** 是否要求调用指定工具 */
    public boolean isToolCall(String toolName) {
        return ACTION_TOOL.equals(action) && toolName.equals(tool);
    }

    /** action 既不是 reply 也不是 tool —— 引擎应降级并留痕 */
    public boolean unknownAction() {
        return !ACTION_REPLY.equals(action) && !ACTION_TOOL.equals(action);
    }

    /** action=tool 但没给工具名：同样是脏输出，不能当成正常调用 */
    public boolean toolWithoutName() {
        return ACTION_TOOL.equals(action) && tool == null;
    }
}
