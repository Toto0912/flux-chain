package com.admin.telegram;

import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

final class ReminderRules {
    static final long DAY = 86_400_000L;
    static final BigInteger GIB = BigInteger.valueOf(1L << 30);
    static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    record Band(int stage, int gib) {
        BigInteger bytes() {
            return GIB.multiply(BigInteger.valueOf(gib));
        }
    }

    static List<Band> bands(int threshold) {
        Band first = new Band(1, threshold), zero = new Band(4, 0);
        return threshold == 1
                ? List.of(first, zero)
                : List.of(first, new Band(2, threshold / 2), zero);
    }

    static BigInteger balance(long quota, long in, long out) {
        return GIB.multiply(BigInteger.valueOf(quota))
                .subtract(BigInteger.valueOf(Math.max(in, 0)))
                .subtract(BigInteger.valueOf(Math.max(out, 0)))
                .max(BigInteger.ZERO);
    }

    static int daysLeft(long expiry, long now) {
        return expiry <= now ? 0 : (int) Math.min(Integer.MAX_VALUE, 1 + (expiry - now - 1) / DAY);
    }

    static String bytes(BigInteger value) {
        BigInteger[] parts = value.divideAndRemainder(GIB);
        return parts[1].signum() == 0 ? parts[0] + " GiB" : value + " 字节";
    }

    static String remaining(long millis) {
        if (millis <= 0) return "已到期";
        long seconds = Math.max(1, millis / 1000);
        return (seconds / 86400)
                + " 天 "
                + (seconds / 3600 % 24)
                + " 小时 "
                + (seconds / 60 % 60)
                + " 分 "
                + (seconds % 60)
                + " 秒";
    }

    static String time(long ms) {
        return TIME.format(Instant.ofEpochMilli(ms));
    }

    private ReminderRules() {}
}
