package com.bproject.safety.module.alert.service;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsDatabaseSchemas;
import com.bproject.safety.config.ScsRequestActor;
import com.bproject.safety.module.alert.model.AlertPhoto;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * {@code server} Profile 下基于 openGauss {@code safety.safety_alert_photo} 自有表的现场照片存储。
 *
 * <p>设计目标：
 * <ul>
 *   <li>彻底消除 K8s 容器 {@code readOnlyRootFilesystem: true} 下写 {@code ./data/alert-photos} 抛 500 的阻断缺陷；</li>
 *   <li>在双副本（2-Pod）轮询下共享同一持久化数据源，杜绝跨副本提交 422 / 读图 404 及滚动重启丢证据；</li>
 *   <li>严格绑定上传人、{@code target_event_id}、关联 {@code alert_no} 与多租户三元组 {@code (project_id, region_id, subsystem_code)}；</li>
 *   <li>定时清理超过 24 小时仍未绑定 {@code alert_no} 的孤儿记录（兼容物理 DELETE 与防删触发器软删除置空回退）。</li>
 * </ul>
 */
@Service
@Profile("server")
public class JdbcAlertPhotoStore extends AlertPhotoStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcAlertPhotoStore.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final NamedParameterJdbcTemplate jdbc;
    private final boolean autoDdl;
    private final long orphanTtlHours;
    private volatile boolean ddlAttempted = false;

    @Autowired
    public JdbcAlertPhotoStore(
            NamedParameterJdbcTemplate jdbc,
            Clock clock,
            @Value("${app.alert.photo-auto-ddl:true}") boolean autoDdl,
            @Value("${app.alert.photo-orphan-ttl-hours:24}") long orphanTtlHours) {
        super(clock);
        this.jdbc = jdbc;
        this.autoDdl = autoDdl;
        this.orphanTtlHours = Math.max(1L, orphanTtlHours);
    }

    public JdbcAlertPhotoStore(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this(jdbc, clock, true, 24L);
    }

    private static String sql(String raw) {
        return ScsDatabaseSchemas.qualifyLegacySql(raw);
    }

    @PostConstruct
    public void initSchemaBestEffort() {
        ensureSchemaBestEffort();
    }

    private void ensureSchemaBestEffort() {
        if (!autoDdl || ddlAttempted) {
            return;
        }
        ddlAttempted = true;
        JdbcOperations ops = jdbc.getJdbcOperations();
        if (ops == null) {
            return;
        }
        try {
            ops.execute(sql("""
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
                        is_deleted       BOOLEAN                  NOT NULL DEFAULT false,
                        created_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
                        bound_at         TIMESTAMP WITH TIME ZONE,
                        CONSTRAINT pk_safety_alert_photo PRIMARY KEY (photo_id)
                    )
                    """));
            ops.execute(sql("CREATE INDEX IF NOT EXISTS idx_safety_alert_photo_alert_no "
                    + "ON safety.safety_alert_photo (alert_no)"));
            ops.execute(sql("CREATE INDEX IF NOT EXISTS idx_safety_alert_photo_orphan_created "
                    + "ON safety.safety_alert_photo (alert_no, created_at)"));
        } catch (DataAccessException ex) {
            log.warn("自动初始化 {}.safety_alert_photo 失败（若应用数据库账号无 CREATE TABLE 权限，"
                    + "请由 DBA 预先执行 db/migration/003-alert-photo-storage.sql）: {}",
                    ScsDatabaseSchemas.legacy(), ex.getMessage());
        }
    }

    @Override
    public AlertPhoto upload(MultipartFile file, String eventId) throws IOException {
        ensureSchemaBestEffort();
        if (file == null || file.isEmpty() || file.getSize() > MAX_BYTES) {
            throw ApiException.unprocessable("照片须在 1 MB 以内");
        }
        byte[] bytes = file.getBytes();
        String mime = detectAllowedImageMime(bytes);
        ScopeTriple writeTuple = resolveUploadScopeOrThrow();

        String id = UUID.randomUUID().toString();
        String name = sanitizePhotoName(file.getOriginalFilename());
        String owner = actorId();
        String ownerName = ScsRequestActor.displayName().orElse(owner);
        OffsetDateTime uploadedAt = OffsetDateTime.now(clock);
        String cleanEventId = (eventId == null || eventId.isBlank()) ? null : eventId.trim();

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("photoId", id)
                .addValue("fileName", name)
                .addValue("contentType", mime)
                .addValue("fileSize", bytes.length)
                .addValue("contentBytes", bytes)
                .addValue("uploaderId", owner)
                .addValue("uploaderName", ownerName)
                .addValue("targetEventId", cleanEventId)
                .addValue("alertNo", null)
                .addValue("projectId", writeTuple == null ? null : writeTuple.projectId())
                .addValue("regionId", writeTuple == null ? null : writeTuple.regionId())
                .addValue("subsystemCode", writeTuple == null ? null : writeTuple.subsystemCode())
                .addValue("createdAt", Timestamp.from(uploadedAt.toInstant()));

        jdbc.update(sql("""
                INSERT INTO safety.safety_alert_photo (
                    photo_id, file_name, content_type, file_size, content_bytes,
                    uploader_id, uploader_name, target_event_id, alert_no,
                    project_id, region_id, subsystem_code, is_deleted, created_at
                ) VALUES (
                    :photoId, :fileName, :contentType, :fileSize, :contentBytes,
                    :uploaderId, :uploaderName, :targetEventId, :alertNo,
                    :projectId, :regionId, :subsystemCode, false, :createdAt
                )
                """), params);

        return new AlertPhoto(id, name, mime, bytes.length, owner, ownerName, uploadedAt);
    }

    @Override
    public List<AlertPhoto> resolve(List<String> photoIds, String eventId) {
        ensureSchemaBestEffort();
        if (photoIds == null || photoIds.isEmpty()) {
            return List.of();
        }
        if (photoIds.size() > 3) {
            throw ApiException.unprocessable("每次最多提交 3 张照片");
        }
        String cleanEventId = (eventId == null || eventId.isBlank()) ? null : eventId.trim();
        List<String> distinctIds = photoIds.stream().distinct().toList();
        List<AlertPhoto> resolved = distinctIds.stream().map(id -> resolveOneFromDb(id, cleanEventId)).toList();
        if (cleanEventId != null) {
            bindToAlert(distinctIds, cleanEventId);
        }
        return resolved;
    }

    @Override
    public void bindToAlert(List<String> photoIds, String alertNo) {
        ensureSchemaBestEffort();
        if (photoIds == null || photoIds.isEmpty() || alertNo == null || alertNo.isBlank()) {
            return;
        }
        List<String> cleanIds = photoIds.stream()
                .filter(Objects::nonNull)
                .map(AlertPhotoStore::validatePhotoUuid)
                .distinct()
                .toList();
        if (cleanIds.isEmpty()) {
            return;
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("ids", cleanIds)
                .addValue("alertNo", alertNo.trim())
                .addValue("boundAt", Timestamp.from(OffsetDateTime.now(clock).toInstant()));
        jdbc.update(sql("""
                UPDATE safety.safety_alert_photo
                SET alert_no = :alertNo,
                    bound_at = COALESCE(bound_at, :boundAt)
                WHERE photo_id IN (:ids)
                  AND is_deleted = false
                  AND (alert_no IS NULL OR alert_no = :alertNo)
                """), params);
    }

    @Override
    public Resource resource(AlertPhoto photo) {
        ensureSchemaBestEffort();
        if (photo == null) {
            throw ApiException.notFound("照片文件不存在");
        }
        String id = validatePhotoUuid(photo.id());
        List<PhotoBlobRow> rows = jdbc.query(
                sql("""
                        SELECT content_bytes, file_size, project_id, region_id, subsystem_code
                        FROM safety.safety_alert_photo
                        WHERE photo_id = :id AND is_deleted = false
                        """),
                Map.of("id", id),
                (rs, rowNum) -> new PhotoBlobRow(
                        rs.getBytes("content_bytes"),
                        rs.getInt("file_size"),
                        rs.getString("project_id"),
                        rs.getString("region_id"),
                        rs.getString("subsystem_code")));
        if (rows.isEmpty()) {
            throw ApiException.notFound("照片文件不存在");
        }
        PhotoBlobRow row = rows.get(0);
        if (!isVisibleInCurrentScope(row.projectId(), row.regionId(), row.subsystemCode())) {
            throw ApiException.notFound("照片文件不存在");
        }
        if (row.bytes() == null || row.bytes().length == 0) {
            throw ApiException.notFound("照片文件不存在");
        }
        return new ByteArrayResource(row.bytes());
    }

    /**
     * 定时清理超过 {@code orphanTtlHours}（默认 24 小时）仍未绑定 {@code alert_no} 的孤儿照片。
     * 若数据库环境启用了全局防物理 DELETE 触发器，则自动降级为逻辑删除并清空二进制字节流以释放空间。
     */
    @Scheduled(fixedDelayString = "${app.alert.photo-orphan-cleanup-interval-ms:3600000}",
            initialDelayString = "${app.alert.photo-orphan-cleanup-initial-delay-ms:300000}")
    public int cleanupExpiredOrphans() {
        ensureSchemaBestEffort();
        Timestamp cutoff = Timestamp.from(OffsetDateTime.now(clock).minusHours(orphanTtlHours).toInstant());
        try {
            int deleted = jdbc.update(
                    sql("DELETE FROM safety.safety_alert_photo WHERE alert_no IS NULL AND created_at < :cutoff"),
                    Map.of("cutoff", cutoff));
            if (deleted > 0) {
                log.info("已清理超时未绑定告警单的孤儿现场照片 {} 张（TTL={}h）", deleted, orphanTtlHours);
            }
            return deleted;
        } catch (DataAccessException ex) {
            try {
                MapSqlParameterSource fallbackParams = new MapSqlParameterSource()
                        .addValue("cutoff", cutoff)
                        .addValue("emptyBytes", new byte[0]);
                int archived = jdbc.update(sql("""
                        UPDATE safety.safety_alert_photo
                        SET is_deleted = true,
                            content_bytes = :emptyBytes,
                            file_size = 0
                        WHERE alert_no IS NULL AND is_deleted = false AND created_at < :cutoff
                        """), fallbackParams);
                if (archived > 0) {
                    log.info("已逻辑归档并释放超时未绑定孤儿现场照片 {} 张（TTL={}h）", archived, orphanTtlHours);
                }
                return archived;
            } catch (DataAccessException inner) {
                log.warn("清理孤儿现场照片失败: {}", inner.getMessage());
                return 0;
            }
        }
    }

    private AlertPhoto resolveOneFromDb(String rawId, String expectedEventId) {
        String id = validatePhotoUuid(rawId);
        List<PhotoMetaRow> rows = jdbc.query(
                sql("""
                        SELECT photo_id, file_name, content_type, file_size,
                               uploader_id, uploader_name, target_event_id, alert_no,
                               project_id, region_id, subsystem_code, created_at
                        FROM safety.safety_alert_photo
                        WHERE photo_id = :id AND is_deleted = false
                        """),
                Map.of("id", id),
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    OffsetDateTime uploadedAt = ts == null
                            ? OffsetDateTime.now(clock)
                            : ts.toInstant().atZone(ZONE).toOffsetDateTime();
                    return new PhotoMetaRow(
                            rs.getString("photo_id"),
                            rs.getString("file_name"),
                            rs.getString("content_type"),
                            rs.getInt("file_size"),
                            rs.getString("uploader_id"),
                            rs.getString("uploader_name"),
                            rs.getString("target_event_id"),
                            rs.getString("alert_no"),
                            rs.getString("project_id"),
                            rs.getString("region_id"),
                            rs.getString("subsystem_code"),
                            uploadedAt);
                });
        if (rows.isEmpty() || rows.get(0).fileSize() <= 0) {
            throw ApiException.unprocessable("找不到已上传的照片");
        }
        PhotoMetaRow row = rows.get(0);
        if (!actorId().equals(row.uploaderId())
                || !Objects.equals(expectedEventId, row.targetEventId())
                || (row.alertNo() != null && (expectedEventId == null || !expectedEventId.equals(row.alertNo())))
                || !isVisibleInCurrentScope(row.projectId(), row.regionId(), row.subsystemCode())) {
            throw ApiException.forbidden("FORBIDDEN_PHOTO_SCOPE", "照片与当前操作人、租户范围或告警不匹配");
        }
        return new AlertPhoto(
                row.photoId(),
                row.fileName(),
                row.contentType(),
                row.fileSize(),
                row.uploaderId(),
                row.uploaderName(),
                row.uploadedAt());
    }

    private static ScopeTriple resolveUploadScopeOrThrow() {
        UserContext ctx = ScsCentralScope.current();
        if (ctx == null) {
            return null;
        }
        if (ctx.readOnly() || ctx.scopeMode() == ScopeSql.Mode.DENY) {
            throw ApiException.forbidden("FORBIDDEN_PHOTO_SCOPE", "当前账号无现场照片上传写入权限");
        }
        if ("L1_SUPER".equals(ctx.adminLevel())) {
            if (ctx.activeScope() != null && ctx.activeScope().size() == 1) {
                return ctx.activeScope().get(0);
            }
            if (ctx.projectId() != null && !ctx.projectId().isBlank()
                    && ctx.regionId() != null && !ctx.regionId().isBlank()) {
                return new ScopeTriple(ctx.projectId(), ctx.regionId(), "SCS");
            }
            return null;
        }
        return ScsCentralScope.writeScope();
    }

    private static boolean isVisibleInCurrentScope(String projectId, String regionId, String subsystemCode) {
        UserContext ctx = ScsCentralScope.current();
        if (ctx == null) {
            return true;
        }
        if (ctx.scopeMode() == ScopeSql.Mode.DENY) {
            return false;
        }
        if (ctx.global()) {
            return true;
        }
        if (ctx.scopeMode() != ScopeSql.Mode.SCOPED || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
            return false;
        }
        if (projectId == null || regionId == null || subsystemCode == null) {
            return false;
        }
        for (ScopeTriple tuple : ctx.activeScope()) {
            if (tuple != null
                    && projectId.equals(tuple.projectId())
                    && regionId.equals(tuple.regionId())
                    && subsystemCode.equals(tuple.subsystemCode())) {
                return true;
            }
        }
        return false;
    }

    private record PhotoMetaRow(
            String photoId,
            String fileName,
            String contentType,
            int fileSize,
            String uploaderId,
            String uploaderName,
            String targetEventId,
            String alertNo,
            String projectId,
            String regionId,
            String subsystemCode,
            OffsetDateTime uploadedAt) {
    }

    private record PhotoBlobRow(
            byte[] bytes,
            int fileSize,
            String projectId,
            String regionId,
            String subsystemCode) {
    }
}
