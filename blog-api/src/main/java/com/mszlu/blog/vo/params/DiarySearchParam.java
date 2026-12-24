package com.mszlu.blog.vo.params;

import lombok.Data;

/** 时间为客户端本地日界线换算的毫秒时间戳，左闭右开。 */
@Data
public class DiarySearchParam {
    private int page = 1;
    private int pageSize = 50;
    private Long from;
    private Long until;
    private String keyword;
}
