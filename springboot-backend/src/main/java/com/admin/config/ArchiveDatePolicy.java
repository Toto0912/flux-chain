package com.admin.config;

import ch.qos.logback.core.rolling.SizeAndTimeBasedFNATP;
import ch.qos.logback.core.rolling.helper.ArchiveRemover;
import ch.qos.logback.core.rolling.helper.FileNamePattern;
import ch.qos.logback.core.rolling.helper.RollingCalendar;
import ch.qos.logback.core.rolling.helper.SizeAndTimeBasedArchiveRemover;
import java.util.Date;
import java.util.Locale;

/** Logback 1.2 mutates its GregorianCalendar while resolving archive periods.
 * Keep asynchronous retention calculations independent of the active appender. */
@ch.qos.logback.core.joran.spi.NoAutoStart
public class ArchiveDatePolicy<E> extends SizeAndTimeBasedFNATP<E> {
    @Override
    protected ArchiveRemover createArchiveRemover() {
        FileNamePattern pattern = new FileNamePattern(tbrp.getFileNamePattern(), getContext());
        RollingCalendar calendar = new RollingCalendar(pattern.getPrimaryDateTokenConverter().getDatePattern(),
                rc.getTimeZone(), Locale.ROOT) {
            @Override public synchronized Date getEndOfNextNthPeriod(Date now, int periods) {
                return super.getEndOfNextNthPeriod(now, periods);
            }
            @Override public synchronized long periodBarriersCrossed(long start, long end) {
                return super.periodBarriersCrossed(start, end);
            }
        };
        return new SizeAndTimeBasedArchiveRemover(pattern, calendar);
    }
}
