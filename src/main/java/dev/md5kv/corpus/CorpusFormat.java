package dev.md5kv.corpus;

/**
 * 语料的定长记录布局：BINARY = 18 B 身份证 + 16 B 原始 MD5 = 34 B；
 * CSV = 18 B 身份证 + ',' + 32 位小写 MD5 Hex + LF = 52 B。
 * 定长是 --target-size 精确换算条数、以及读取端按固定长度切分（无需分隔符扫描）的基础。
 */
public enum CorpusFormat {
    BINARY(34),
    CSV(52);

    private final int bytesPerRecord;

    CorpusFormat(int bytesPerRecord) {
        this.bytesPerRecord = bytesPerRecord;
    }

    public int bytesPerRecord() {
        return bytesPerRecord;
    }
}
