package dev.md5kv.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ByteSizeTest {
    @Test
    void distinguishesDecimalAndBinaryUnits() {
        assertEquals(5_000_000_000L, ByteSize.parse("5GB"));
        assertEquals(5L * (1L << 30), ByteSize.parse("5GiB"));
        assertEquals(500_000_000L, ByteSize.parse("500 MB"));
        assertEquals(34, ByteSize.parse("34"));
    }

    @Test
    void rejectsInvalidValues() {
        assertThrows(IllegalArgumentException.class, () -> ByteSize.parse("5G"));
        assertThrows(IllegalArgumentException.class, () -> ByteSize.parse("abc"));
    }
}
