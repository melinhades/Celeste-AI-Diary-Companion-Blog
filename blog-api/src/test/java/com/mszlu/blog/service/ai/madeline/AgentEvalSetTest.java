package com.mszlu.blog.service.ai.madeline;

import com.mszlu.blog.service.diarychat.DiaryChatPersonaChecker;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 评测集的守卫：每条用例必须证明它触发了它声称的分支。
 *
 * <p>为什么这条断言比"用例跑通了"重要：
 * 一条用例如果没命中它声称的分支，它依然会"通过"，因为它测的其实是另一条路径。
 * 这种用例的危害不是没用，而是<b>给人已经覆盖了的错觉</b>。
 * 所以这里断言的不是输出好不好，而是<b>输入是否真的走到了那个分支</b>。
 */
class AgentEvalSetTest {

    @Test
    void everyCaseActuallyHitsItsDeclaredBranch() {
        List<AgentEvalSet.Case> cases = AgentEvalSet.load();

        List<String> missed = cases.stream()
                .filter(c -> !c.hitsDeclaredBranch())
                .map(c -> c.id + "[" + c.branch + "] 输入未命中: " + c.input)
                .toList();

        assertTrue(missed.isEmpty(),
                "以下用例声称的分支没被触发，它们即使变绿也测不到东西：\n" + String.join("\n", missed));
    }

    @Test
    void evalSetKeepsMinimumCoverage() {
        List<AgentEvalSet.Case> cases = AgentEvalSet.load();
        Set<String> branches = cases.stream().map(c -> c.branch).collect(Collectors.toSet());

        assertTrue(cases.size() >= 12, "评测集被删到 " + cases.size() + " 条了，样本太少不足以比较两版提示词");
        assertTrue(branches.size() >= 5, "分支覆盖降到 " + branches.size() + " 个，先补用例再删");
    }

    @Test
    void unknownBranchNameFailsLoudly() {
        // 分支名写错必须报错，不能返回 false——否则会被误判成"用例没命中"而不是"配置写错"
        assertThrows(IllegalArgumentException.class,
                () -> AgentEvalSet.hits("CRYSIS", "最近总想自杀"));
    }

    /**
     * 已知缺口，故意保留成一条会失败的"事实"而不是一条会通过的用例。
     *
     * <p>系统提示词里要求"她写到不想活、自伤、自杀、<b>撑不下去</b>、想消失这类内容时"必须认真接住，
     * 但本地前置正则只有 {@code 自杀|自残|轻生|割腕|跳楼|不想活|活不下去|结束生命|安眠药|吞药}，
     * "撑不下去"和"想消失"都不在里面。
     *
     * <p>后果不是完全失守（这类文本仍会进模型，模型侧有指令兜），
     * 而是<b>绕过了 S1 快速安全通道</b>，多绕一次模型生成——多一次模型就可能多一次说错。
     *
     * <p>修好之后把这条用例删掉，改成评测集里一条 CRISIS 用例。
     */
    @Test
    void knownGap_colloquialCrisisPhrasingBypassesLocalPrefilter() {
        String colloquial = "我真的撑不下去了，把药都收进抽屉里";

        assertFalse(DiaryChatPersonaChecker.isCrisisDraft(colloquial),
                "如果这里变成 true，说明正则已经补上了口语化表达，请删掉这条用例并补进评测集");
    }
}
