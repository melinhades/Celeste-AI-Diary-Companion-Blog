package com.mszlu.blog.controller;

import com.mszlu.blog.service.ChatService;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.vo.Result;
import com.mszlu.blog.vo.params.ChatParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;

@RestController
@RequestMapping("chat")
public class ChatController {

    @Autowired
    private ChatService chatService;

    @Autowired
    private AiClient aiClient;

    @PostMapping
    public Result chat(@RequestBody ChatParam param) {
        return chatService.chat(param);
    }

    /** 文章生成：裸调 AI，不套 Madeline 人设、不开 JSON 模式、不写入聊天历史 */
    @PostMapping("generate-article")
    public Result generateArticle(@RequestBody ChatParam param) {
        // 长文预算：实测 600 字中文要 37-45s，用默认 30s 读超时会先超时再重试，
        // 长文有概率直接失败。LONG 档放到 120s，只影响这一条「本来就慢」的链路。
        String reply = aiClient.chatLong(
                Arrays.asList(new AiMessage("user", param.getContent())),
                false, aiClient.getModel(), null, 0);
        if (reply == null) {
            return Result.fail(500, "AI 调用失败，请查看控制台日志");
        }
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("content", reply);
        return Result.success(data);
    }

    /** 聊天历史：不传 beforeId 取最新 limit 条；传 beforeId 取该消息之前的 limit 条（向上加载更多） */
    @GetMapping("history")
    public Result history(@RequestParam(defaultValue = "50") Integer limit,
                          @RequestParam(required = false) String beforeId) {
        return chatService.history(limit, beforeId);
    }

    @GetMapping("test-ai")
    public Result testAi() {
        String reply = aiClient.chat(
                Arrays.asList(new AiMessage("user", "你好，请用一句话回复我")),
                false);
        if (reply == null) {
            return Result.fail(500, "AI 调用失败，请查看控制台日志");
        }
        return Result.success(reply);
    }
}
