-- 008: 现场告警处置与移动端隐患上报照片持久化表（2026-12-27 / P1-02）
-- 前置：001..007 已应用。幂等，可重复执行。
-- 语义：server 模式下将 <=1MB 的 JPEG/PNG 现场照片落入 safety.safety_alert_photo，
--       消除只读根文件系统写 ./data/alert-photos 500 阻断与双副本本地盘分裂。

BEGIN;

CREATE TABLE IF NOT EXISTS safety.safety_alert_photo (
    photo_id         VARCHAR(36)  NOT NULL,
    file_name        VARCHAR(128) NOT NULL,
    content_type     VARCHAR(32)  NOT NULL,
    file_size        INT          NOT NULL,
    content_bytes    BYTEA        NOT NULL,
    uploader_id      VARCHAR(128) NOT NULL,
    uploader_name    VARCHAR(128) NOT NULL,
    target_event_id  VARCHAR(64),
    alert_no         VARCHAR(64),
    project_id       VARCHAR(64),
    region_id        VARCHAR(64),
    subsystem_code   VARCHAR(32),
    is_deleted       BOOLEAN      NOT NULL DEFAULT false,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    bound_at         TIMESTAMPTZ,
    CONSTRAINT pk_safety_alert_photo PRIMARY KEY (photo_id),
    CONSTRAINT chk_safety_alert_photo_size CHECK (file_size >= 0 AND file_size <= 1048576)
);
COMMENT ON TABLE safety.safety_alert_photo IS '现场告警处置与移动端隐患上报照片二进制存储（<=1MB JPEG/PNG，含多租户三元组与 24h 孤儿清理）';

CREATE INDEX IF NOT EXISTS idx_safety_alert_photo_alert_no
    ON safety.safety_alert_photo (alert_no);

CREATE INDEX IF NOT EXISTS idx_safety_alert_photo_orphan_created
    ON safety.safety_alert_photo (alert_no, created_at);

COMMIT;
