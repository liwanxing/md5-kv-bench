package dev.md5kv.command;

import dev.md5kv.corpus.CorpusFormat;
import dev.md5kv.corpus.DatafakerIdGenerator;
import dev.md5kv.corpus.DeterministicIdGenerator;
import dev.md5kv.corpus.IdCardChecksum;
import dev.md5kv.corpus.IdGenerator;
import dev.md5kv.util.ByteSize;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * generate：生成"身份证 + 其 MD5"语料，并同步产出 .meta.properties 元数据与 SHA-256。
 *
 * <p>设计要点：
 * <ul>
 *   <li>定长记录（见 {@link CorpusFormat}），--target-size 可精确换算条数。</li>
 *   <li>全程流式写出（8 MiB 缓冲），生成 5 GiB 也不会把数据装进内存。</li>
 *   <li>先写 .part，成功后改名为正式文件，失败则删除 .part，避免留下半截语料。</li>
 *   <li>写出时经 DigestOutputStream 顺带算 SHA-256，用于确认文件未损坏/被改动。</li>
 * </ul>
 */
@Command(name = "generate", mixinStandardHelpOptions = true, description = "生成虚构身份证和 MD5 语料")
public final class GenerateCommand implements Callable<Integer> {
    // 默认地区码：郑州市下属 12 个县级码，取自民政部国家地名信息库截至 2025-12-31 的数据
    // （与 data/regions-national-official-2025.txt 一致，不含 410100 市级码和 410101 市辖区占位码）。
    // 地区码越单一，身份证前缀重复度越高、压缩率越"好看"；
    // 要模拟全国分布、让压缩率接近真实，用 --regions-file 换成全国官方地区码（常配合 --interleave）。
    // 2026-11-30 之前这里的默认值是 14 个码，多出 410100 和 410101；旧的 zhengzhou-* 语料是按那 14 个生成的，
    // 复现它们时必须显式传
    // --regions 410100,410101,410102,410103,410104,410105,410106,410108,410122,410181,410182,410183,410184,410185
    private static final List<String> ZHENGZHOU_REGIONS = List.of(
            "410102", "410103", "410104", "410105", "410106", "410108",
            "410122", "410181", "410182", "410183", "410184", "410185"
    );

    public enum GeneratorKind {ZHENGZHOU, DATAFAKER}

    @Option(names = "--out", required = true, description = "输出文件")
    private Path out;

    @Option(names = "--format", defaultValue = "BINARY", description = "BINARY（34 B/条）或 CSV（52 B/条），默认 ${DEFAULT-VALUE}")
    private CorpusFormat format;

    @Option(names = "--count", description = "记录数；与 --target-size 二选一，默认 1000000")
    private Long count;

    @Option(names = "--target-size", description = "目标体积，例如 5GB 或 5GiB；与 --count 二选一")
    private String targetSize;

    @Option(names = "--generator", defaultValue = "ZHENGZHOU", description = "ZHENGZHOU（唯一、确定）或 DATAFAKER（随机、可能重复）")
    private GeneratorKind generatorKind;

    @Option(names = "--regions", split = ",", description = "确定性模式的 6 位地区码，逗号分隔")
    private List<String> regions = new ArrayList<>(ZHENGZHOU_REGIONS);

    @Option(names = "--regions-file", description = "确定性模式的地区码文件，每行一个，也可逗号分隔；与 --regions 同时给出时以文件为准")
    private Path regionsFile;

    @Option(names = "--interleave", description = "确定性模式按地区码优先的打散顺序生成，任意前缀段都覆盖全部地区码和日期")
    private boolean interleave;

    @Option(names = "--start-date", defaultValue = "1948-01-01", description = "起始出生日期，默认 ${DEFAULT-VALUE}")
    private LocalDate startDate;

    @Option(names = "--end-date", defaultValue = "2026-12-31", description = "结束出生日期，默认 ${DEFAULT-VALUE}")
    private LocalDate endDate;

    @Option(names = "--seed", defaultValue = "42", description = "DATAFAKER 模式随机种子")
    private long seed;

    @Option(names = "--overwrite", description = "覆盖已有输出和元数据")
    private boolean overwrite;

    @Override
    public Integer call() throws Exception {
        long records = resolveRecordCount();
        Path output = out.toAbsolutePath().normalize();
        Path part = output.resolveSibling(output.getFileName() + ".part");
        Path metadata = output.resolveSibling(output.getFileName() + ".meta.properties");
        checkOutput(output, metadata, part);
        if (regionsFile != null) {
            regions = Files.readAllLines(regionsFile, StandardCharsets.UTF_8).stream()
                    .flatMap(line -> Arrays.stream(line.split("[,\\s]+")))
                    .filter(region -> !region.isEmpty())
                    .toList();
        }
        Files.createDirectories(output.getParent());

        IdGenerator generator = createGenerator();
        if (records > generator.capacity()) {
            throw new IllegalArgumentException("请求 %d 条，但当前地区码和日期范围最多生成 %d 条".formatted(records, generator.capacity()));
        }
        if (interleave && generatorKind != GeneratorKind.ZHENGZHOU) {
            throw new IllegalArgumentException("--interleave 仅用于 ZHENGZHOU 确定性模式");
        }
        if (!generator.uniqueIds()) {
            System.err.println("警告：DATAFAKER 模式不保证唯一，不建议直接用于精确唯一 key 容量对比。");
        }

        System.out.printf("开始生成: records=%,d, format=%s, 预计大小=%s%n",
                records, format, ByteSize.format(Math.multiplyExact(records, format.bytesPerRecord())));
        long started = System.nanoTime();
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        HexFormat hex = HexFormat.of();
        boolean completed = false;
        try {
            try (OutputStream file = Files.newOutputStream(part, StandardOpenOption.CREATE,
                         StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                 DigestOutputStream digest = new DigestOutputStream(file, sha256);
                 BufferedOutputStream buffered = new BufferedOutputStream(digest, 8 << 20)) {
                for (long i = 0; i < records; i++) {
                    String id = generator.next();
                    if (i == 0 && !IdCardChecksum.isValid(id)) {
                        throw new IOException("生成器返回了无效身份证: " + id);
                    }
                    byte[] idBytes = id.getBytes(StandardCharsets.US_ASCII);
                    byte[] md5Bytes = md5.digest(idBytes);
                    if (format == CorpusFormat.BINARY) {
                        buffered.write(idBytes);
                        buffered.write(md5Bytes);
                    } else {
                        buffered.write(idBytes);
                        buffered.write(',');
                        buffered.write(hex.formatHex(md5Bytes).getBytes(StandardCharsets.US_ASCII));
                        buffered.write('\n');
                    }
                    if ((i + 1) % 1_000_000 == 0) {
                        System.out.printf("  已生成 %,d 条，耗时 %.1f 秒%n", i + 1, elapsedSeconds(started));
                    }
                }
            }
            move(part, output);
            completed = true;
        } finally {
            if (!completed) {
                Files.deleteIfExists(part);
            }
        }

        String corpusSha256 = hex.formatHex(sha256.digest());
        writeMetadata(metadata, output, records, generator, corpusSha256);
        long actualBytes = Files.size(output);
        System.out.println("输出: " + output);
        System.out.println("元数据: " + metadata);
        System.out.println("实际大小: " + ByteSize.format(actualBytes));
        System.out.printf("完成: %,d 条，%.2f 秒，%.2f 万条/秒%n",
                records, elapsedSeconds(started), records / elapsedSeconds(started) / 10_000);
        System.out.println("SHA-256: " + corpusSha256);
        return 0;
    }

    private long resolveRecordCount() {
        if (count != null && targetSize != null) {
            throw new IllegalArgumentException("--count 与 --target-size 不能同时指定");
        }
        long result;
        if (targetSize != null) {
            long bytes = ByteSize.parse(targetSize);
            result = bytes / format.bytesPerRecord();
        } else {
            result = count == null ? 1_000_000 : count;
        }
        if (result <= 0) {
            throw new IllegalArgumentException("记录数必须大于 0；目标体积至少为一条记录");
        }
        return result;
    }

    private IdGenerator createGenerator() {
        if (generatorKind == GeneratorKind.DATAFAKER) {
            return new DatafakerIdGenerator(seed);
        }
        return new DeterministicIdGenerator(regions, startDate, endDate, interleave);
    }

    private void checkOutput(Path output, Path metadata, Path part) throws IOException {
        if (!overwrite && (Files.exists(output) || Files.exists(metadata) || Files.exists(part))) {
            throw new IOException("输出、元数据或 .part 文件已存在；如需覆盖请显式指定 --overwrite");
        }
    }

    private void move(Path source, Path target) throws IOException {
        if (overwrite) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.move(source, target);
        }
    }

    private void writeMetadata(Path path, Path output, long records, IdGenerator generator, String sha256) throws IOException {
        String content = """
                schemaVersion=1
                createdAt=%s
                file=%s
                format=%s
                records=%d
                bytes=%d
                bytesPerRecord=%d
                binaryLayout=%s
                generator=%s
                uniqueIds=%s
                regions=%s
                startDate=%s
                endDate=%s
                seed=%d
                sha256=%s
                note=Synthetic test data only; not real residents or actual issued ID records.
                """.formatted(Instant.now(), output.getFileName(), format, records, Files.size(output),
                format.bytesPerRecord(), format == CorpusFormat.BINARY ? "18-byte ASCII ID + 16-byte raw MD5" : "ID,lowercaseMD5Hex+LF",
                generatorKind, generator.uniqueIds(), generatorKind == GeneratorKind.ZHENGZHOU ? String.join(",", regions) : "random",
                generatorKind == GeneratorKind.ZHENGZHOU ? startDate : "random",
                generatorKind == GeneratorKind.ZHENGZHOU ? endDate : "random", seed, sha256);
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private static double elapsedSeconds(long started) {
        return (System.nanoTime() - started) / 1e9;
    }
}
