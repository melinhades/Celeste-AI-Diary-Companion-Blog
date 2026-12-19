package com.mszlu.blog.controller;

import com.mszlu.blog.dao.mapper.DiaryChatLogMapper;
import com.mszlu.blog.dao.pojo.DiaryChatLog;
import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.service.diarychat.DiaryChatLogService;
import com.mszlu.blog.utils.UserThreadLocal;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReplyFeedbackTest {
    @Test
    void voteTargetsOriginalReplyEvenAfterAnotherInsert() {
        DiaryChatLogMapper mapper = mock(DiaryChatLogMapper.class);
        DiaryChatLogService service = new DiaryChatLogService();
        ReflectionTestUtils.setField(service, "logMapper", mapper);
        DiaryController controller = new DiaryController();
        ReflectionTestUtils.setField(controller, "chatLogService", service);
        DiaryChatLog first = new DiaryChatLog(), second = new DiaryChatLog();
        when(mapper.insert(first)).thenAnswer(call -> { first.setId(11L); return 1; });
        assertEquals(11L, service.writeReply(first));
        when(mapper.insert(second)).thenAnswer(call -> { second.setId(12L); return 1; });
        assertEquals(12L, service.writeReply(second));
        String down = "👎", up = "👍";
        when(mapper.rateReply(eq("a"), eq("s"), eq(11L), anyString(), nullable(String.class))).thenReturn(1);
        SysUser me = new SysUser();
        me.setId("a");
        UserThreadLocal.put(me);
        try {
            Map<String, String> vote = Map.of("sessionId", "s", "replyId", "11", "feedback", down);
            assertTrue(controller.companionFeedback(vote).isSuccess());
            assertTrue(controller.companionFeedback(vote).isSuccess());
            assertTrue(controller.companionFeedback(Map.of("sessionId", "s", "replyId", "11", "feedback", up)).isSuccess());
            assertTrue(controller.companionFeedback(Map.of("sessionId", "s", "replyId", "11", "feedback", down, "reason", "too_long")).isSuccess());
            assertEquals(400, controller.companionFeedback(Map.of("sessionId", "s", "replyId", "11", "feedback", up, "reason", "too_long")).getCode());
            verify(mapper, times(2)).rateReply("a", "s", 11L, down, null);
            verify(mapper).rateReply("a", "s", 11L, up, null);
            verify(mapper).rateReply("a", "s", 11L, down, "too_long");
            assertEquals(400, controller.companionFeedback(Map.of("sessionId", "s", "feedback", up)).getCode());
            assertEquals(400, controller.companionFeedback(Map.of("sessionId", "s", "replyId", "11", "feedback", "bad")).getCode());
            me.setId("b");
            assertEquals(404, controller.companionFeedback(vote).getCode());
        } finally {
            UserThreadLocal.remove();
        }
    }
}
