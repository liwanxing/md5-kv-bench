package dev.md5kv.command;

import dev.md5kv.corpus.CorpusFormat;
import dev.md5kv.corpus.CorpusReader;
import dev.md5kv.corpus.CorpusRecord;
import dev.md5kv.util.ByteSize;
import dev.md5kv.util.DiskUsage;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.BloomFilter;
import org.rocksdb.CompressionType;
import org.rocksdb.EnvOptions;
import org.rocksdb.IngestExternalFileOptions;
import org.rocksdb.LRUCache;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.SstFileWriter;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * bulkload：批量导入。多线程，适合反复重建大库做验证。
 *
 * <p>四步：①按 key 高位分桶写到临时文件；②每个桶读进内存排好序，直接写成 SST；③分批 ingest 进库；
 * ④按桶范围逐段 CompactRange，把数据落到最底层，得到与逐条写入相同的层级形态。
 *
 * <p>与 load 的区别：load 走逐条写入，由 RocksDB 自动合并，最慢但最"普通"；
 * bulkload 跳过中间合并，适合反复重建。两者的最终占用和查询速度可比，导入耗时不可比。
 * 峰值磁盘约为"语料大小 + 最终库大小"与"最终库大小的 2 倍"中较小者再加一批 SST。
 */
@Command(name = "bulkload", mixinStandardHelpOptions = true, description = "批量导入 RocksDB（分桶排序后直接生成 SST，多线程）")
public final class BulkLoadCommand implements Callable<Integer> {
    private static final int ID_BYTES = 18;
    private static final int KEY_BYTES = 16;
    private static final int RECORD_BYTES = ID_BYTES + KEY_BYTES;

    @Option(names = "--input", required = true, description = "generate 生成的 BINARY 语料")
    private Path input;

    @Option(names = "--db", required = true, description = "RocksDB 目录；不存在或为空")
    private Path dbPath;

    @Option(names = "--compression", defaultValue = "MIXED", description = "NONE/SNAPPY/LZ4/ZSTD/MIXED（MIXED 在此等于 ZSTD，因为数据全部落在最底层）")
    private LoadCommand.Compression compression;

    @Option(names = "--bloom-bits", defaultValue = "10", description = "Bloom bits/key；0 表示关闭")
    private double bloomBits;

    @Option(names = "--block-size-kb", defaultValue = "16", description = "SST 数据块大小")
    private long blockSizeKb;

    @Option(names = "--buckets", defaultValue = "1024", description = "分桶数，2 的幂；每个桶必须能装进内存")
    private int buckets;

    @Option(names = "--threads", defaultValue = "0", description = "排序与写 SST 的线程数；0 表示 CPU 核数减 2")
    private int threads;

    @Option(names = "--work-dir", description = "临时目录，放分桶文件和 SST；默认在库目录旁的 <库名>-work，应与库同盘")
    private Path workDirOption;

    @Option(names = "--batch-files", defaultValue = "256", description = "每次 ingest 的 SST 个数")
    private int batchFiles;

    @Option(names = "--verify-sample", defaultValue = "1000", description = "完成后抽样校验条数；0 表示关闭")
    private int verifySample;

    @Option(names = "--sample-ms", defaultValue = "100", description = "库目录与临时目录合计大小的峰值采样间隔")
    private long sampleMs;

    @Option(names = "--skip-leveling", description = "跳过第 ④ 步；此时数据全部堆在最上层，查询会偏慢")
    private boolean skipLeveling;

    @Override
    public Integer call() throws Exception {
        validate();
        Path database = dbPath.toAbsolutePath().normalize();
        Path work = workDirOption == null
                ? database.resolveSibling(database.getFileName() + "-work")
                : workDirOption.toAbsolutePath().normalize();
        ensureEmpty(database, "数据库目录");
        ensureEmpty(work, "临时目录");
        Files.createDirectories(database);
        Files.createDirectories(work);
        int bits = Integer.numberOfTrailingZeros(buckets);
        int workers = threads == 0 ? Math.max(1, Runtime.getRuntime().availableProcessors() - 2) : threads;

        RocksDB.loadLibrary();
        long started = System.nanoTime();
        long total;
        try (PeakMeter meter = new PeakMeter(database, work, sampleMs)) {
            meter.start();
            List<CorpusRecord> samples = new ArrayList<>(Math.max(0, verifySample));
            Path bucketDir = work.resolve("buckets");
            Path sstDir = work.resolve("sst");
            Files.createDirectories(bucketDir);
            Files.createDirectories(sstDir);

            total = partition(bits, bucketDir, samples);
            long afterPartition = System.nanoTime();
            System.out.printf("① 分桶完成: %,d 条，%.1f 秒%n", total, seconds(started, afterPartition));

            List<Path> ssts = buildSsts(bits, bucketDir, sstDir, workers);
            long afterSst = System.nanoTime();
            System.out.printf("② 排序并生成 SST 完成: %,d 个文件，%d 线程，%.1f 秒（累计 %.1f 秒）%n",
                    ssts.size(), workers, seconds(afterPartition, afterSst), seconds(started, afterSst));

            ingest(database, ssts);
            long afterIngest = System.nanoTime();
            System.out.printf("③ 导入完成: %.1f 秒（累计 %.1f 秒）%n",
                    seconds(afterSst, afterIngest), seconds(started, afterIngest));

            if (!skipLeveling) {
                level(database, bits);
                long afterLevel = System.nanoTime();
                System.out.printf("④ 整理到最底层完成: %.1f 秒（累计 %.1f 秒）%n",
                        seconds(afterIngest, afterLevel), seconds(started, afterLevel));
            }

            try (LRUCache cache = new LRUCache(128L << 20); Options options = new Options()) {
                tableConfig(cache, options).setDisableAutoCompactions(true);
                try (RocksDB db = RocksDB.open(options, database.toString())) {
                    verifySamples(db, samples);
                    printRocksProperties(db);
                }
            }
            meter.sampleNow();
            System.out.println("磁盘峰值（库目录 + 临时目录，采样口径）: " + ByteSize.format(meter.peakBytes()));
        }
        System.out.printf("批量导入完成: %,d 条，%.2f 秒%n", total, seconds(started, System.nanoTime()));
        DiskUsage.measure(database).print();
        System.out.println("最终目录: " + database);
        System.out.println("临时目录（可直接删除）: " + work);
        return 0;
    }

    private void validate() {
        if (!Files.isRegularFile(input)) {
            throw new IllegalArgumentException("语料不存在: " + input);
        }
        if (bloomBits < 0 || blockSizeKb <= 0 || batchFiles <= 0 || verifySample < 0 || sampleMs <= 0 || threads < 0) {
            throw new IllegalArgumentException("请检查 bloom、块、线程、批量和采样参数");
        }
        if (buckets < 2 || buckets > 32768 || Integer.bitCount(buckets) != 1) {
            throw new IllegalArgumentException("--buckets 必须是 2 的幂，范围 2 到 32768");
        }
    }

    /** ① 顺序扫一遍语料，按 key 的前 bits 位写到对应桶文件。 */
    private long partition(int bits, Path bucketDir, List<CorpusRecord> samples) throws IOException {
        int shift = 16 - bits;
        int bufferSize = Math.max(64 << 10, (256 << 20) / buckets);
        List<OutputStream> outputs = new ArrayList<>(buckets);
        long count = 0;
        long phaseStart = System.nanoTime();
        try {
            for (int i = 0; i < buckets; i++) {
                outputs.add(new BufferedOutputStream(Files.newOutputStream(bucketDir.resolve("b" + i + ".tmp")), bufferSize));
            }
            byte[] block = new byte[64 << 20];
            try (CorpusReader reader = CorpusReader.open(input, CorpusFormat.BINARY)) {
                int records;
                while ((records = reader.readBlock(block)) >= 0) {
                    for (int r = 0; r < records; r++) {
                        int offset = r * RECORD_BYTES;
                        int bucketIndex = (((block[offset + ID_BYTES] & 0xFF) << 8)
                                | (block[offset + ID_BYTES + 1] & 0xFF)) >>> shift;
                        outputs.get(bucketIndex).write(block, offset, RECORD_BYTES);
                        count++;
                        if (samples.size() < verifySample) {
                            samples.add(new CorpusRecord(
                                    Arrays.copyOfRange(block, offset, offset + ID_BYTES),
                                    Arrays.copyOfRange(block, offset + ID_BYTES, offset + RECORD_BYTES)));
                        }
                    }
                    if (count % 20_000_000 < records) {
                        System.out.printf("  已分桶 %,d 条，%.1f 秒%n", count, seconds(phaseStart, System.nanoTime()));
                    }
                }
            }
            return count;
        } finally {
            IOException failure = null;
            for (OutputStream output : outputs) {
                try {
                    output.close();
                } catch (IOException e) {
                    failure = e;
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    /** ② 每个桶一个任务：读进内存、排序、写成 SST，然后删除桶文件。 */
    private List<Path> buildSsts(int bits, Path bucketDir, Path sstDir, int workers) throws Exception {
        List<Path> bucketFiles;
        try (Stream<Path> files = Files.list(bucketDir)) {
            bucketFiles = files.filter(Files::isRegularFile).toList();
        }
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<Path>> futures = new ArrayList<>();
            for (Path bucketFile : bucketFiles) {
                if (Files.size(bucketFile) == 0) {
                    Files.delete(bucketFile);
                    continue;
                }
                futures.add(pool.submit(() -> {
                    Path sst = sstDir.resolve(bucketFile.getFileName().toString().replace(".tmp", ".sst"));
                    sortAndWrite(bits, bucketFile, sst);
                    Files.delete(bucketFile);
                    return sst;
                }));
            }
            List<Path> result = new ArrayList<>(futures.size());
            int done = 0;
            long phaseStart = System.nanoTime();
            for (Future<Path> future : futures) {
                result.add(future.get());
                done++;
                if (done % 128 == 0) {
                    System.out.printf("  已生成 SST %,d / %,d 个，%.1f 秒%n",
                            done, futures.size(), seconds(phaseStart, System.nanoTime()));
                }
            }
            result.sort(Comparator.comparingInt(BulkLoadCommand::bucketNumber));
            return result;
        } catch (ExecutionException e) {
            pool.shutdownNow();
            throw e.getCause() instanceof Exception exception ? exception : e;
        } finally {
            pool.shutdown();
        }
    }

    private static int bucketNumber(Path sst) {
        String name = sst.getFileName().toString();
        return Integer.parseInt(name.substring(1, name.length() - 4));
    }

    private void sortAndWrite(int bits, Path bucketFile, Path sst) throws Exception {
        byte[] data = Files.readAllBytes(bucketFile);
        int count = data.length / RECORD_BYTES;
        // 排序键 = MD5 第 2 到第 9 字节。同一桶内排在这些字节之前的高位完全相同，按它排序就是字典序；
        // 异或符号位后，无符号比较等价于有符号比较，才能直接用 long 比较。
        long[] keys = new long[count];
        int[] order = new int[count];
        // 排序键从"分桶位之后"的第一个字节算起：桶号占了前 bits 位，也就是前 bits/8 个完整字节，
        // 这些字节在同桶内完全相同。跳过它们后按 8 字节比较，就是字典序。
        // 异或符号位后，无符号比较等价于有符号比较，才能直接用 long 比较。
        int keyOffset = bits / 8;
        for (int i = 0; i < count; i++) {
            keys[i] = prefix(data, i * RECORD_BYTES + ID_BYTES + keyOffset) ^ Long.MIN_VALUE;
            order[i] = i;
        }
        sort(keys, order, count);
        fixTies(data, keys, order, count);

        // 必须先配好 Options 再创建 SstFileWriter：写入器在构造时就把配置拷走了，之后再改不生效，
        // 结果会按默认值（Snappy）压缩。
        try (Options options = new Options()) {
            options.setTableFormatConfig(tableConfig()).setCompressionType(compressionType());
            try (EnvOptions envOptions = new EnvOptions(); SstFileWriter writer = new SstFileWriter(envOptions, options)) {
                writer.open(sst.toString());
                byte[] key = new byte[KEY_BYTES];
                byte[] value = new byte[ID_BYTES];
                for (int i = 0; i < count; i++) {
                    int offset = order[i] * RECORD_BYTES;
                    if (i > 0 && compareKeys(data, order[i - 1], order[i]) >= 0) {
                        throw new IOException("桶内排序结果不是严格递增，位置 " + i + " / " + count
                                + "，文件 " + bucketFile.getFileName() + "，前一条 " + hexKey(data, order[i - 1])
                                + "，本条 " + hexKey(data, order[i]));
                    }
                    System.arraycopy(data, offset, value, 0, ID_BYTES);
                    System.arraycopy(data, offset + ID_BYTES, key, 0, KEY_BYTES);
                    writer.put(key, value);
                }
                writer.finish();
            }
        }
    }

    private static String hexKey(byte[] data, int record) {
        StringBuilder text = new StringBuilder(KEY_BYTES * 2);
        for (int i = 0; i < KEY_BYTES; i++) {
            text.append(String.format("%02x", data[record * RECORD_BYTES + ID_BYTES + i] & 0xFF));
        }
        return text.toString();
    }

    /** ③ 分批 ingest。各桶 SST 的范围互不重叠，所以不会触发 RocksDB 被动合并。 */
    private void ingest(Path database, List<Path> ssts) throws Exception {
        long phaseStart = System.nanoTime();
        try (LRUCache cache = new LRUCache(128L << 20); Options options = new Options();
             IngestExternalFileOptions ingestOptions = new IngestExternalFileOptions().setMoveFiles(true)) {
            tableConfig(cache, options).setCreateIfMissing(true).setDisableAutoCompactions(true);
            applyCompression(options);
            try (RocksDB db = RocksDB.open(options, database.toString())) {
                for (int from = 0; from < ssts.size(); from += batchFiles) {
                    List<Path> batch = ssts.subList(from, Math.min(from + batchFiles, ssts.size()));
                    List<String> paths = batch.stream().map(path -> path.toAbsolutePath().toString()).toList();
                    db.ingestExternalFile(paths, ingestOptions);
                    // moveFiles 只在同盘等条件满足时生效；被复制而不是被移动的源文件在这里清掉，控制峰值
                    for (Path path : batch) {
                        Files.deleteIfExists(path);
                    }
                    System.out.printf("  已导入 SST %,d / %,d 个，%.1f 秒%n",
                            Math.min(from + batchFiles, ssts.size()), ssts.size(), seconds(phaseStart, System.nanoTime()));
                }
            }
        }
    }

    /** ④ 按桶范围逐段 CompactRange：每次只动一个桶的数据，峰值只多一个桶的大小。 */
    private void level(Path database, int bits) throws Exception {
        long phaseStart = System.nanoTime();
        int ranges = 1 << bits;
        try (LRUCache cache = new LRUCache(128L << 20); Options options = new Options()) {
            tableConfig(cache, options).setDisableAutoCompactions(true);
            applyCompression(options);
            try (RocksDB db = RocksDB.open(options, database.toString())) {
                for (int i = 0; i < ranges; i++) {
                    db.compactRange(bucketStart(i, bits), bucketEnd(i, bits));
                    if ((i + 1) % 64 == 0) {
                        System.out.printf("  已整理 %,d / %,d 个范围，%.1f 秒%n",
                                i + 1, ranges, seconds(phaseStart, System.nanoTime()));
                    }
                }
            }
        }
    }

    private Options tableConfig(LRUCache cache, Options options) {
        BlockBasedTableConfig table = tableConfig();
        table.setBlockCache(cache);
        return options.setTableFormatConfig(table).setLevelCompactionDynamicLevelBytes(true);
    }

    private BlockBasedTableConfig tableConfig() {
        BlockBasedTableConfig table = new BlockBasedTableConfig()
                .setBlockSize(Math.multiplyExact(blockSizeKb, 1024L))
                .setCacheIndexAndFilterBlocks(true)
                .setFormatVersion(5)
                .setIndexBlockRestartInterval(16);
        if (bloomBits > 0) {
            table.setFilterPolicy(new BloomFilter(bloomBits));
        }
        return table;
    }

    /**
     * 库自身的压缩设置。CompactRange 新生成的文件按它压缩，而不是沿用源文件的设置；
     * 不设的话会用 Options 的默认值（Snappy），整理之后库就被悄悄压缩了。
     * MIXED 与 load 保持一致：普通层 LZ4，最底层 ZSTD。
     */
    private void applyCompression(Options options) {
        CompressionType normal = compression == LoadCommand.Compression.MIXED
                ? CompressionType.LZ4_COMPRESSION : compressionType();
        options.setCompressionType(normal).setBottommostCompressionType(compressionType());
    }

    private CompressionType compressionType() {
        return switch (compression) {
            case NONE -> CompressionType.NO_COMPRESSION;
            case SNAPPY -> CompressionType.SNAPPY_COMPRESSION;
            case LZ4 -> CompressionType.LZ4_COMPRESSION;
            case ZSTD, MIXED -> CompressionType.ZSTD_COMPRESSION;
        };
    }

    private static long prefix(byte[] data, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (data[offset + i] & 0xFF);
        }
        return value;
    }

    /** 桶的起始 key：高 bits 位是桶号，其余为 0。 */
    private static byte[] bucketStart(int bucket, int bits) {
        int top = bucket << (16 - bits);
        byte[] key = new byte[KEY_BYTES];
        key[0] = (byte) (top >> 8);
        key[1] = (byte) top;
        return key;
    }

    /** 桶的结束 key：高 bits 位是桶号，其余全为 1。compactRange 的区间是闭区间，所以不能直接用下一桶的起始 key。 */
    private static byte[] bucketEnd(int bucket, int bits) {
        int top = (bucket << (16 - bits)) | ((1 << (16 - bits)) - 1);
        byte[] key = new byte[KEY_BYTES];
        Arrays.fill(key, (byte) 0xFF);
        key[0] = (byte) (top >> 8);
        key[1] = (byte) top;
        return key;
    }

    /** 排序键（前 8 字节）恰好相同的记录，按完整 key 再排一次，保证写入 SST 时严格递增。 */
    private static void fixTies(byte[] data, long[] keys, int[] order, int count) {
        for (int i = 1; i < count; i++) {
            if (keys[i] != keys[i - 1]) {
                continue;
            }
            int j = i;
            while (j > 0 && keys[j] == keys[j - 1] && compareKeys(data, order[j], order[j - 1]) < 0) {
                swap(keys, order, j, j - 1);
                j--;
            }
        }
    }

    private static int compareKeys(byte[] data, int left, int right) {
        int leftOffset = left * RECORD_BYTES + ID_BYTES;
        int rightOffset = right * RECORD_BYTES + ID_BYTES;
        for (int i = 0; i < KEY_BYTES; i++) {
            int difference = (data[leftOffset + i] & 0xFF) - (data[rightOffset + i] & 0xFF);
            if (difference != 0) {
                return difference;
            }
        }
        return 0;
    }

    /** 双数组快速排序：keys 是排序键，order 是记录下标。小区间用插入排序；先处理小的一半，栈深度不超过对数级。 */
    private static void sort(long[] keys, int[] order, int count) {
        if (count < 2) {
            return;
        }
        int[] stack = new int[128];
        int top = 0;
        stack[top++] = 0;
        stack[top++] = count - 1;
        while (top > 0) {
            int high = stack[--top];
            int low = stack[--top];
            while (low < high) {
                if (high - low < 24) {
                    insertionSort(keys, order, low, high);
                    break;
                }
                int middle = low + (high - low) / 2;
                if (keys[middle] < keys[low]) {
                    swap(keys, order, low, middle);
                }
                if (keys[high] < keys[low]) {
                    swap(keys, order, low, high);
                }
                if (keys[high] < keys[middle]) {
                    swap(keys, order, middle, high);
                }
                swap(keys, order, middle, high - 1);
                long pivot = keys[high - 1];
                int i = low;
                int j = high - 1;
                while (true) {
                    while (keys[++i] < pivot) {
                        // 向右走到第一个不小于 pivot 的位置
                    }
                    while (keys[--j] > pivot) {
                        // 向左走到第一个不大于 pivot 的位置
                    }
                    if (i >= j) {
                        break;
                    }
                    swap(keys, order, i, j);
                }
                swap(keys, order, i, high - 1);
                if (i - low < high - i) {
                    stack[top++] = i + 1;
                    stack[top++] = high;
                    high = i - 1;
                } else {
                    stack[top++] = low;
                    stack[top++] = i - 1;
                    low = i + 1;
                }
            }
        }
    }

    private static void insertionSort(long[] keys, int[] order, int low, int high) {
        for (int i = low + 1; i <= high; i++) {
            long key = keys[i];
            int index = order[i];
            int j = i - 1;
            while (j >= low && keys[j] > key) {
                keys[j + 1] = keys[j];
                order[j + 1] = order[j];
                j--;
            }
            keys[j + 1] = key;
            order[j + 1] = index;
        }
    }

    private static void swap(long[] keys, int[] order, int left, int right) {
        long key = keys[left];
        keys[left] = keys[right];
        keys[right] = key;
        int index = order[left];
        order[left] = order[right];
        order[right] = index;
    }

    private static void verifySamples(RocksDB db, List<CorpusRecord> samples) throws Exception {
        for (CorpusRecord sample : samples) {
            if (!Arrays.equals(sample.id(), db.get(sample.md5()))) {
                throw new IOException("RocksDB 抽样校验失败");
            }
        }
        System.out.println("抽样键值校验通过: " + samples.size() + " 条");
    }

    private static void printRocksProperties(RocksDB db) throws Exception {
        System.out.println("RocksDB 估计 key 数（非精确值）: " + db.getProperty("rocksdb.estimate-num-keys"));
        System.out.println("SST 总大小: " + db.getProperty("rocksdb.total-sst-files-size"));
        for (int level = 0; level < 7; level++) {
            String files = db.getProperty("rocksdb.num-files-at-level" + level);
            if (!"0".equals(files)) {
                System.out.println("第 " + level + " 层文件数: " + files);
            }
        }
    }

    private static void ensureEmpty(Path directory, String label) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        if (!Files.isDirectory(directory)) {
            throw new IOException(label + "路径不是目录: " + directory);
        }
        try (Stream<Path> entries = Files.list(directory)) {
            if (entries.findAny().isPresent()) {
                throw new IOException(label + "非空，拒绝覆盖: " + directory + "；请换一个新目录");
            }
        }
    }

    private static double seconds(long from, long to) {
        return (to - from) / 1e9;
    }

    /** 库目录与临时目录合计大小的峰值采样。两个目录分开取峰值再相加会偏大，所以合并采样。 */
    private static final class PeakMeter implements AutoCloseable {
        private final Path first;
        private final Path second;
        private final long intervalMillis;
        private volatile long peakBytes;
        private volatile boolean running;
        private Thread thread;

        PeakMeter(Path first, Path second, long intervalMillis) {
            this.first = first;
            this.second = second;
            this.intervalMillis = intervalMillis;
        }

        void start() {
            running = true;
            thread = new Thread(this::loop, "bulkload-peak-meter");
            thread.setDaemon(true);
            thread.start();
        }

        void sampleNow() throws IOException {
            long current = DiskUsage.measure(first).totalBytes() + DiskUsage.measure(second).totalBytes();
            peakBytes = Math.max(peakBytes, current);
        }

        long peakBytes() {
            return peakBytes;
        }

        private void loop() {
            try {
                while (running) {
                    sampleNow();
                    Thread.sleep(intervalMillis);
                }
            } catch (IOException | InterruptedException e) {
                running = false;
            }
        }

        @Override
        public void close() throws IOException {
            running = false;
            if (thread != null) {
                try {
                    thread.join(Math.max(intervalMillis * 4, 2000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            sampleNow();
        }
    }
}
