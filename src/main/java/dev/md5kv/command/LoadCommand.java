package dev.md5kv.command;

import dev.md5kv.corpus.CorpusFormat;
import dev.md5kv.corpus.CorpusReader;
import dev.md5kv.corpus.CorpusRecord;
import dev.md5kv.util.ByteSize;
import dev.md5kv.util.DiskMeter;
import dev.md5kv.util.DiskUsage;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.BloomFilter;
import org.rocksdb.CompressionType;
import org.rocksdb.Filter;
import org.rocksdb.FlushOptions;
import org.rocksdb.LRUCache;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.Statistics;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

/**
 * load：把语料写入 RocksDB 并报告磁盘占用。KV 布局为 key=16 B 原始 MD5、value=18 B 身份证，
 * 模拟"用 MD5 反查身份证"的真实场景；MD5 定长且分布随机、基本压不动，决定了容量下限。
 *
 * <p>写入路径：CorpusReader → WriteBatch 批量 put → flush → 可选全量 CompactRange → 抽样 get 校验。
 * MIXED 压缩 = 普通层 LZ4、最底层 ZSTD（上层求快、底层求压缩率）。
 *
 * <p>口径注意：--disable-wal 只适用于可整体重建的 bulk-load 实验，会牺牲崩溃恢复；
 * --compact 会产生额外临时空间，最终目录大小与 DiskMeter 采样峰值应分开记录。
 */
@Command(name = "load", mixinStandardHelpOptions = true, description = "将语料加载到 RocksDB（key=原始 MD5，value=身份证）")
public final class LoadCommand implements Callable<Integer> {
    public enum Compression {NONE, SNAPPY, LZ4, ZSTD, MIXED}

    @Option(names = "--input", required = true, description = "generate 生成的语料")
    private Path input;

    @Option(names = "--format", defaultValue = "BINARY", description = "BINARY 或 CSV")
    private CorpusFormat format;

    @Option(names = "--db", required = true, description = "RocksDB 目录；不存在或为空")
    private Path dbPath;

    @Option(names = "--compression", defaultValue = "MIXED", description = "NONE/SNAPPY/LZ4/ZSTD/MIXED（上层 LZ4、底层 ZSTD）")
    private Compression compression;

    @Option(names = "--bloom-bits", defaultValue = "10", description = "Bloom bits/key；0 表示关闭")
    private double bloomBits;

    @Option(names = "--block-size-kb", defaultValue = "16", description = "SST 数据块大小")
    private long blockSizeKb;

    @Option(names = "--cache-mb", defaultValue = "128", description = "Block Cache 大小")
    private long cacheMb;

    @Option(names = "--write-buffer-mb", defaultValue = "64", description = "单个 Write Buffer 大小")
    private long writeBufferMb;

    @Option(names = "--batch-size", defaultValue = "10000", description = "WriteBatch 记录数")
    private int batchSize;

    @Option(names = "--disable-wal", description = "关闭 WAL，仅用于可整体重建的非持久 bulk-load 实验")
    private boolean disableWal;

    @Option(names = "--compact", description = "写入后执行全量 CompactRange；会产生额外临时空间")
    private boolean compact;

    @Option(names = "--verify-sample", defaultValue = "1000", description = "加载后抽样校验条数；0 表示关闭")
    private int verifySample;

    @Option(names = "--sample-ms", defaultValue = "1000", description = "目录峰值采样间隔")
    private long sampleMs;

    @Override
    public Integer call() throws Exception {
        validate();
        Path database = dbPath.toAbsolutePath().normalize();
        ensureEmptyDatabaseDirectory(database);
        Files.createDirectories(database);
        RocksDB.loadLibrary();

        long started = System.nanoTime();
        long loaded = 0;
        long peakBytes;
        try (DiskMeter meter = new DiskMeter(database, sampleMs)) {
            meter.start();
            BlockBasedTableConfig table = new BlockBasedTableConfig()
                    .setBlockSize(Math.multiplyExact(blockSizeKb, 1024L))
                    .setCacheIndexAndFilterBlocks(true)
                    .setFormatVersion(5)
                    .setIndexBlockRestartInterval(16);
            try (LRUCache cache = new LRUCache(Math.multiplyExact(cacheMb, 1L << 20));
                 Filter filter = bloomBits > 0 ? new BloomFilter(bloomBits) : null;
                 Statistics statistics = new Statistics();
                 Options options = new Options()) {
                table.setBlockCache(cache);
                if (filter != null) {
                    table.setFilterPolicy(filter);
                }
                options.setCreateIfMissing(true)
                        .setTableFormatConfig(table)
                        .setStatistics(statistics)
                        .setLevelCompactionDynamicLevelBytes(true)
                        .setWriteBufferSize(Math.multiplyExact(writeBufferMb, 1L << 20))
                        .setMaxWriteBufferNumber(3)
                        .setMaxTotalWalSize(256L << 20);
                configureCompression(options);

                try (WriteOptions writeOptions = new WriteOptions().setSync(false).setDisableWAL(disableWal);
                     RocksDB db = RocksDB.open(options, database.toString());
                     CorpusReader reader = CorpusReader.open(input, format);
                     WriteBatch batch = new WriteBatch()) {
                    List<CorpusRecord> samples = new ArrayList<>(Math.max(0, verifySample));
                    int pending = 0;
                    CorpusRecord record;
                    while ((record = reader.read()) != null) {
                        if (samples.size() < verifySample) {
                            samples.add(record);
                        }
                        batch.put(record.md5(), record.id());
                        loaded++;
                        pending++;
                        if (pending == batchSize) {
                            db.write(writeOptions, batch);
                            batch.clear();
                            pending = 0;
                        }
                        if (loaded % 1_000_000 == 0) {
                            System.out.printf("  已写入 %,d 条，耗时 %.1f 秒%n", loaded, elapsedSeconds(started));
                        }
                    }
                    if (pending > 0) {
                        db.write(writeOptions, batch);
                    }
                    try (FlushOptions flushOptions = new FlushOptions().setWaitForFlush(true)) {
                        db.flush(flushOptions);
                    }
                    if (compact) {
                        System.out.println("开始全量 CompactRange...");
                        db.compactRange();
                    }
                    verifySamples(db, samples);
                    printRocksProperties(db, loaded);
                }
            }
            meter.sampleNow();
            peakBytes = meter.peakBytes();
        }

        DiskUsage.Snapshot snapshot = DiskUsage.measure(database);
        System.out.printf("加载完成: %,d 条，%.2f 秒，%.2f 万条/秒%n",
                loaded, elapsedSeconds(started), loaded / elapsedSeconds(started) / 10_000);
        System.out.println("逻辑键值大小: " + ByteSize.format(Math.multiplyExact(loaded, 34L)));
        snapshot.print();
        System.out.println("采样构建峰值: " + ByteSize.format(peakBytes) + "（采样间隔 " + sampleMs + " ms）");
        System.out.println("WAL 模式: " + (disableWal ? "关闭（仅可重建测试）" : "开启"));
        return 0;
    }

    private void validate() {
        if (!Files.isRegularFile(input)) {
            throw new IllegalArgumentException("语料不存在: " + input);
        }
        if (bloomBits < 0 || blockSizeKb <= 0 || cacheMb < 0 || writeBufferMb <= 0 || batchSize <= 0 || verifySample < 0 || sampleMs <= 0) {
            throw new IllegalArgumentException("请检查 bloom、块、缓存、批量和采样参数");
        }
    }

    private void configureCompression(Options options) {
        CompressionType normal = switch (compression) {
            case NONE -> CompressionType.NO_COMPRESSION;
            case SNAPPY -> CompressionType.SNAPPY_COMPRESSION;
            case LZ4, MIXED -> CompressionType.LZ4_COMPRESSION;
            case ZSTD -> CompressionType.ZSTD_COMPRESSION;
        };
        options.setCompressionType(normal);
        options.setBottommostCompressionType(compression == Compression.MIXED ? CompressionType.ZSTD_COMPRESSION : normal);
    }

    private static void ensureEmptyDatabaseDirectory(Path database) throws IOException {
        if (!Files.exists(database)) {
            return;
        }
        if (!Files.isDirectory(database)) {
            throw new IOException("数据库路径不是目录: " + database);
        }
        try (Stream<Path> entries = Files.list(database)) {
            if (entries.findAny().isPresent()) {
                throw new IOException("数据库目录非空，拒绝覆盖: " + database + "；请换一个新目录");
            }
        }
    }

    private static void verifySamples(RocksDB db, List<CorpusRecord> samples) throws Exception {
        for (CorpusRecord sample : samples) {
            byte[] actual = db.get(sample.md5());
            if (!Arrays.equals(sample.id(), actual)) {
                throw new IOException("RocksDB 抽样校验失败");
            }
        }
        System.out.println("抽样键值校验通过: " + samples.size() + " 条");
    }

    private static void printRocksProperties(RocksDB db, long loaded) throws Exception {
        System.out.println("输入记录数: " + loaded);
        System.out.println("RocksDB 估计 key 数（非精确值）: " + db.getProperty("rocksdb.estimate-num-keys"));
        System.out.println("SST 总大小: " + db.getProperty("rocksdb.total-sst-files-size"));
        System.out.println("估计存活数据大小: " + db.getProperty("rocksdb.estimate-live-data-size"));
        System.out.println("待 Compaction 字节估计: " + db.getProperty("rocksdb.estimate-pending-compaction-bytes"));
    }

    private static double elapsedSeconds(long started) {
        return (System.nanoTime() - started) / 1e9;
    }
}
