package dev.md5kv.corpus;

/**
 * 身份证生成器。capacity() 为可用号码总数，供 generate 预先校验请求条数是否超限；
 * uniqueIds() 表示是否保证批内唯一——容量/压缩实验必须选用保证唯一的实现。
 */
public interface IdGenerator {
    String next();

    long capacity();

    boolean uniqueIds();
}
