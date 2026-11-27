package dev.md5kv.corpus;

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
