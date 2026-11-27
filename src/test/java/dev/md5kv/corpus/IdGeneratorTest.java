package dev.md5kv.corpus;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdGeneratorTest {
    @Test
    void deterministicIdsAreValidUniqueAndReplayable() {
        List<String> regions = List.of("410100", "410102");
        DeterministicIdGenerator first = new DeterministicIdGenerator(regions,
                LocalDate.of(1990, 1, 1), LocalDate.of(1990, 1, 10));
        DeterministicIdGenerator replay = new DeterministicIdGenerator(regions,
                LocalDate.of(1990, 1, 1), LocalDate.of(1990, 1, 10));
        Set<String> unique = new HashSet<>();
        for (int i = 0; i < 20_000; i++) {
            String id = first.next();
            assertTrue(IdCardChecksum.isValid(id));
            assertEquals(id, replay.next());
            assertTrue(unique.add(id));
        }
        assertEquals(20_000, first.capacity());
        assertThrows(NoSuchElementException.class, first::next);
    }

    @Test
    void interleavedIdsCoverAllRegionsAndStayUnique() {
        List<String> regions = List.of("110101", "320102", "410103", "440104", "510105");
        DeterministicIdGenerator generator = new DeterministicIdGenerator(regions,
                LocalDate.of(1948, 1, 1), LocalDate.of(2026, 12, 31), true);
        int prefixCount = 20_000;
        Set<String> unique = new HashSet<>();
        Set<String> seenRegions = new HashSet<>();
        for (int i = 0; i < prefixCount; i++) {
            String id = generator.next();
            assertTrue(IdCardChecksum.isValid(id));
            assertTrue(unique.add(id));
            seenRegions.add(id.substring(0, 6));
        }
        assertEquals(regions.size(), seenRegions.size());
        assertEquals(regions.size() * 28_855_000L, generator.capacity());
    }

    @Test
    void datafakerSupportsChineseIdsAndFixedSeed() {
        DatafakerIdGenerator first = new DatafakerIdGenerator(42);
        DatafakerIdGenerator replay = new DatafakerIdGenerator(42);
        for (int i = 0; i < 100; i++) {
            String id = first.next();
            assertTrue(IdCardChecksum.isValid(id));
            assertEquals(id, replay.next());
        }
    }
}
