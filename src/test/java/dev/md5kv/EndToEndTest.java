package dev.md5kv;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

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
