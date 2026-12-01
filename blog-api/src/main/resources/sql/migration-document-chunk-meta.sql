-- =============================================================================
-- 分块元数据迁移：为 ms_document_chunk 增加 heading_path / content_hash /
-- token_count / seq_in_doc 四列。
--
-- 对应代码：
--   DocumentChunk        四个字段
--   ChunkMeta            指纹与 token 的计算规则
--   ChunkReusePlanner    重存时决定哪些分片复用旧向量
--   MemoryServiceImpl    chunkDiary 写入、doSearchContext 按 token 预算召回
--   LoreIngest           按 ## 标题分节写入 heading_path
--
-- 为什么要加（每列都有消费点，不是预留）：
--   content_hash  用户改一个错别字，原先要重算全篇向量；有指纹后只重算变了的那片
--   token_count   召回原先按「条数」限流，长文本等于没有上限；有它才能按 token 预算截
--   seq_in_doc    召回转 label 用：「《雪》第 2 段」比「《雪》里写过」定位更准
--   heading_path  lore 的设定片段带上章节归属（Plot / Gameplay 不混）
--
-- 执行方式：在 MySQL 客户端直接跑（可重复执行；已存在的列会被跳过）
-- 注意：显式 USE blog，避免 TiDB Cloud SQL Editor 默认连 test 库时改错地方
-- =============================================================================

USE blog;

-- ---------------------------------------------------------------------------
-- 幂等加列：MySQL 8 没有 ADD COLUMN IF NOT EXISTS，用存储过程查 information_schema
-- ---------------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `add_chunk_column`;
DELIMITER $$
CREATE PROCEDURE `add_chunk_column`(IN col_name VARCHAR(64), IN col_ddl TEXT)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'ms_document_chunk'
          AND COLUMN_NAME = col_name
    ) THEN
        SET @ddl = CONCAT('ALTER TABLE `ms_document_chunk` ADD COLUMN ', col_ddl);
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$
DELIMITER ;

CALL `add_chunk_column`('heading_path',
    '`heading_path` VARCHAR(255) DEFAULT NULL COMMENT ''章节路径（lore 的 ## 二级标题），日记为 NULL'' AFTER `content`');

CALL `add_chunk_column`('content_hash',
    '`content_hash` CHAR(32) DEFAULT NULL COMMENT ''送去嵌入的文本 MD5，用于重存时复用旧向量'' AFTER `heading_path`');

CALL `add_chunk_column`('token_count',
    '`token_count` INT DEFAULT NULL COMMENT ''分片 token 估算（TokenEstimator）'' AFTER `content_hash`');

CALL `add_chunk_column`('seq_in_doc',
    '`seq_in_doc` INT DEFAULT NULL COMMENT ''该分片在原文档内的段序，0 起'' AFTER `token_count`');

DROP PROCEDURE IF EXISTS `add_chunk_column`;

-- ---------------------------------------------------------------------------
-- 索引：重存时按 (ref_id, content_hash) 找可复用的旧向量
-- 上面的存储过程只处理列，索引单独判断一次
-- ---------------------------------------------------------------------------
SET @has_idx = (
    SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'ms_document_chunk'
      AND INDEX_NAME = 'idx_ref_hash'
);
SET @sql = IF(@has_idx = 0,
    'ALTER TABLE `ms_document_chunk` ADD KEY `idx_ref_hash` (`ref_id`, `content_hash`)',
    'SELECT 1');
PREPARE stmt2 FROM @sql;
EXECUTE stmt2;
DEALLOCATE PREPARE stmt2;

-- ---------------------------------------------------------------------------
-- 历史数据说明（不需要手动回填）：
--   迁移前写入的分片四列都是 NULL。代码按「不知道就说不知道」处理：
--     - content_hash 为 NULL → 首次重存时全量重算，之后才有复用收益
--     - token_count 为 NULL  → 召回时用 TokenEstimator 现算
--     - seq_in_doc 为 NULL   → label 退化成「《标题》里写过」，不编号
--   如果想让老数据立刻具备复用的能力，只能重跑一次分片（保存一次日记 / 重灌 lore）。
-- ---------------------------------------------------------------------------

-- 回滚（如需）：
-- ALTER TABLE `ms_document_chunk`
--     DROP COLUMN `heading_path`,
--     DROP COLUMN `content_hash`,
--     DROP COLUMN `token_count`,
--     DROP COLUMN `seq_in_doc`,
--     DROP KEY `idx_ref_hash`;
