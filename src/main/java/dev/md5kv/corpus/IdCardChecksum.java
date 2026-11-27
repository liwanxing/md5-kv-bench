package dev.md5kv.corpus;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

public final class IdCardChecksum {
    private static final int[] WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final char[] CHECK_CODES = "10X98765432".toCharArray();

    private IdCardChecksum() {
    }

    public static String append(String body) {
        if (body == null || body.length() != 17 || !body.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("身份证本体码必须是 17 位数字");
        }
        return body + checksum(body);
    }

    public static char checksum(String body) {
        int sum = 0;
        for (int i = 0; i < WEIGHTS.length; i++) {
            sum += (body.charAt(i) - '0') * WEIGHTS[i];
        }
        return CHECK_CODES[sum % 11];
    }

    public static boolean isValid(String id) {
        if (id == null || id.length() != 18) {
            return false;
        }
        for (int i = 0; i < 17; i++) {
            char current = id.charAt(i);
            if (current < '0' || current > '9') {
                return false;
            }
        }
        char last = id.charAt(17);
        if ((last < '0' || last > '9') && last != 'X') {
            return false;
        }
        try {
            LocalDate.parse(id.substring(6, 14), java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException e) {
            return false;
        }
        return checksum(id.substring(0, 17)) == last;
    }
}
