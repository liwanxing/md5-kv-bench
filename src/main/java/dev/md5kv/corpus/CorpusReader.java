package dev.md5kv.corpus;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;

/**
 * 统一读取两种语料，load 与 read 共用。BINARY 按 34 B 定长切分并拒绝末尾不完整记录；
 * CSV 校验"18 位身份证,32 位小写 MD5 Hex"，并把 Hex 解码回 16 字节原始 MD5，
 * 使两种格式对上层输出完全一致（id=18 B，md5=16 B）。
 */
public final class CorpusReader implements AutoCloseable {
    private final CorpusFormat format;
    private final InputStream binaryInput;
    private final BufferedReader csvInput;
    private final HexFormat hex = HexFormat.of();

    private CorpusReader(CorpusFormat format, InputStream binaryInput, BufferedReader csvInput) {
        this.format = format;
        this.binaryInput = binaryInput;
        this.csvInput = csvInput;
    }

    public static CorpusReader open(Path path, CorpusFormat format) throws IOException {
        if (format == CorpusFormat.BINARY) {
            return new CorpusReader(format, new BufferedInputStream(Files.newInputStream(path), 8 << 20), null);
        }
        return new CorpusReader(format, null, Files.newBufferedReader(path, StandardCharsets.US_ASCII));
    }

    public CorpusRecord read() throws IOException {
        return format == CorpusFormat.BINARY ? readBinary() : readCsv();
    }

    /**
     * 批量读取（仅 BINARY）：往 buffer 里装满完整记录，返回条数；文件读完返回 -1。
     * 不为每条记录分配对象，供 bulkload 这类要顺序扫完上百 GB 的场景使用。
     */
    public int readBlock(byte[] buffer) throws IOException {
        if (format != CorpusFormat.BINARY) {
            throw new IllegalStateException("readBlock 仅支持 BINARY 语料");
        }
        int recordSize = CorpusFormat.BINARY.bytesPerRecord();
        int capacity = buffer.length / recordSize * recordSize;
        int filled = 0;
        while (filled < capacity) {
            int read = binaryInput.read(buffer, filled, capacity - filled);
            if (read < 0) {
                break;
            }
            filled += read;
        }
        if (filled == 0) {
            return -1;
        }
        if (filled % recordSize != 0) {
            throw new EOFException("二进制语料末尾存在不完整记录: " + filled % recordSize + " 字节");
        }
        return filled / recordSize;
    }

    private CorpusRecord readBinary() throws IOException {
        byte[] row = binaryInput.readNBytes(CorpusFormat.BINARY.bytesPerRecord());
        if (row.length == 0) {
            return null;
        }
        if (row.length != CorpusFormat.BINARY.bytesPerRecord()) {
            throw new EOFException("二进制语料末尾存在不完整记录: " + row.length + " 字节");
        }
        byte[] id = new byte[18];
        byte[] md5 = new byte[16];
        System.arraycopy(row, 0, id, 0, 18);
        System.arraycopy(row, 18, md5, 0, 16);
        return new CorpusRecord(id, md5);
    }

    private CorpusRecord readCsv() throws IOException {
        String line = csvInput.readLine();
        if (line == null) {
            return null;
        }
        if (line.length() != 51 || line.charAt(18) != ',') {
            throw new IOException("无效 CSV 记录，期望 18 位身份证 + 逗号 + 32 位 MD5");
        }
        String id = line.substring(0, 18);
        String md5 = line.substring(19);
        if (!IdCardChecksum.isValid(id) || !md5.matches("[0-9a-f]{32}")) {
            throw new IOException("CSV 记录校验失败");
        }
        return new CorpusRecord(id.getBytes(StandardCharsets.US_ASCII), hex.parseHex(md5));
    }

    @Override
    public void close() throws IOException {
        if (binaryInput != null) {
            binaryInput.close();
        }
        if (csvInput != null) {
            csvInput.close();
        }
    }
}
