package dev.md5kv.corpus;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.NoSuchElementException;

public final class DeterministicIdGenerator implements IdGenerator {
    private static final int SEQUENCES_PER_DAY = 1000;

    private final List<String> regionCodes;
    private final LocalDate startDate;
    private final long days;
    private final long capacity;
    private final boolean interleaved;
    private long emitted;

    public DeterministicIdGenerator(List<String> regionCodes, LocalDate startDate, LocalDate endDate) {
        this(regionCodes, startDate, endDate, false);
    }

    public DeterministicIdGenerator(List<String> regionCodes, LocalDate startDate, LocalDate endDate, boolean interleaved) {
        if (regionCodes.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个地区码");
        }
        regionCodes.forEach(region -> {
            if (!region.matches("[0-9]{6}")) {
                throw new IllegalArgumentException("无效地区码: " + region);
            }
        });
        if (endDate.isBefore(startDate)) {
            throw new IllegalArgumentException("结束日期不能早于开始日期");
        }
        this.regionCodes = List.copyOf(regionCodes);
        this.startDate = startDate;
        this.days = ChronoUnit.DAYS.between(startDate, endDate) + 1;
        this.capacity = Math.multiplyExact(Math.multiplyExact(regionCodes.size(), days), SEQUENCES_PER_DAY);
        this.interleaved = interleaved;
    }

    @Override
    public String next() {
        if (emitted >= capacity) {
            throw new NoSuchElementException("确定性号码空间已耗尽");
        }
        long current = emitted++;
        String region;
        LocalDate date;
        int sequence;
        if (interleaved) {
            region = regionCodes.get((int) (current % regionCodes.size()));
            long dateIndex = current / regionCodes.size();
            date = startDate.plusDays(dateIndex % days);
            sequence = (int) (dateIndex / days);
        } else {
            sequence = (int) (current % SEQUENCES_PER_DAY);
            long regionDateIndex = current / SEQUENCES_PER_DAY;
            date = startDate.plusDays(regionDateIndex % days);
            region = regionCodes.get((int) (regionDateIndex / days));
        }

        char[] body = new char[17];
        region.getChars(0, 6, body, 0);
        int ymd = date.getYear() * 10_000 + date.getMonthValue() * 100 + date.getDayOfMonth();
        for (int i = 13; i >= 6; i--) {
            body[i] = (char) ('0' + ymd % 10);
            ymd /= 10;
        }
        for (int i = 16; i >= 14; i--) {
            body[i] = (char) ('0' + sequence % 10);
            sequence /= 10;
        }
        return IdCardChecksum.append(new String(body));
    }

    @Override
    public long capacity() {
        return capacity;
    }

    @Override
    public boolean uniqueIds() {
        return true;
    }
}
