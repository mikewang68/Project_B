import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 零 zipfs 依赖的确定性 fat-jar 补丁器：使用纯 java.util.zip 逐条复制并替换指定条目。
 * 保证：
 * 1. 原 jar 中 STORED 条目（特别是 Spring Boot 嵌套 BOOT-INF/lib/*.jar 必须 STORED 存储）原样保持 STORED 与 CRC/Size；
 * 2. 新替换的类条目使用 DEFLATED（Spring Boot 加载器对 BOOT-INF/classes 支持 deflate）；
 * 3. 不修改原镜像只读文件，写入临时文件后原子移动到 /tmp 目标位置。
 *
 * 用法：java -cp patcher.jar ZipPatcher <base.jar> <patch.zip> <out.jar>
 */
public class ZipPatcher {
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("Usage: ZipPatcher <base.jar> <patch.zip> <out.jar>");
            System.exit(2);
        }
        Path base = Path.of(args[0]);
        Path patch = Path.of(args[1]);
        Path out = Path.of(args[2]);

        Map<String, byte[]> replacements = new HashMap<>();
        try (ZipFile zf = new ZipFile(patch.toFile())) {
            var entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    replacements.put(e.getName(), in.readAllBytes());
                }
            }
        }
        if (replacements.isEmpty()) {
            throw new IllegalStateException("Patch zip contains no entries: " + patch);
        }

        Set<String> replacedKeys = new HashSet<>();
        int replacedCount = 0;
        Files.createDirectories(out.getParent());
        Path tmpOut = Path.of(out.toString() + ".tmp");
        Files.deleteIfExists(tmpOut);

        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(base));
             ZipOutputStream zout = new ZipOutputStream(Files.newOutputStream(tmpOut))) {
            zout.setMethod(ZipOutputStream.DEFLATED);
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                byte[] data;
                if (replacements.containsKey(name)) {
                    data = replacements.get(name);
                    replacedKeys.add(name);
                    replacedCount++;
                    writeDeflated(zout, name, data);
                } else {
                    // 读取原始字节并保留原始存储方式（STORED 的嵌套 jar 必须原样保持 STORED）
                    data = zin.readAllBytes();
                    if (entry.getMethod() == ZipEntry.STORED) {
                        ZipEntry copy = new ZipEntry(name);
                        copy.setMethod(ZipEntry.STORED);
                        copy.setTime(0L);
                        copy.setSize(data.length);
                        copy.setCompressedSize(data.length);
                        CRC32 crc = new CRC32();
                        crc.update(data);
                        copy.setCrc(crc.getValue());
                        zout.putNextEntry(copy);
                        zout.write(data);
                        zout.closeEntry();
                    } else {
                        writeDeflated(zout, name, data);
                    }
                }
            }
            // 追加原 jar 中不存在的新补丁条目
            for (Map.Entry<String, byte[]> e : replacements.entrySet()) {
                if (!replacedKeys.contains(e.getKey())) {
                    writeDeflated(zout, e.getKey(), e.getValue());
                    replacedCount++;
                }
            }
            zout.finish();
        }
        Files.move(tmpOut, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        System.out.println("[ZipPatcher] applied " + replacedCount + " entries -> " + out + " (" + Files.size(out) + " bytes)");
    }

    private static void writeDeflated(ZipOutputStream zout, String name, byte[] data) throws java.io.IOException {
        ZipEntry ze = new ZipEntry(name);
        ze.setMethod(ZipEntry.DEFLATED);
        ze.setTime(0L);
        zout.putNextEntry(ze);
        zout.write(data);
        zout.closeEntry();
    }
}
