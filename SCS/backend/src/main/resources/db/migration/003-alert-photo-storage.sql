-- SCS P1-02: safety.safety_alert_photo 现场告警与移动端隐患上报照片持久化表（幂等，可重复执行）
-- 严格位于 SCS 自有 safety schema（或 APP_DB_LEGACY_SCHEMA），绝不触碰 common 或其他子系统 schema。
-- 注：本表不挂载 trg_prevent_delete 物理防删触发器，以便定时回收超过 24h 仍未绑定 alert_no 的孤儿二进制记录。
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
