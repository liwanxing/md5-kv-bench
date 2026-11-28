package dev.md5kv.corpus;

/** 一条语料：id 为 18 字节 ASCII 身份证，md5 为 16 字节原始 MD5（非 Hex）。 */
public record CorpusRecord(byte[] id, byte[] md5) {
}
