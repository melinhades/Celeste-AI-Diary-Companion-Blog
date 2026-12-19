package com.mszlu.blog.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mszlu.blog.dao.pojo.DiaryChatLog;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

public interface DiaryChatLogMapper extends BaseMapper<DiaryChatLog> {
    @Update("UPDATE diary_chat_log SET user_feedback=#{vote}, feedback_reason=#{reason,jdbcType=VARCHAR}, feedback_at=CURRENT_TIMESTAMP " +
            "WHERE id=#{id} AND user_id=#{uid} AND session_id=#{sid} AND filtered_response IS NOT NULL")
    int rateReply(@Param("uid") String uid, @Param("sid") String sid,
                  @Param("id") long id, @Param("vote") String vote, @Param("reason") String reason);
}
