package dev.md5kv.corpus;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * ZHENGZHOU 确定性生成器：把序号 0..capacity-1 一一映射为唯一的身份证号。
 *
 * <p>号码空间 = 地区码数 × 出生日期天数 × 每天 1000 个顺序码，容量可预先算出；
 * 同参数必然重放同一批数据，且批内绝不重复——这是做精确容量/压缩对比的前提。
 *
 * <p>序号到 (地区, 日期, 顺序码) 的分解相当于一个混合进制计数器，两种顺序只改变枚举次序，
 * 不改变号码集合与容量：
 * <ul>
 *   <li>默认（地区码优先）：顺序码变化最快、地区码最慢，同一地区的号码连续聚簇。</li>
 *   <li>interleaved：地区码变化最快，任意截取前 N 条都覆盖全部地区与日期，
 *       避免"前段只有一个地区"造成的压缩率和抽样偏差。</li>
 * </ul>
 */
public final class DeterministicIdGenerator implements IdGenerator {
    private static final int SEQUENCES_PER_DAY = 1000; // 顺序码 000-999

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
            // 地区码变化最快：先轮转地区，再推进日期，最后推进顺序码
            region = regionCodes.get((int) (current % regionCodes.size()));
            long dateIndex = current / regionCodes.size();
            date = startDate.plusDays(dateIndex % days);
            sequence = (int) (dateIndex / days);
        } else {
            // 顺序码变化最快、地区码最慢：同一地区的号码连续排列
            sequence = (int) (current % SEQUENCES_PER_DAY);
            long regionDateIndex = current / SEQUENCES_PER_DAY;
            date = startDate.plusDays(regionDateIndex % days);
            region = regionCodes.get((int) (regionDateIndex / days));
        }

        // 17 位本体码 = 6 位地区码 + 8 位出生日期(yyyyMMdd) + 3 位顺序码，再追加 1 位校验码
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
