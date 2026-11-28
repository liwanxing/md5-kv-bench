package dev.md5kv.corpus;

import net.datafaker.Faker;

import java.util.Locale;
import java.util.Random;

/**
 * DATAFAKER 随机生成器：同种子可重放，但不保证唯一（capacity 视为无限）。
 * 只适合功能验证和随机分布对照；精确的唯一 key 容量与压缩对比请用 ZHENGZHOU 确定性模式。
 */
public final class DatafakerIdGenerator implements IdGenerator {
    private final Faker faker;

    public DatafakerIdGenerator(long seed) {
        this.faker = new Faker(Locale.CHINA, new Random(seed));
    }

    @Override
    public String next() {
        return faker.idNumber().valid();
    }

    @Override
    public long capacity() {
        return Long.MAX_VALUE;
    }

    @Override
    public boolean uniqueIds() {
        return false;
    }
}
