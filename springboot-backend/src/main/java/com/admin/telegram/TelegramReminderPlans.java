package com.admin.telegram;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigInteger;
import java.time.Clock;
import java.util.Objects;

@Configuration
class ReminderClockConfig {
    @Bean
    Clock reminderClock() {
        return Clock.systemUTC();
    }
}

@Service
public class TelegramReminderPlans {
    record Owner(
            long id,
            String name,
            int role,
            int status,
            String chat,
            boolean subscribed,
            int days,
            int threshold,
            long expiry,
            long quota,
            long incoming,
            long outgoing) {
        boolean subscribedAccount() {
            return role != 0 && subscribed && chat != null && !chat.isBlank();
        }
    }

    record Subject(
            long id,
            String name,
            long expiry,
            int status,
            long quota,
            long incoming,
            long outgoing) {
        BigInteger balance() {
            return ReminderRules.balance(quota, incoming, outgoing);
        }
    }

    record State(
            long id,
            long cycleNo,
            int thresholdValue,
            String chatId,
            long epoch,
            long expiry,
            Long naturalExpiry,
            Long nextDueAt,
            int skipped) {}

    record Ref(long userId, String subjectType, long subjectId) {}

    final JdbcTemplate db;
    final Clock clock;
    static final String ACCOUNT = "ACCOUNT", GRANT = "GRANT", FLOW = "FLOW", TIME = "TIME";

    private final ReminderSignal signal;

    public TelegramReminderPlans(JdbcTemplate db, Clock clock, ReminderSignal signal) {
        this.db = db;
        this.clock = clock;
        this.signal = signal;
    }

    <T> T one(Class<T> type, String sql, Object... args) {
        return db.query(sql, DataClassRowMapper.newInstance(type), args).stream()
                .findFirst()
                .orElse(null);
    }

    Owner owner(long uid) {
        return one(
                Owner.class,
                """
SELECT id,user AS name,role_id AS role,status,telegram_chat_id AS chat,
telegram_notify_enabled AS subscribed,telegram_notify_expire_days AS days,
telegram_notify_remain_flow_gb AS threshold,COALESCE(exp_time,0) AS expiry,
flow AS quota,in_flow AS incoming,out_flow AS outgoing FROM user WHERE id=? FOR UPDATE
""",
                uid);
    }

    Subject subject(Owner o, String type, long id) {
        if (ACCOUNT.equals(type))
            return new Subject(o.id, o.name, o.expiry, o.status, o.quota, o.incoming, o.outgoing);
        return one(
                Subject.class,
                """
SELECT g.id,COALESCE((SELECT t.name FROM tunnel t WHERE t.id=g.tunnel_id),'未命名隧道') AS name,COALESCE(g.exp_time,0) AS expiry,
g.status,g.flow AS quota,g.in_flow AS incoming,g.out_flow AS outgoing
FROM user_tunnel g
WHERE g.id=? AND g.user_id=? FOR UPDATE
""",
                id,
                o.id);
    }

    Long enabledEpoch() {
        var rows =
                db.queryForList(
                        "SELECT notify_epoch FROM telegram_config WHERE id=1 AND enabled=1 LOCK IN"
                                + " SHARE MODE",
                        Long.class);
        return rows.isEmpty() ? null : rows.get(0);
    }

    Long blockedCredentialEpoch(String encrypted) {
        var epochs =
                db.queryForList(
                        "SELECT notify_epoch FROM telegram_config WHERE id=1 AND enabled=1 AND"
                            + " notify_auth_failed=1 AND BINARY bot_token_enc=?",
                        Long.class,
                        encrypted);
        return epochs.isEmpty() ? null : epochs.get(0);
    }

    boolean restoreCredential(long epoch, String encrypted) {
        int changed =
                db.update(
                        "UPDATE telegram_config SET notify_auth_failed=0 WHERE id=1 AND enabled=1"
                            + " AND notify_auth_failed=1 AND notify_epoch=? AND BINARY"
                            + " bot_token_enc=?",
                        epoch,
                        encrypted);
        if (changed == 1) signal.afterCommit();
        return changed == 1;
    }

    State state(Ref r, String metric) {
        // The account lock serializes changes for this subject. Never take a gap lock on a missing
        // key.
        var ids =
                db.queryForList(
                        """
                        SELECT id FROM telegram_reminder_state
                        WHERE user_id=? AND subject_type=? AND subject_id=? AND metric=?
                        """,
                        Long.class,
                        r.userId,
                        r.subjectType,
                        r.subjectId,
                        metric);
        return ids.isEmpty()
                ? null
                : one(
                        State.class,
                        "SELECT * FROM telegram_reminder_state WHERE id=? FOR UPDATE",
                        ids.get(0));
    }

    private State ensureState(Ref r, String metric, long expiry, String chat) {
        State existing = state(r, metric);
        if (existing != null) return existing;
        // A repeatable-read snapshot can predate acquisition of the account lock.
        // Upsert first, then read the latest committed row under its unique key.
        db.update(
                """
INSERT INTO telegram_reminder_state(user_id,subject_type,subject_id,metric,threshold_value,expiry,chat_id,epoch)
VALUES(?,?,?,?,0,?,?,-1) ON DUPLICATE KEY UPDATE id=id
""",
                r.userId,
                r.subjectType,
                r.subjectId,
                metric,
                expiry,
                chat);
        return one(
                State.class,
                "SELECT * FROM telegram_reminder_state WHERE user_id=? AND subject_type=? AND"
                    + " subject_id=? AND metric=? FOR UPDATE",
                r.userId,
                r.subjectType,
                r.subjectId,
                metric);
    }

    boolean natural(Ref ref, long expiry) {
        if (expiry <= 0) return false;
        State time = ensureState(ref, TIME, expiry, "");
        return Objects.equals(time.naturalExpiry, expiry);
    }

    private boolean parentAllows(Owner o, Subject sub, String type, long at) {
        if (ACCOUNT.equals(type)) return true;
        if (o.expiry > 0 && o.expiry < at) return false;
        return o.status == 1 || natural(new Ref(o.id, ACCOUNT, o.id), o.expiry);
    }

    boolean validAt(Owner o, Subject sub, Ref ref, long at) {
        return o.subscribedAccount()
                && parentAllows(o, sub, ref.subjectType, at)
                && (sub.expiry <= 0 || at <= sub.expiry)
                && (sub.status == 1 || natural(ref, sub.expiry));
    }

    private State prepare(
            Ref r,
            String metric,
            int threshold,
            long expiry,
            Owner owner,
            long epoch,
            boolean reset,
            State s) {
        boolean newCycle =
                reset
                        || (TIME.equals(metric) && s.expiry != expiry)
                        || (s.thresholdValue != 0 && !s.chatId.equals(owner.chat));
        if (!newCycle && s.thresholdValue == threshold && s.epoch == epoch) return s;
        if (s.thresholdValue != 0) cancelEvents(s.id);
        if (newCycle)
            db.update(
                    "DELETE FROM telegram_reminder_event WHERE state_id=? AND cycle_no<? AND"
                            + " status IN ('SENT','CANCELLED','FAILED') AND triggered_at<? LIMIT"
                            + " 512",
                    s.id,
                    s.cycleNo,
                    clock.millis() - 30L * ReminderRules.DAY);
        db.update(
                """
UPDATE telegram_reminder_state SET threshold_value=?,expiry=?,chat_id=?,epoch=?,
cycle_no=cycle_no+?,skipped=IF(?,0,skipped),natural_expiry=IF(?,NULL,natural_expiry),next_due_at=NULL WHERE id=?
""",
                threshold,
                expiry,
                owner.chat,
                epoch,
                newCycle ? 1 : 0,
                newCycle,
                newCycle,
                s.id);
        return one(
                State.class, "SELECT * FROM telegram_reminder_state WHERE id=? FOR UPDATE", s.id);
    }

    private void cancelEvents(long state) {
        db.update(
                "UPDATE telegram_reminder_event SET"
                    + " status='CANCELLED',lease_token=NULL,lease_until=NULL WHERE state_id=? AND"
                    + " status IN ('PENDING','SENDING','FAILED')",
                state);
    }

    private void event(Ref ref, State s, int stage, String body, long at) {
        db.update(
                """
INSERT INTO telegram_reminder_event(state_id,user_id,cycle_no,stage,epoch,chat_id,body,triggered_at,next_attempt_at)
VALUES(?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE
body=IF(status='CANCELLED',VALUES(body),body),epoch=IF(status='CANCELLED',VALUES(epoch),epoch),
chat_id=IF(status='CANCELLED',VALUES(chat_id),chat_id),triggered_at=IF(status='CANCELLED',VALUES(triggered_at),triggered_at),
next_attempt_at=IF(status='CANCELLED',VALUES(next_attempt_at),next_attempt_at),
attempts=IF(status='CANCELLED',0,attempts),error_code=IF(status='CANCELLED',NULL,error_code),
status=IF(status='CANCELLED','PENDING',status)
""",
                s.id,
                ref.userId,
                s.cycleNo,
                stage,
                s.epoch,
                s.chatId,
                body,
                at,
                at);
        signal.afterCommit();
    }

    private String heading(Ref r, Subject sub, String metric) {
        return "<b>"
                + (ACCOUNT.equals(r.subjectType) ? "账号" : "隧道授权")
                + metric
                + "提醒</b>\n"
                + TelegramConfigService.escapeHtml(sub.name)
                + "\n";
    }

    private void flowEvent(
            Ref r, State s, Subject sub, ReminderRules.Band band, BigInteger balance, long at) {
        if ((s.skipped & band.stage()) != 0) return;
        event(
                r,
                s,
                band.stage(),
                heading(r, sub, "流量")
                        + "触发档位："
                        + (band.gib() == 0 ? "已耗尽" : band.gib() + " GiB")
                        + "\n本次余额："
                        + ReminderRules.bytes(balance)
                        + "\n"
                        + ReminderRules.time(at),
                at);
    }

    private void initial(Ref r, State s, Subject sub, BigInteger balance, long at) {
        var bands = ReminderRules.bands(s.thresholdValue);
        var reached = bands.stream().filter(b -> balance.compareTo(b.bytes()) <= 0).toList();
        if (reached.isEmpty()) return;
        var current = reached.get(reached.size() - 1);
        int mask = 0;
        for (var band : reached) if (band != current) mask |= band.stage();
        if ((s.skipped & mask) != mask)
            db.update(
                    "UPDATE telegram_reminder_state SET skipped=skipped | ? WHERE id=?",
                    mask,
                    s.id);
        flowEvent(r, s, sub, current, balance, at);
    }

    // Caller owns the account and subject row locks. Before and after are the actual billed
    // balances.
    public void flow(
            long uid, boolean grant, long id, BigInteger before, BigInteger after, boolean reset) {
        Owner o = owner(uid);
        if (o == null || o.role == 0) return;
        Ref r = new Ref(uid, grant ? GRANT : ACCOUNT, id);
        boolean restored = after.compareTo(before) > 0;
        if (!o.subscribedAccount() && !restored) return;
        BigInteger threshold = ReminderRules.GIB.multiply(BigInteger.valueOf(o.threshold));
        boolean aboveWindow = before.compareTo(threshold) <= 0 && after.compareTo(threshold) > 0;
        boolean newRound = restored && (reset || before.signum() == 0 || aboveWindow);
        Long epoch = o.subscribedAccount() ? enabledEpoch() : null;
        Subject sub = subject(o, r.subjectType, id);
        State old = o.subscribedAccount() ? ensureState(r, FLOW, 0, o.chat) : state(r, FLOW);
        long at = clock.millis();
        if (epoch == null || sub == null || !validAt(o, sub, r, at)) {
            if (old != null && newRound) {
                cancelEvents(old.id);
                db.update(
                        "UPDATE telegram_reminder_state SET cycle_no=cycle_no+1,skipped=0,epoch=-1"
                            + " WHERE id=?",
                        old.id);
            }
            return;
        }
        State s = prepare(r, FLOW, o.threshold, 0, o, epoch, newRound, old);
        if (newRound || old == null || old.epoch != epoch || old.thresholdValue != o.threshold)
            initial(r, s, sub, newRound ? after : before, at);
        for (var band : ReminderRules.bands(o.threshold)) {
            if (before.compareTo(band.bytes()) > 0 && after.compareTo(band.bytes()) <= 0)
                flowEvent(r, s, sub, band, after, at);
        }
    }

    void time(Owner o, Subject sub, Ref r, long epoch, long now) {
        State previous = sub.expiry > 0 ? ensureState(r, TIME, sub.expiry, o.chat) : state(r, TIME);
        if (sub.expiry <= 0 && previous == null) return;
        State s = prepare(r, TIME, o.days, sub.expiry, o, epoch, false, previous);
        Long next = null;
        if (sub.expiry > 0 && validAt(o, sub, r, Math.min(now, sub.expiry))) {
            int days = ReminderRules.daysLeft(sub.expiry, now);
            if (days <= o.days) {
                if (previous.thresholdValue != 0)
                    db.update(
                            "UPDATE telegram_reminder_event SET status='CANCELLED',lease_token=NULL"
                                    + " WHERE state_id=? AND cycle_no=? AND stage>? AND status IN"
                                    + " ('PENDING','SENDING')",
                            s.id,
                            s.cycleNo,
                            days);
                event(
                        r,
                        s,
                        days,
                        heading(r, sub, "到期")
                                + (days == 0 ? "已到期" : "已进入到期前 " + days + " 天提醒区间")
                                + "\n剩余："
                                + ReminderRules.remaining(sub.expiry - now)
                                + "\n到期："
                                + ReminderRules.time(sub.expiry)
                                + "\n触发："
                                + ReminderRules.time(now),
                        now);
            }
            if (days > 0) next = sub.expiry - (long) Math.min(o.days, days - 1) * ReminderRules.DAY;
        }
        if (!Objects.equals(s.nextDueAt, next)) {
            db.update("UPDATE telegram_reminder_state SET next_due_at=? WHERE id=?", next, s.id);
            signal.afterCommit();
        }
    }

    public void reconcile(long uid, boolean grant, long id) {
        Owner o = owner(uid);
        if (o == null || !o.subscribedAccount()) return;
        Long epoch = enabledEpoch();
        if (epoch == null) return;
        reconcile(o, grant, id, epoch, true, true);
    }

    private void reconcile(
            Owner o, boolean grant, long id, long epoch, boolean checkFlow, boolean checkTime) {
        long uid = o.id;
        Ref r = new Ref(uid, grant ? GRANT : ACCOUNT, id);
        Subject sub = subject(o, r.subjectType, id);
        if (sub == null) return;
        long now = clock.millis();
        if (sub.status != 1 && !natural(r, sub.expiry)) return;
        if (checkFlow && validAt(o, sub, r, now)) {
            State previous = ensureState(r, FLOW, 0, o.chat);
            if (previous.thresholdValue != o.threshold
                    || previous.epoch != epoch
                    || !Objects.equals(previous.chatId, o.chat)) {
                State s = prepare(r, FLOW, o.threshold, 0, o, epoch, false, previous);
                initial(r, s, sub, sub.balance(), now);
            }
        }
        if (checkTime) time(o, sub, r, epoch, now);
    }

    public void reconcileOwner(long uid) {
        reconcileOwner(uid, true, true);
    }

    public void reconcileOwner(long uid, boolean checkFlow, boolean checkTime) {
        Owner o = owner(uid);
        if (o == null || !o.subscribedAccount()) return;
        Long epoch = enabledEpoch();
        if (epoch == null) return;
        reconcile(o, false, uid, epoch, checkFlow, checkTime);
        long cursor = 0;
        do {
            var ids =
                    db.queryForList(
                            "SELECT id FROM user_tunnel WHERE user_id=? AND id>? ORDER BY id LIMIT"
                                    + " 64",
                            Long.class,
                            uid,
                            cursor);
            for (long id : ids) reconcile(o, true, id, epoch, checkFlow, checkTime);
            if (ids.size() < 64) return;
            cursor = ids.get(ids.size() - 1);
        } while (true);
    }

    public static BigInteger balance(long quota, long in, long out) {
        return ReminderRules.balance(quota, in, out);
    }

    public record Limits(BigInteger balance, long expiry, int status) {}

    public Limits beforeChange(long uid, boolean grant, long id) {
        Owner owner = owner(uid);
        Subject sub = owner == null ? null : subject(owner, grant ? GRANT : ACCOUNT, id);
        return sub == null ? null : new Limits(sub.balance(), sub.expiry, sub.status);
    }

    public BigInteger currentBalance(long uid, boolean grant, long id) {
        Limits limits = beforeChange(uid, grant, id);
        return limits == null ? null : limits.balance;
    }

    public void afterLimits(long uid, boolean grant, long id, Limits before) {
        Owner o = owner(uid);
        if (o == null || before == null) return;
        Subject sub = subject(o, grant ? GRANT : ACCOUNT, id);
        if (sub == null) return;
        if (!before.balance.equals(sub.balance()))
            flow(uid, grant, id, before.balance, sub.balance(), false);
        if (before.status == sub.status && before.expiry == sub.expiry) return;
        if (sub.status != 1) {
            // Only administrative edits enter afterLimits; natural expiry has its own transaction.
            suspend(uid, grant ? id : null, false);
        } else if (grant) reconcile(uid, true, id);
        else reconcileOwner(uid);
    }

    public Long lockSubjectOwner(boolean grant, long id) {
        Long uid = id;
        if (grant) {
            var ids = db.queryForList("SELECT user_id FROM user_tunnel WHERE id=?", Long.class, id);
            if (ids.isEmpty()) return null;
            uid = ids.get(0);
        }
        return owner(uid) == null ? null : uid;
    }

    @Transactional
    public boolean reset(boolean grant, long id) {
        Long uid = lockSubjectOwner(grant, id);
        if (uid == null) return false;
        BigInteger before = currentBalance(uid, grant, id);
        if (before == null) return false;
        String table = grant ? "user_tunnel" : "user";
        db.update("UPDATE " + table + " SET in_flow=0,out_flow=0 WHERE id=?", id);
        flow(uid, grant, id, before, currentBalance(uid, grant, id), true);
        return true;
    }

    public void naturalExpiry(long uid, boolean grant, long id, long now) {
        Owner o = owner(uid);
        if (o == null || !o.subscribedAccount()) return;
        Long epoch = enabledEpoch();
        Ref r = new Ref(uid, grant ? GRANT : ACCOUNT, id);
        Subject sub = subject(o, r.subjectType, id);
        if (sub == null
                || sub.status != 1
                || sub.expiry <= 0
                || sub.expiry > now
                || !validAt(o, sub, r, sub.expiry)) return;
        if (epoch != null) time(o, sub, r, epoch, now);
        else
            prepare(
                    r,
                    TIME,
                    o.days,
                    sub.expiry,
                    o,
                    -1,
                    false,
                    ensureState(r, TIME, sub.expiry, o.chat));
        db.update(
                "UPDATE telegram_reminder_state SET natural_expiry=? WHERE user_id=? AND"
                        + " subject_type=? AND subject_id=? AND metric='TIME'",
                sub.expiry,
                uid,
                r.subjectType,
                id);
    }

    @Transactional
    public boolean bind(long uid, String chat, long now) {
        Owner owner = owner(uid);
        if (owner == null || owner.role == 0 || (chat != null && owner.status != 1)) return false;
        if (chat != null && Objects.equals(chat, owner.chat)) return true;
        db.update(
                "UPDATE user SET telegram_chat_id=?, telegram_bound_time=?,"
                        + " telegram_notify_enabled=0, telegram_next_send_at=0 WHERE id=?",
                chat,
                chat == null ? null : now,
                uid);
        suspend(uid, null, true);
        return true;
    }

    public void suspend(long uid, Long grant, boolean forget) {
        String where =
                "user_id=?" + (grant == null ? "" : " AND subject_type='GRANT' AND subject_id=?");
        Object[] args = grant == null ? new Object[] {uid} : new Object[] {uid, grant};
        if (forget) {
            db.update("DELETE FROM telegram_reminder_state WHERE " + where, args);
            return;
        }
        for (long id :
                db.queryForList(
                        "SELECT id FROM telegram_reminder_state WHERE "
                                + where
                                + " ORDER BY id FOR UPDATE",
                        Long.class,
                        args)) {
            cancelEvents(id);
            db.update(
                    "UPDATE telegram_reminder_state SET"
                            + " next_due_at=NULL,natural_expiry=NULL,epoch=-1 WHERE id=?",
                    id);
        }
    }

    @Transactional
    public void due(Ref r) {
        Owner o = owner(r.userId);
        if (o == null || !o.subscribedAccount()) {
            suspend(r.userId, null, false);
            return;
        }
        Long epoch = enabledEpoch();
        if (epoch == null) return;
        Subject sub = subject(o, r.subjectType, r.subjectId);
        State s = state(r, TIME);
        if (s == null || s.nextDueAt == null || s.nextDueAt > clock.millis()) return;
        if (sub == null) {
            suspend(r.userId, r.subjectId, true);
            return;
        }
        time(o, sub, r, epoch, clock.millis());
    }
}
