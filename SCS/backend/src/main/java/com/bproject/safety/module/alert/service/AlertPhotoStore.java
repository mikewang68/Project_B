package com.bproject.safety.module.alert.service;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsRequestActor;
import com.bproject.safety.module.alert.model.AlertPhoto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
@Profile("!server")
public class AlertPhotoStore {
    protected static final int MAX_BYTES = 1_048_576;
    private static final byte[] PNG = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private static final byte[] JPEG = {(byte) 255, (byte) 216, (byte) 255};
    private final ObjectMapper mapper;
    protected final Clock clock;
    private final Path directory;

    /** 仅供 server 模式数据库持久化子类调用（不初始化本地磁盘目录，避免触碰容器只读根盘）。 */
    protected AlertPhotoStore(Clock clock) {
        this.mapper = null;
        this.clock = clock;
        this.directory = null;
    }

    @Autowired
    public AlertPhotoStore(ObjectMapper mapper, Clock clock,
                           @Value("${app.alert.photo-directory:./data/alert-photos}") String directory) {
        this.mapper = mapper;
        this.clock = clock;
        this.directory = Path.of(directory).toAbsolutePath().normalize();
    }

    public AlertPhoto upload(MultipartFile file, String eventId) throws IOException {
        if (file == null || file.isEmpty() || file.getSize() > MAX_BYTES) {
            throw ApiException.unprocessable("照片须在 1 MB 以内");
        }
        byte[] bytes = file.getBytes();
        String mime = detectAllowedImageMime(bytes);
        String id = UUID.randomUUID().toString();
        String name = sanitizePhotoName(file.getOriginalFilename());
        String owner = actorId();
        AlertPhoto photo = new AlertPhoto(id, name, mime, bytes.length, owner,
                ScsRequestActor.displayName().orElse(owner), OffsetDateTime.now(clock));
        Files.createDirectories(directory);
        Path image = path(id, ".image");
        Files.write(image, bytes, StandardOpenOption.CREATE_NEW);
        try {
            Files.write(path(id, ".json"), mapper.writeValueAsBytes(new Receipt(photo, eventId)),
                    StandardOpenOption.CREATE_NEW);
        } catch (IOException failure) {
            Files.deleteIfExists(image);
            throw failure;
        }
        return photo;
    }

    public List<AlertPhoto> resolve(List<String> photoIds, String eventId) {
        if (photoIds == null || photoIds.isEmpty()) return List.of();
        if (photoIds.size() > 3) throw ApiException.unprocessable("每次最多提交 3 张照片");
        return photoIds.stream().distinct().map(id -> resolveOne(id, eventId)).toList();
    }

    /** 将已上传的照片正式绑定到生成的告警单号（供 server 模式持久化与孤儿清理识别已归档证据）。 */
    public void bindToAlert(List<String> photoIds, String alertNo) {
        // 本地文件模式由告警聚合快照自身引用，无需额外写库
    }

    private AlertPhoto resolveOne(String id, String eventId) {
        try {
            Receipt receipt = mapper.readValue(path(id, ".json").toFile(), Receipt.class);
            if (!actorId().equals(receipt.photo().uploaderId()) || !Objects.equals(eventId, receipt.eventId())) {
                throw ApiException.forbidden("FORBIDDEN_PHOTO_SCOPE", "照片与当前操作人或告警不匹配");
            }
            resource(receipt.photo());
            return receipt.photo();
        } catch (IOException e) {
            throw ApiException.unprocessable("找不到已上传的照片");
        }
    }

    public Resource resource(AlertPhoto photo) {
        Path data = path(photo.id(), ".image");
        if (!Files.isRegularFile(data, LinkOption.NOFOLLOW_LINKS)) throw ApiException.notFound("照片文件不存在");
        return new FileSystemResource(data);
    }

    private Path path(String id, String suffix) {
        validatePhotoUuid(id);
        return directory.resolve(id + suffix);
    }

    protected static String validatePhotoUuid(String id) {
        if (id == null || !id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw ApiException.badRequest("照片编号无效");
        }
        return id;
    }

    protected static String detectAllowedImageMime(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw ApiException.unprocessable("照片须在 1 MB 以内");
        }
        if (startsWith(bytes, PNG)) return "image/png";
        if (startsWith(bytes, JPEG)) return "image/jpeg";
        throw ApiException.unprocessable("现场照片仅支持 JPEG 和 PNG");
    }

    protected static String sanitizePhotoName(String originalFilename) {
        String name = Objects.toString(originalFilename, "现场照片").replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").trim();
        if (name.isEmpty()) name = "现场照片";
        if (name.length() > 120) name = name.substring(0, 120);
        return name;
    }

    private static boolean startsWith(byte[] data, byte[] signature) {
        if (data.length <= signature.length) return false;
        return java.util.Arrays.equals(data, 0, signature.length, signature, 0, signature.length);
    }

    public static String actorId() {
        return ScsRequestActor.subject().orElse("local-demo");
    }

    private record Receipt(AlertPhoto photo, String eventId) {}
}
