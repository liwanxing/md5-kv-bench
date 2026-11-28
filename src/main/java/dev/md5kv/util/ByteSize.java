package dev.md5kv.util;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 字节数解析与格式化。十进制 KB/MB/GB/TB 按 1000 进制，二进制 KiB/MiB/GiB/TiB 按 1024 进制，
 * 二者不可混用（5GB ≠ 5GiB），--target-size 的换算依赖这一区分。
 */
public final class ByteSize {
    private static final Pattern PATTERN = Pattern.compile("(?i)^\\s*(\\d+)\\s*(B|KB|KIB|MB|MIB|GB|GIB|TB|TIB)?\\s*$");

    private ByteSize() {
    }

    public static long parse(String text) {
        Matcher matcher = PATTERN.matcher(text);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("无效大小: " + text + "，示例: 500MB、5GB、5GiB");
        }
        long value = Long.parseLong(matcher.group(1));
        String unit = matcher.group(2) == null ? "B" : matcher.group(2).toUpperCase(Locale.ROOT);
        long multiplier = switch (unit) {
            case "B" -> 1L;
            case "KB" -> 1_000L;
            case "KIB" -> 1L << 10;
            case "MB" -> 1_000_000L;
            case "MIB" -> 1L << 20;
            case "GB" -> 1_000_000_000L;
            case "GIB" -> 1L << 30;
            case "TB" -> 1_000_000_000_000L;
            case "TIB" -> 1L << 40;
            default -> throw new IllegalArgumentException("未知单位: " + unit);
        };
        return Math.multiplyExact(value, multiplier);
    }

    public static String format(long bytes) {
        return "%d B (%.3f GB / %.3f GiB)".formatted(bytes, bytes / 1e9, bytes / (double) (1L << 30));
    }
}
