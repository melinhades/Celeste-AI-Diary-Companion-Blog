package com.mszlu.blog.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SSE 预热帧的约定守护。
 *
 * <p>为什么要单独测这一个方法：它存在的唯一价值就是「比正文早到」，
 * 而这个价值在代码评审里完全看不出来——删掉那一行，功能测试全绿，
 * 只是用户重新回到白屏等 300-400ms（embedding 往返）。
 * 所以把契约钉死：调完之后响应必须已提交，且正文开头就是这个注释帧。
 *
 * <p>它还必须对 EventSource 无害：帧以 ':' 开头，按规范是注释，
 * 不触发任何 event 回调，因此不会让前端多收到一个事件。
 */
class DiarySseWarmupTest {

    @Test
    @DisplayName("预热帧以注释形式写入，并立即提交响应")
    void warmupWritesCommentFrameAndCommits() throws Exception {
        DiaryServiceImpl service = new DiaryServiceImpl();
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-cache");

        service.sseWarmup(response);

        String body = response.getContentAsString();
        assertTrue(body.startsWith(": warming\n\n"),
                "预热帧必须是首个字节且是 SSE 注释形式，实际为: " + body);
        assertTrue(response.isCommitted(),
                "必须 flush 提交，否则响应头还在缓冲里，浏览器依旧拿不到，等于没预热");
        // 预热只负责"把门推开"，不允许改掉调用方设好的响应头
        assertEquals("text/event-stream;charset=UTF-8", response.getContentType());
        assertEquals("no-cache", response.getHeader("Cache-Control"));
    }

    @Test
    @DisplayName("响应已提交后再预热不抛异常（失败隔离，不能让预热拖垮正文）")
    void warmupIsSafeAfterCommit() {
        DiaryServiceImpl service = new DiaryServiceImpl();
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.sseWarmup(response);
        assertDoesNotThrow(() -> service.sseWarmup(response));
    }
}
