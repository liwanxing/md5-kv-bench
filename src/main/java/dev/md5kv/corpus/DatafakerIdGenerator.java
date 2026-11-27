package dev.md5kv.corpus;

import net.datafaker.Faker;

import java.util.Locale;
import java.util.Random;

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
