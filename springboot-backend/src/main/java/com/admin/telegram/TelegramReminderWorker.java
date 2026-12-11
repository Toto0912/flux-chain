package com.admin.telegram;

import static com.admin.telegram.TelegramReminderPlans.*;

import com.admin.entity.TelegramConfig;
import com.admin.mapper.TelegramConfigMapper;
import com.alibaba.fastjson2.JSONObject;

import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import javax.annotation.PreDestroy;

@Service
@Slf4j
public class TelegramReminderWorker {
    record Event(
            long id,
            long stateId,
            long userId,
            long cycleNo,
            int stage,
            long epoch,
            String chatId,
            String body,
            long triggeredAt,
            int attempts) {}

    record Delivery(Event event, String token, String credential, String lease) {}

    private final TelegramReminderPlans plans;
    private final TransactionTemplate tx;
    private final TelegramConfigMapper configs;
    private final TelegramConfigService config;
    private final TelegramApiClient api;
    private final ReminderSignal signal;
    private final org.springframework.jdbc.core.JdbcTemplate db;
    private final java.time.Clock clock;
    private final ExecutorService threads =
            Executors.newFixedThreadPool(
                    2,
                    r -> {
                        var thread = new Thread(r, "telegram-personal-reminders");
                        thread.setDaemon(true);
                        return thread;
                    });
    private long epochSeen = -1, cursor;
    private boolean initialized;
    private long localKeyRetryAt, authProbeAt;
    private final java.util.Deque<Long> bootstrapUsers = new java.util.ArrayDeque<>();
    private long currentUser, grantCursor;

    public TelegramReminderWorker(
            TelegramReminderPlans plans,
            TransactionTemplate tx,
            TelegramConfigMapper configs,
            TelegramConfigService config,
            TelegramApiClient api,
            ReminderSignal signal,
            org.springframework.jdbc.core.JdbcTemplate db,
            java.time.Clock clock) {
        this.db = db;
        this.clock = clock;
        this.plans = plans;
        this.tx = tx;
        this.configs = configs;
        this.config = config;
        this.api = api;
        this.signal = signal;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        threads.execute(() -> loop(this::plan, signal.plans));
        threads.execute(() -> loop(this::send, signal.events));
    }

    @PreDestroy
    public void stop() {
        threads.shutdownNow();
    }

    private void loop(BooleanSupplier work, Semaphore wake) {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (work.getAsBoolean()) continue;
            } catch (RuntimeException e) {
                log.warn("个人提醒任务异常：{}", e.getClass().getSimpleName());
            }
            try {
                wake.tryAcquire(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    boolean plan() {
        Long epoch = plans.enabledEpoch();
        if (epoch == null) {
            initialized = false;
            return false;
        }
        if (epochSeen != epoch) {
            initialized = false;
            cursor = currentUser = grantCursor = 0;
            bootstrapUsers.clear();
            epochSeen = epoch;
        }
        long now = clock.millis();
        var due =
                db.query(
                        "SELECT user_id,subject_type,subject_id FROM telegram_reminder_state WHERE"
                            + " metric='TIME' AND next_due_at<=? ORDER BY next_due_at,id LIMIT 32",
                        (rs, i) -> new Ref(rs.getLong(1), rs.getString(2), rs.getLong(3)),
                        now);
        for (Ref ref : due) tx.executeWithoutResult(s -> plans.due(ref));
        if (!initialized) initializePage();
        return !initialized || due.size() == 32;
    }

    private void initializePage() {
        if (currentUser == 0) {
            if (bootstrapUsers.isEmpty()) {
                bootstrapUsers.addAll(
                        db.queryForList(
                                """
SELECT u.id FROM user u WHERE u.id>? AND u.role_id<>0 AND u.telegram_notify_enabled=1
AND u.telegram_chat_id IS NOT NULL AND (u.status=1 OR EXISTS (
    SELECT 1 FROM telegram_reminder_state s WHERE s.user_id=u.id AND s.subject_type='ACCOUNT'
    AND s.subject_id=u.id AND s.metric='TIME' AND s.natural_expiry=u.exp_time AND s.chat_id=u.telegram_chat_id))
ORDER BY u.id LIMIT 32
""",
                                Long.class,
                                cursor));
                if (bootstrapUsers.isEmpty()) {
                    initialized = true;
                    return;
                }
            }
            long uid = bootstrapUsers.getFirst();
            tx.executeWithoutResult(s -> plans.reconcile(uid, false, uid));
            currentUser = bootstrapUsers.removeFirst();
            grantCursor = 0;
        }
        var grants =
                db.queryForList(
                        "SELECT id FROM user_tunnel WHERE user_id=? AND id>? ORDER BY id LIMIT 32",
                        Long.class,
                        currentUser,
                        grantCursor);
        for (long grant : grants) {
            tx.executeWithoutResult(s -> plans.reconcile(currentUser, true, grant));
            grantCursor = grant;
        }
        if (grants.size() < 32) {
            cursor = currentUser;
            currentUser = 0;
        }
    }

    boolean send() {
        long now = clock.millis();
        db.update(
                "UPDATE telegram_reminder_event SET"
                    + " status='PENDING',lease_token=NULL,lease_until=NULL WHERE status='SENDING'"
                    + " AND lease_until<=? LIMIT 64",
                now);
        if (now < localKeyRetryAt || !credentialReady(now)) return false;
        var ids =
                db.queryForList(
                        """
SELECT e.id FROM telegram_reminder_event e JOIN user u ON u.id=e.user_id
JOIN telegram_reminder_state s ON s.id=e.state_id
WHERE e.status='PENDING' AND e.next_attempt_at<=? AND u.telegram_next_send_at<=?
AND (s.metric<>'FLOW' OR NOT EXISTS (
    SELECT 1 FROM telegram_reminder_event prior WHERE prior.state_id=e.state_id AND prior.cycle_no=e.cycle_no
    AND prior.stage<e.stage AND prior.status IN ('PENDING','SENDING')))
ORDER BY e.next_attempt_at,e.id LIMIT 16
""",
                        Long.class,
                        now,
                        now);
        for (long id : ids) {
            Delivery d = tx.execute(s -> claim(id));
            if (clock.millis() < localKeyRetryAt) return false;
            if (d == null || !stillOwned(d)) continue;
            TelegramApiClient.TelegramApiResult<JSONObject> result;
            try {
                result = api.sendMessage(d.token, d.event.chatId, d.event.body, null);
            } catch (RuntimeException ex) {
                result = TelegramApiClient.TelegramApiResult.failure(0, 0, "网络异常", null);
            }
            var ack = result;
            tx.executeWithoutResult(s -> finish(d, ack));
            return true;
        }
        return !ids.isEmpty();
    }

    private boolean credentialReady(long now) {
        var rows =
                db.queryForList(
                        "SELECT notify_epoch,notify_auth_failed,bot_token_enc FROM telegram_config"
                            + " WHERE id=1 AND enabled=1");
        if (rows.isEmpty()) return false;
        var row = rows.get(0);
        if (((Number) row.get("notify_auth_failed")).intValue() == 0) return true;
        if (now < authProbeAt) return false;
        authProbeAt = now + 60_000;
        var snapshot = new TelegramConfig();
        snapshot.setBotTokenEnc((String) row.get("bot_token_enc"));
        String token = config.decryptBotToken(snapshot);
        if (token == null || token.isBlank()) return false;
        var proof = api.getMe(token);
        if (!proof.isOk()) {
            if (proof.getRetryAfterSeconds() != null)
                authProbeAt = Math.max(authProbeAt, now + 1000L * proof.getRetryAfterSeconds());
            return false;
        }
        return plans.restoreCredential(
                ((Number) row.get("notify_epoch")).longValue(), snapshot.getBotTokenEnc());
    }

    // A committed unbind, pause or configuration change may have intervened since claim().
    boolean stillOwned(Delivery delivery) {
        return !db.queryForList(
                        """
SELECT e.id FROM telegram_reminder_event e JOIN user u ON u.id=e.user_id
JOIN telegram_config c ON c.id=1 AND c.enabled=1 AND c.notify_auth_failed=0
WHERE e.id=? AND e.status='SENDING' AND e.lease_token=? AND e.lease_until>?
AND c.notify_epoch=e.epoch AND u.telegram_chat_id=e.chat_id AND u.telegram_notify_enabled=1
""",
                        Long.class,
                        delivery.event.id,
                        delivery.lease,
                        clock.millis())
                .isEmpty();
    }

    Delivery claim(long id) {
        Event e =
                plans.one(
                        Event.class,
                        "SELECT * FROM telegram_reminder_event WHERE id=? AND status='PENDING'",
                        id);
        if (e == null) return null;
        var o = plans.owner(e.userId);
        Long epoch = plans.enabledEpoch();
        if (epoch == null
                || o == null
                || db.queryForObject(
                                "SELECT notify_auth_failed FROM telegram_config WHERE id=1 LOCK IN"
                                        + " SHARE MODE",
                                Integer.class)
                        != 0) return null;
        Ref r =
                plans.one(
                        Ref.class,
                        "SELECT user_id,subject_type,subject_id FROM telegram_reminder_state WHERE"
                                + " id=?",
                        e.stateId);
        if (r == null) return null;
        var sub = plans.subject(o, r.subjectType(), r.subjectId());
        long now = clock.millis();
        String metric =
                db.queryForObject(
                        "SELECT metric FROM telegram_reminder_state WHERE id=?",
                        String.class,
                        e.stateId);
        State state = plans.state(r, metric);
        e =
                plans.one(
                        Event.class,
                        "SELECT * FROM telegram_reminder_event WHERE id=? AND status='PENDING' AND"
                                + " next_attempt_at<=? FOR UPDATE",
                        id,
                        now);
        if (e == null) return null;
        boolean time = TIME.equals(metric);
        if (state == null
                || sub == null
                || state.cycleNo() != e.cycleNo
                || epoch != e.epoch
                || !e.chatId.equals(o.chat())
                || !plans.validAt(o, sub, r, time && e.stage == 0 ? sub.expiry() : e.triggeredAt)
                || (time
                        && (state.expiry() != sub.expiry()
                                || e.stage != ReminderRules.daysLeft(sub.expiry(), now)))) {
            db.update(
                    "UPDATE telegram_reminder_event SET status='CANCELLED' WHERE id=? AND"
                            + " status='PENDING'",
                    id);
            return null;
        }
        if (!time
                && !db.queryForList(
                                """
SELECT id FROM telegram_reminder_event WHERE state_id=? AND cycle_no=? AND stage<?
AND status IN ('PENDING','SENDING') LIMIT 1 FOR UPDATE
""",
                                Long.class,
                                e.stateId,
                                e.cycleNo,
                                e.stage)
                        .isEmpty()) return null;
        TelegramConfig current =
                configs.selectOne(
                        new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<
                                        TelegramConfig>()
                                .eq("id", 1)
                                .last("LOCK IN SHARE MODE"));
        String token = current == null ? null : config.decryptBotToken(current);
        if (token == null || token.isBlank()) {
            localKeyRetryAt = now + 30_000;
            return null;
        }
        if (db.update(
                        "UPDATE user SET telegram_next_send_at=? WHERE id=? AND"
                                + " telegram_next_send_at<=?",
                        now + 1000,
                        e.userId,
                        now)
                != 1) return null;
        String lease = UUID.randomUUID().toString();
        int claimed =
                db.update(
                        """
UPDATE telegram_reminder_event SET status='SENDING',attempts=attempts+1,lease_token=?,lease_until=?
WHERE id=? AND epoch=? AND cycle_no=? AND status='PENDING' AND next_attempt_at<=?
""",
                        lease,
                        now + 60000,
                        id,
                        e.epoch,
                        e.cycleNo,
                        now);
        return claimed == 1 ? new Delivery(e, token, current.getBotTokenEnc(), lease) : null;
    }

    void finish(Delivery d, TelegramApiClient.TelegramApiResult<JSONObject> ack) {
        Event e = d.event;
        int code = ack.getErrorCode() == null ? ack.getHttpStatus() : ack.getErrorCode();
        long now = clock.millis();
        long delay =
                code == 429
                        ? Math.max(
                                        1L,
                                        ack.getRetryAfterSeconds() == null
                                                ? 5
                                                : ack.getRetryAfterSeconds())
                                * 1000L
                        : Math.min(300, 1L << Math.min(9, e.attempts)) * 1000L;
        String status = ack.isOk() ? "SENT" : code == 400 || code == 403 ? "FAILED" : "PENDING";
        Long msg = ack.getData() == null ? null : ack.getData().getLong("message_id");
        // Lock config before the event, as in claim(), and only act on a live lease.
        if (code == 401)
            db.queryForList("SELECT id FROM telegram_config WHERE id=1 FOR UPDATE", Integer.class);
        if (code == 429) plans.owner(e.userId);
        int affected =
                db.update(
                        """
UPDATE telegram_reminder_event SET status=?,message_id=?,error_code=?,next_attempt_at=?,lease_token=NULL,lease_until=NULL
WHERE id=? AND status='SENDING' AND lease_token=?
""",
                        status,
                        msg,
                        ack.isOk() ? null : code,
                        now + delay,
                        e.id,
                        d.lease);
        if (affected == 1 && code == 401) {
            authProbeAt = now + 60_000;
            db.update(
                    "UPDATE telegram_config SET notify_auth_failed=1 WHERE id=1 AND notify_epoch=?"
                            + " AND BINARY bot_token_enc <=> ?",
                    e.epoch,
                    d.credential);
        }
        if (affected == 1 && code == 429)
            db.update(
                    "UPDATE user SET telegram_next_send_at=GREATEST(telegram_next_send_at,?) WHERE"
                            + " id=?",
                    now + delay,
                    e.userId);
        if (affected == 1 && !ack.isOk())
            log.warn("个人提醒 event={} code={} status={} delay_ms={}", e.id, code, status, delay);
    }
}
