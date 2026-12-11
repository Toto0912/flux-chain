package com.admin.service;

import java.time.LocalDate;
import java.time.YearMonth;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BillingCycle {
    @javax.annotation.Resource private com.admin.telegram.TelegramReminderPlans reminders;
    private final JdbcTemplate db;
    public BillingCycle(JdbcTemplate db) { this.db = db; }

    public static int period(LocalDate date, int day) {
        YearMonth month = YearMonth.from(date);
        if (date.getDayOfMonth() < Math.min(day, month.lengthOfMonth())) month = month.minusMonths(1);
        return month.getYear() * 100 + month.getMonthValue();
    }

    @Transactional
    public boolean settle(boolean grant, long id, LocalDate today) {
        return settle(grant, id, today, null);
    }

    @Transactional
    public boolean settle(boolean grant, long id, LocalDate today, Number nextDay) {
        Long uid = grant ? reminders.lockSubjectOwner(true, id) : Long.valueOf(id);
        return uid != null && settleLocked(uid, grant, id, today, nextDay);
    }

    // The grant's owning account must already be locked before obtaining its billing row lock.
    public boolean settleLocked(long uid, boolean grant, long id, LocalDate today, Number nextDay) {
        String table = grant ? "user_tunnel" : "user";
        var rows = db.queryForList("SELECT flow_reset_time, settled_period FROM " + table + " WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) return false;
        int day = ((Number) rows.get(0).get("flow_reset_time")).intValue();
        Number previous = (Number) rows.get(0).get("settled_period");
        boolean scheduled = day >= 1 && day <= 31;
        int target = scheduled ? period(today, day) : 0;
        boolean reset = scheduled && previous != null && previous.intValue() < target;
        Integer baseline = scheduled && (previous == null || reset) ? Integer.valueOf(target) :
                (previous == null ? null : Integer.valueOf(previous.intValue()));
        if (nextDay != null && nextDay.intValue() != day) {
            int newDay = nextDay.intValue();
            baseline = newDay >= 1 && newDay <= 31 ? period(today, newDay) : null;
        }
        var before=reset?reminders.currentBalance(uid,grant,id):null;
        if (reset || !java.util.Objects.equals(baseline, previous))
            db.update("UPDATE " + table + " SET settled_period=?" + (reset ? ",in_flow=0,out_flow=0" : "") + " WHERE id=?", baseline, id);
        if(before!=null) reminders.flow(uid,grant,id,before,reminders.currentBalance(uid,grant,id),true);
        return reset;
    }
}
