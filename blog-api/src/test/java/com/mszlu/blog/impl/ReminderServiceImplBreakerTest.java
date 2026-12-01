package com.mszlu.blog.impl;

import com.mszlu.blog.dao.mapper.ChatMessageMapper;
import com.mszlu.blog.dao.mapper.ReminderMapper;
import com.mszlu.blog.dao.pojo.Reminder;
import com.mszlu.blog.service.AgentTraceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 提醒派发任务的失败熔断回归。
 *
 * <p>用例直接复刻线上日志里那次真实故障：{@code Table 'blog.ms_reminder' doesn't exist}
 * 在 2026-10-25 16:07~16:16 连续 10 分钟、每分钟整点一次地重复了 11 次，
 * 而代码只有一个 catch + WARN —— 任务"在跑"，但每次都失败，且告警不会响。
 *
 * <p>断言的重点不是"异常被捕获了"，而是<b>它不会再每小时重试 60 次</b>。
 */
class ReminderServiceImplBreakerTest {

    private ReminderMapper reminderMapper;
    private ReminderServiceImpl service;

    @BeforeEach
    void setUp() {
        reminderMapper = mock(ReminderMapper.class);
        service = new ReminderServiceImpl();
        ReflectionTestUtils.setField(service, "reminderMapper", reminderMapper);
        ReflectionTestUtils.setField(service, "chatMessageMapper", mock(ChatMessageMapper.class));
        ReflectionTestUtils.setField(service, "agentTraceService", mock(AgentTraceService.class));
    }

    @Test
    void permanentFailure_stopsQueryingAfterThreshold() {
        // 复刻真实故障：表不存在，属于自愈不了的配置错误
        when(reminderMapper.selectList(any()))
                .thenThrow(new RuntimeException("Table 'blog.ms_reminder' doesn't exist"));

        // 前 3 次真跑（第 3 次切入熔断）
        for (int i = 0; i < 3; i++) {
            service.dispatchDue();
        }
        verify(reminderMapper, times(3)).selectList(any());

        // 熔断期：再调度 29 次，一次库都不该查
        for (int i = 0; i < 29; i++) {
            service.dispatchDue();
        }
        verify(reminderMapper, times(3)).selectList(any());

        // 第 30 次放行一次探测，保留自愈能力
        service.dispatchDue();
        verify(reminderMapper, times(4)).selectList(any());
    }

    @Test
    void recoveredTask_resumesNormalCadence() {
        when(reminderMapper.selectList(any()))
                .thenThrow(new RuntimeException("Table 'blog.ms_reminder' doesn't exist"))
                .thenThrow(new RuntimeException("Table 'blog.ms_reminder' doesn't exist"))
                .thenThrow(new RuntimeException("Table 'blog.ms_reminder' doesn't exist"))
                .thenReturn(List.<Reminder>of());

        for (int i = 0; i < 3; i++) {
            service.dispatchDue();
        }
        // 攒够 30 次调度，第 30 次探测时表已恢复
        for (int i = 0; i < 30; i++) {
            service.dispatchDue();
        }
        verify(reminderMapper, times(4)).selectList(any());

        // 恢复之后必须回到每秒都能跑的正常节奏，而不是继续被熔断拦着
        service.dispatchDue();
        verify(reminderMapper, times(5)).selectList(any());
    }

    @Test
    void sporadicFailure_stillRunsEveryTime() {
        // 偶发抖动不该被熔断：两次失败后恢复正常，每次调度都要真跑
        when(reminderMapper.selectList(any()))
                .thenThrow(new RuntimeException("Communications link failure"))
                .thenThrow(new RuntimeException("Communications link failure"))
                .thenReturn(List.<Reminder>of());

        for (int i = 0; i < 5; i++) {
            service.dispatchDue();
        }
        verify(reminderMapper, times(5)).selectList(any());
    }
}
