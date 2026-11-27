package dev.md5kv.corpus;

public interface IdGenerator {
    String next();

    long capacity();

    boolean uniqueIds();
}
