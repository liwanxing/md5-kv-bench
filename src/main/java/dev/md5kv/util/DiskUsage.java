package dev.md5kv.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 递归统计目录的文件数与逻辑字节数，并按 SST/MANIFEST/OPTIONS/LOG/CURRENT 等 RocksDB 文件类型归类。
 * 注意是逻辑大小，不等于文件系统分配大小（NTFS 簇等会有额外开销）。
 */
public final class DiskUsage {
    private DiskUsage() {
    }

    public static Snapshot measure(Path root) throws IOException {
        if (!Files.exists(root)) {
            return new Snapshot(0, 0, Map.of());
        }
        long files = 0;
        long total = 0;
        Map<String, Long> byExtension = new HashMap<>();
        try (Stream<Path> paths = Files.walk(root)) {
            Iterator<Path> iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                long size = Files.size(path);
                files++;
                total = Math.addExact(total, size);
                String name = path.getFileName().toString();
                int dot = name.lastIndexOf('.');
                String extension = dot >= 0 ? name.substring(dot).toLowerCase() : "[no extension]";
                if (name.startsWith("MANIFEST-")) {
                    extension = "MANIFEST";
                } else if (name.startsWith("OPTIONS-")) {
                    extension = "OPTIONS";
                } else if (name.equals("CURRENT") || name.startsWith("LOG")) {
                    extension = name.startsWith("LOG") ? "LOG" : "CURRENT";
                }
                byExtension.merge(extension, size, Math::addExact);
            }
        }
        return new Snapshot(files, total, Collections.unmodifiableMap(byExtension));
    }

    public record Snapshot(long files, long totalBytes, Map<String, Long> byExtension) {
        public void print() {
            System.out.println("文件数: " + files);
            System.out.println("目录逻辑大小: " + ByteSize.format(totalBytes));
            byExtension.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                    .forEach(entry -> System.out.printf("  %-16s %s%n", entry.getKey(), ByteSize.format(entry.getValue())));
        }
    }
}
