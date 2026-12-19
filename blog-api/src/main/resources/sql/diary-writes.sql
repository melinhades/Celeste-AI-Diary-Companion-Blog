CREATE TABLE IF NOT EXISTS ms_diary_receipt (
    user_id VARCHAR(64) NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    diary_id VARCHAR(64),
    PRIMARY KEY (user_id, request_id)
);

CREATE TABLE IF NOT EXISTS ms_diary_cleanup (
    diary_id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    retry_at BIGINT NOT NULL DEFAULT 0
);
