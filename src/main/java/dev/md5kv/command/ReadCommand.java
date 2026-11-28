package dev.md5kv.command;

import dev.md5kv.corpus.CorpusFormat;
import dev.md5kv.corpus.CorpusReader;
import dev.md5kv.corpus.CorpusRecord;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.LRUCache;
import org.rocksdb.Options;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;

/**
 * read：随机点查基准，输出 QPS 与 p50/p95/p99，并在查询中校验命中/未命中是否符合预期。
 *
 * <p>口径限制（重要）：这是独立进程内、带预热的热缓存测试，不等于清操作系统页缓存后的冷读；
 * 查询 key 取语料最前面的 N 条，而非全量随机抽样。库远大于内存时，本结果会偏乐观。
 */
@Command(name = "read", mixinStandardHelpOptions = true, description = "RocksDB 随机点查基准（进程内热缓存口径）")
public final class ReadCommand implements Callable<Integer> {
    @Option(names = "--db", required = true, description = "已加载的 RocksDB 目录")
    private Path dbPath;

    @Option(names = "--input", required = true, description = "同一批语料，用于构造命中查询")
    private Path input;

    @Option(names = "--format", defaultValue = "BINARY", description = "BINARY 或 CSV")
    private CorpusFormat format;

    @Option(names = "--queries", defaultValue = "100000", description = "正式查询次数")
    private int queries;

    @Option(names = "--warmup", defaultValue = "10000", description = "预热查询次数")
    private int warmup;

    @Option(names = "--miss-percent", defaultValue = "0", description = "不存在 key 的比例 0-100")
    private int missPercent;

    @Option(names = "--cache-mb", defaultValue = "128", description = "Block Cache 大小")
    private long cacheMb;

    @Option(names = "--seed", defaultValue = "42", description = "命中/未命中查询顺序种子")
    private long seed;

    @Override
    public Integer call() throws Exception {
        if (queries <= 0 || warmup < 0 || missPercent < 0 || missPercent > 100 || cacheMb < 0) {
            throw new IllegalArgumentException("无效查询、预热、未命中率或缓存参数");
        }
        List<byte[]> keys = loadKeys();
        RocksDB.loadLibrary();
        BlockBasedTableConfig table = new BlockBasedTableConfig();
        try (LRUCache cache = new LRUCache(cacheMb << 20);
             Options options = new Options()) {
            table.setBlockCache(cache);
            options.setTableFormatConfig(table);
            try (RocksDB db = RocksDB.openReadOnly(options, dbPath.toAbsolutePath().normalize().toString());
                 ReadOptions readOptions = new ReadOptions()) {
                Random random = new Random(seed);
                for (int i = 0; i < warmup; i++) {
                    db.get(readOptions, makeQuery(keys.get(i % keys.size()), random).key());
                }
                random = new Random(seed);
                long[] latencies = new long[queries];
                long started = System.nanoTime();
                for (int i = 0; i < queries; i++) {
                    Query query = makeQuery(keys.get(i % keys.size()), random);
                    long before = System.nanoTime();
                    byte[] value = db.get(readOptions, query.key());
                    latencies[i] = System.nanoTime() - before;
                    if (query.expectMiss() ? value != null : value == null) {
                        throw new IOException("查询正确性校验失败，位置: " + i);
                    }
                }
                double seconds = (System.nanoTime() - started) / 1e9;
                Arrays.sort(latencies);
                System.out.printf("查询: %,d 次，未命中比例=%d%%，耗时=%.3f 秒，QPS=%,.0f%n",
                        queries, missPercent, seconds, queries / seconds);
                System.out.printf("延迟 p50=%.3f ms，p95=%.3f ms，p99=%.3f ms%n",
                        percentile(latencies, 0.50) / 1e6,
                        percentile(latencies, 0.95) / 1e6,
                        percentile(latencies, 0.99) / 1e6);
                System.out.println("注意：这是独立进程内测试，包含预热；不能等同于清操作系统页缓存后的冷读。");
            }
        }
        return 0;
    }

    private List<byte[]> loadKeys() throws IOException {
        if (queries <= 0) {
            throw new IllegalArgumentException("queries 必须大于 0");
        }
        List<byte[]> keys = new ArrayList<>(queries);
        try (CorpusReader reader = CorpusReader.open(input, format)) {
            CorpusRecord record;
            while (keys.size() < queries && (record = reader.read()) != null) {
                keys.add(record.md5());
            }
        }
        if (keys.isEmpty()) {
            throw new IOException("语料为空");
        }
        return keys;
    }

    private Query makeQuery(byte[] original, Random random) {
        boolean miss = random.nextInt(100) < missPercent;
        return new Query(miss ? negativeKey(original) : original, miss);
    }

    private record Query(byte[] key, boolean expectMiss) {
    }

    // 构造"一定不存在"的未命中 key：翻转首字节最低位，改动最小且分布与真实 key 一致
    private static byte[] negativeKey(byte[] original) {
        byte[] key = original.clone();
        key[0] ^= 1;
        return key;
    }

    private static long percentile(long[] sorted, double percentile) {
        int index = (int) Math.ceil(percentile * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))];
    }
}
