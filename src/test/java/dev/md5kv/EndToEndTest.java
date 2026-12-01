package dev.md5kv;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EndToEndTest {
    @TempDir
    Path temp;

    @Test
    void generatesCsvWithExactRecordSize() throws Exception {
        Path csv = temp.resolve("sample.csv");
        int exit = Main.run("generate", "--out", csv.toString(), "--format", "CSV", "--count", "1000");
        assertEquals(0, exit);
        assertEquals(52_000, Files.size(csv));
        try (var lines = Files.lines(csv, StandardCharsets.US_ASCII)) {
            assertEquals(51, lines.findFirst().orElseThrow().length());
        }
        assertTrue(Files.readString(temp.resolve("sample.csv.meta.properties")).contains("records=1000"));
    }

    @Test
    void bulkloadKeepsEveryRecordAndMatchesLoadOnDisk() throws Exception {
        Path corpus = temp.resolve("bulk.bin");
        assertEquals(0, Main.run("generate", "--out", corpus.toString(), "--count", "60000"));

        Path bulk = temp.resolve("rocksdb-bulk");
        assertEquals(0, Main.run("bulkload", "--input", corpus.toString(), "--db", bulk.toString(),
                "--compression", "NONE", "--buckets", "16", "--threads", "2", "--batch-files", "4",
                "--verify-sample", "0", "--sample-ms", "20"));

        Path slow = temp.resolve("rocksdb-load");
        assertEquals(0, Main.run("load", "--input", corpus.toString(), "--format", "BINARY", "--db", slow.toString(),
                "--compression", "NONE", "--disable-wal", "--compact", "--verify-sample", "0", "--sample-ms", "20"));

        long bulkBytes;
        long slowBytes;
        try (Stream<Path> bulkFiles = Files.walk(bulk); Stream<Path> slowFiles = Files.walk(slow)) {
            bulkBytes = bulkFiles.filter(Files::isRegularFile).mapToLong(f -> f.toFile().length()).sum();
            slowBytes = slowFiles.filter(Files::isRegularFile).mapToLong(f -> f.toFile().length()).sum();
        }
        // bulkload 每个桶一个 SST，文件级开销（索引、过滤器、页脚）比 load 的单文件多，所以留 256 KB 或 15% 的容差
        long tolerance = Math.max(256 * 1024, slowBytes / 7);
        assertTrue(Math.abs(bulkBytes - slowBytes) < tolerance,
                "bulkload 与 load 的库大小应接近: " + bulkBytes + " vs " + slowBytes);

        assertEquals(0, Main.run("read", "--db", bulk.toString(), "--input", corpus.toString(),
                "--format", "BINARY", "--queries", "60000", "--warmup", "100", "--miss-percent", "0"));
    }

    @Test
    void getFindsRecordByIdAndReportsMiss() throws Exception {
        Path corpus = temp.resolve("get.bin");
        assertEquals(0, Main.run("generate", "--out", corpus.toString(), "--count", "2000"));
        Path db = temp.resolve("rocksdb-get");
        assertEquals(0, Main.run("load", "--input", corpus.toString(), "--format", "BINARY", "--db", db.toString(),
                "--compression", "NONE", "--disable-wal", "--compact", "--verify-sample", "0", "--sample-ms", "20"));

        // 语料第一条：郑州 410100、1948-01-01、顺序号 000，校验位由生成器算出
        String firstId = new String(Files.readAllBytes(corpus), StandardCharsets.US_ASCII).substring(0, 18);
        assertEquals(0, Main.run("get", "--db", db.toString(), "--id", firstId));
        // 不在语料里的号（地区码 110101 不在默认的郑州地区码里）
        assertEquals(2, Main.run("get", "--db", db.toString(), "--id", "110101194801010002"));
    }

    @Test
    void generatesLoadsCompactsAndQueriesRocksDb() throws Exception {
        Path corpus = temp.resolve("sample.bin");
        assertEquals(0, Main.run("generate", "--out", corpus.toString(), "--count", "2000"));
        assertEquals(68_000, Files.size(corpus));

        Path db = temp.resolve("rocksdb");
        assertEquals(0, Main.run("load", "--input", corpus.toString(), "--format", "BINARY",
                "--db", db.toString(), "--compression", "MIXED", "--batch-size", "128",
                "--disable-wal", "--compact", "--verify-sample", "100", "--sample-ms", "50"));
        assertTrue(Files.size(db.resolve("CURRENT")) > 0);

        assertEquals(0, Main.run("read", "--db", db.toString(), "--input", corpus.toString(),
                "--format", "BINARY", "--queries", "500", "--warmup", "50", "--miss-percent", "25"));
    }
}
