-- =============================================================================
-- 圆桌会议落库表：ms_roundtable_session_entity
--
-- 对应代码：
--   RoundtableSessionEntity   实体（表名走 MyBatis-Plus 全局前缀 ms_）
--   RoundtableEngine.persistSession   散会时整体落库（幂等：已存在则跳过）
--   RoundtableHistoryService   历史回看 / 跨设备同步 / 「上次讨论到哪了」
--
-- 为什么现在补这个脚本：
--   实体和 mapper 早就在用，但仓库里一直没有对应的 DDL。persistSession 外面包了
--   try/catch，表不存在时只打一条 warn —— 表现是「圆桌能开完，但历史里永远没有记录」，
--   不报错、不崩，所以一直没被发现。历史列表接口没有兜底，查询时才会 500。
--
-- 执行方式：在 MySQL 客户端直接跑（可重复执行）
-- =============================================================================

USE blog;

CREATE TABLE IF NOT EXISTS `ms_roundtable_session_entity` (
  `id`           VARCHAR(64)   NOT NULL COMMENT '会议 ID，与内存 session id（UUID）一致',
  `user_id`      VARCHAR(64)   DEFAULT NULL COMMENT '发起人',
  `topic`        VARCHAR(512)  DEFAULT NULL COMMENT '议题',
  `status`       VARCHAR(16)   DEFAULT NULL COMMENT 'FINISHED / ABORTED / ERROR',
  `rounds`       INT           DEFAULT NULL COMMENT '实际跑了几轮',
  `speech_count` INT           DEFAULT NULL COMMENT '发言条数',
  `score`        TEXT          DEFAULT NULL COMMENT '评审结果 JSON（scores/avg/grade/comment/todos）',
  `transcript`   MEDIUMTEXT    DEFAULT NULL COMMENT '逐字稿 JSON 数组（speakerId/name/color/role/content/ts）',
  `create_date`  BIGINT        DEFAULT NULL COMMENT '开始时间戳（毫秒）',
  `finish_date`  BIGINT        DEFAULT NULL COMMENT '结束时间戳（毫秒）',
  PRIMARY KEY (`id`),
  KEY `idx_user_time` (`user_id`, `create_date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='圆桌会议落库（散会后整体写入）';

-- 回滚（如需）：
-- DROP TABLE `ms_roundtable_session_entity`;
