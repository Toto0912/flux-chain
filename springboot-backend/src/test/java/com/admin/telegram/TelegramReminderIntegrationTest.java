package com.admin.telegram;

import static com.admin.telegram.ReminderRules.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigInteger;
import java.net.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@EnabledIfEnvironmentVariable(named = "FLUXCHAIN_REMINDER_TEST_DB", matches = "flux_tg_accept")
class TelegramReminderIntegrationTest extends TelegramReminderFixture {
    @Test
    void t01AbsoluteTimesDespiteLateAcknowledgement() {
        long expiry = START + 3 * DAY + 1;
        account(U, 10, expiry);
        init(U);
        assertEquals(0, count(""));
        assertEquals(START + 1, next());
        for (int k = 3; k >= 0; k--) {
            now.set(expiry - k * DAY);
            due(U);
            if (k == 3) beforeResponse = () -> now.addAndGet(360000);
            assertTrue(worker.send());
            beforeResponse = () -> {};
            if (k > 0) assertEquals(expiry - (k - 1) * DAY, next());
        }
        now.addAndGet(2 * DAY);
        init(U);
        assertEquals(List.of(3, 2, 1, 0), stages("TIME"));
        assertEquals(4, requests.size());
    }

    @Test
    void t02WindowExtremesAndFractionalDays() {
        for (int n : new int[] {1, 365}) {
            long e = START + n * DAY;
            now.set(START - 1);
            account(U, 10, e);
            db.update("UPDATE user SET telegram_notify_expire_days=? WHERE id=?", n, U);
            init(U);
            assertEquals(0, count(""));
            Set<Integer> stages = new HashSet<>();
            for (int k = n; k >= 0; k--) {
                now.set(e - k * DAY);
                due(U);
                assertTrue(worker.send());
                stages.add(daysLeft(e, now.get()));
            }
            assertEquals(n + 1, count("WHERE status='SENT'"));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM telegram_reminder_state WHERE metric='TIME'",
                            Integer.class));
            clear();
            assertEquals(n + 1, stages.size());
            assertEquals(
                    n,
                    daysLeft(
                            e,
                            Instant.ofEpochMilli(START)
                                    .atZone(ZoneId.of("America/New_York"))
                                    .toInstant()
                                    .toEpochMilli()));
        }
        now.set(START);
        account(U, 10, START + 36 * 3600000L);
        init(U);
        assertEquals(List.of(2), stages("TIME"));
        assertEquals(START + 12 * 3600000L, next());
        assertTrue(
                db.queryForObject("SELECT body FROM telegram_reminder_event", String.class)
                        .contains("1 天 12 小时"));
        account(U + 1, 10, 0);
        init(U + 1);
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM telegram_reminder_state WHERE user_id=? AND"
                            + " metric='TIME'",
                        Integer.class,
                        U + 1));
    }

    @Test
    void t03ConcurrentNaturalExpiryAndManualDisable() throws Exception {
        account(U, 10, START);
        grant(G, 10, START);
        var both = CompletableFuture.runAsync(() -> expire(U));
        txn(() -> plans.reconcile(U, false, U));
        both.get(8, TimeUnit.SECONDS);
        expire(G);
        due(U);
        due(G);
        init(U);
        assertEquals(List.of(0, 0), stages("TIME"));
        assertTrue(worker.send());
        now.addAndGet(1200);
        assertTrue(worker.send());
        account(U + 1, 10, START);
        db.update("UPDATE user SET status=0 WHERE id=?", U + 1);
        init(U + 1);
        assertEquals(2, count("WHERE status='SENT'"));
        grant(G + 1, 10, START + 1);
        now.addAndGet(5);
        expire(G + 1);
        assertEquals(2, count(""));
    }

    @Test
    void t04OutageCatchesOnlyCurrentStage() {
        long e = START + 73 * 3600000L;
        account(U, 10, e);
        init(U);
        now.set(e - 20 * 3600000L);
        init(U);
        init(U);
        assertEquals(List.of(1), stages("TIME"));
        now.set(e + 5000);
        expire(U);
        init(U);
        init(U);
        assertEquals(List.of(0), stages("TIME"));
        assertTrue(worker.send());
        assertEquals(1, requests.size());
    }

    @Test
    void f01ExactBytesAndTwoDaysAtZero() {
        account(U, 6, START + 10 * DAY);
        init(U);
        use(U, GB - 1);
        assertEquals(0, count(""));
        use(U, 1);
        use(U, 3 * GB);
        use(U, 2 * GB - 1);
        assertEquals(List.of(1, 2), stages("FLOW"));
        assertEquals("1 字节", bytes(BigInteger.ONE));
        use(U, 1);
        now.addAndGet(2 * DAY);
        use(U, 0);
        init(U);
        assertEquals(List.of(1, 2, 4), stages("FLOW"));
        assertEquals(BigInteger.ZERO, balance(1, Long.MAX_VALUE, Long.MAX_VALUE));
        assertTrue(balance(Long.MAX_VALUE, 0, 0).compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
    }

    @Test
    void f02MultipleStagesOneCharge() {
        for (int threshold : new int[] {5, 5, 1, 2}) {
            long used = threshold == 5 && requests.isEmpty() ? 5 * GB : 6 * GB;
            account(U, 6, START + 10 * DAY);
            db.update("UPDATE user SET telegram_notify_remain_flow_gb=? WHERE id=?", threshold, U);
            use(U, used);
            int expected = used == 5 * GB || threshold == 1 ? 2 : 3;
            assertEquals(expected, count(""));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(DISTINCT triggered_at) FROM telegram_reminder_event",
                            Integer.class));
            for (int i = 0; i < expected; i++) {
                now.addAndGet(1000);
                assertTrue(worker.send());
            }
            assertTrue(
                    requests.get(requests.size() - 1)
                            .getString("text")
                            .contains("本次余额：" + (used == 5 * GB ? "1" : "0") + " GiB"));
            clear();
        }
    }

    @Test
    void f03BaselineEligibilityAndZeroQuota() {
        long[] balances = {6, 4, 1, 0, 0, 0, 1, 1, 1};
        for (int i = 0; i < balances.length; i++) {
            long id = U + i;
            account(id, balances[i], START + 15 * DAY);
            if (i == 5) db.update("UPDATE user SET flow=1,in_flow=? WHERE id=?", 2 * GB, id);
            if (i == 6) db.update("UPDATE user SET telegram_chat_id=NULL WHERE id=?", id);
            if (i == 7) db.update("UPDATE user SET telegram_notify_enabled=0 WHERE id=?", id);
            if (i == 8) db.update("UPDATE user SET role_id=0 WHERE id=?", id);
            init(id);
        }
        assertEquals(List.of(1, 2, 4, 4, 4), stages("FLOW"));
    }

    void resize(long quota) {
        txn(
                () -> {
                    var before = plans.beforeChange(U, false, U);
                    db.update("UPDATE user SET flow=? WHERE id=?", quota, U);
                    plans.afterLimits(U, false, U, before);
                });
    }

    @Test
    void f04CronAndFirstChargeShareOneRollover() throws Exception {
        account(U, 6, START + 20 * DAY);
        grant(G, 6, START + 20 * DAY);
        db.update(
                "UPDATE user_tunnel SET in_flow=?,flow_reset_time=1,settled_period=200001 WHERE"
                        + " id=?",
                6 * GB,
                G);
        init(U);
        var cycle = new com.admin.service.BillingCycle(db);
        org.springframework.test.util.ReflectionTestUtils.setField(cycle, "reminders", plans);
        var today = LocalDate.of(2026, 12, 11);
        var cron = CompletableFuture.runAsync(() -> txn(() -> cycle.settle(true, G, today)));
        txn(
                () -> {
                    plans.owner(U);
                    cycle.settleLocked(U, true, G, today, null);
                    use(G, 6 * GB);
                });
        cron.get(8, TimeUnit.SECONDS);
        assertEquals(2, grantCycle());
        assertEquals(3, count("WHERE cycle_no=2 AND status='PENDING'"));
        txn(() -> plans.reset(true, G));
        assertEquals(3, grantCycle());
        txn(() -> plans.reset(true, G));
        assertEquals(3, grantCycle());
        txn(() -> cycle.settle(true, G, today, 15));
        assertEquals(3, grantCycle());
    }

    long grantCycle() {
        return db.queryForObject(
                "SELECT cycle_no FROM telegram_reminder_state WHERE metric='FLOW' AND subject_id=?",
                Long.class,
                G);
    }

    @Test
    void f05ReplenishmentAndLoweringQuota() {
        account(U, 6, START + 10 * DAY);
        use(U, 5 * GB);
        for (int i = 0; i < 2; i++) {
            worker.send();
            now.addAndGet(1000);
        }
        resize(7);
        assertEquals(2, count(""));
        resize(11);
        resize(5);
        assertEquals(3, count("WHERE status='PENDING'"));
        resize(6);
        assertEquals(List.of(1, 2, 2), stages("FLOW"));
        resize(5);
        assertEquals(List.of(1, 2, 2, 4), stages("FLOW"));
    }

    @Test
    void f06RollbackRetryAndConcurrentCharges() throws Exception {
        account(U, 6, START + 10 * DAY);
        assertThrows(
                IllegalStateException.class,
                () ->
                        txn(
                                () -> {
                                    use(U, 6 * GB);
                                    throw new IllegalStateException();
                                }));
        assertEquals(0, count(""));
        var first = CompletableFuture.runAsync(() -> use(U, 3 * GB));
        use(U, 3 * GB);
        first.get(8, TimeUnit.SECONDS);
        use(U, 0);
        assertEquals(List.of(1, 2, 4), stages("FLOW"));
    }

    @Test
    void s01IndependentObjectsAndMetrics() {
        account(U, 6, START + DAY);
        grant(G, 6, START + DAY);
        init(U);
        use(U, GB);
        use(G, GB);
        assertEquals(4, count(""));
        replies.add(403);
        for (int i = 0; i < 4; i++) {
            worker.send();
            now.addAndGet(1000);
        }
        assertEquals(3, count("WHERE status='SENT'"));
        assertEquals(1, count("WHERE status='FAILED'"));
        now.set(START + DAY);
        use(U, 5 * GB);
        expire(U);
        assertEquals(1, count("WHERE body LIKE '%账号流量提醒%' AND stage=4"));
        assertEquals(1, count("WHERE body LIKE '%账号到期提醒%' AND stage=0"));
    }

    @Test
    void s02SettingsRenewalAndNewGrant() {
        account(U, 4, START + DAY);
        grant(G, 4, START + DAY);
        init(U);
        for (int i = 0; i < 4; i++) {
            worker.send();
            now.addAndGet(1000);
        }
        for (int threshold : new int[] {5, 6, 2, 5}) {
            db.update("UPDATE user SET telegram_notify_remain_flow_gb=? WHERE id=?", threshold, U);
            init(U);
        }
        assertEquals(4, count(""));
        db.update("UPDATE user SET exp_time=? WHERE id=?", START + 20 * DAY, U);
        init(U);
        due(U);
        assertEquals(START + 17 * DAY, nextAccount());
        txn(
                () -> {
                    plans.suspend(U, G, true);
                    db.update("DELETE FROM user_tunnel WHERE id=?", G);
                });
        grant(G + 1, 4, START + DAY);
        init(U);
        assertEquals(2, count("WHERE status='PENDING'"));
    }

    long nextAccount() {
        return db.queryForObject(
                "SELECT next_due_at FROM telegram_reminder_state WHERE subject_type='ACCOUNT' AND"
                        + " metric='TIME'",
                Long.class);
    }

    @Test
    void s03ChangeBindingDisableAndGlobalEpoch() {
        account(U, 4, START + DAY);
        init(U);
        db.update("UPDATE telegram_config SET enabled=0,notify_epoch=1");
        assertFalse(worker.send());
        db.update("UPDATE telegram_config SET enabled=1,notify_epoch=2");
        worker.plan();
        assertEquals(2, count("WHERE epoch=2 AND status='PENDING'"));
        txn(() -> plans.bind(U, Long.toString(U + 9), now.get()));
        assertEquals(0, count(""));
        assertFalse(worker.send());
        init(U);
        assertEquals(0, count(""));
        db.update("UPDATE user SET telegram_notify_enabled=1 WHERE id=?", U);
        init(U);
        assertTrue(worker.send());
        assertEquals(Long.toString(U + 9), requests.get(0).getString("chat_id"));
        txn(() -> plans.bind(U, null, now.get()));
        assertEquals(0, count(""));
    }

    @Test
    void s03SuspendResumeAndDeleteInvalidateLeases() {
        account(U, 4, START + DAY);
        grant(G, 4, START + DAY);
        init(U);
        assertTrue(worker.send());
        now.addAndGet(1100);
        long id =
                db.queryForObject(
                        "SELECT MIN(id) FROM telegram_reminder_event WHERE status='PENDING'",
                        Long.class);
        var sending = tx.execute(status -> worker.claim(id));
        assertNotNull(sending);
        txn(
                () -> {
                    db.update("UPDATE user SET telegram_notify_enabled=0 WHERE id=?", U);
                    plans.suspend(U, null, false);
                });
        assertFalse(worker.stillOwned(sending));
        assertFalse(worker.send());
        db.update("UPDATE user SET telegram_notify_enabled=1 WHERE id=?", U);
        init(U);
        assertEquals(1, count("WHERE status='SENT'"));
        assertEquals(3, count("WHERE status='PENDING'"));
        txn(
                () -> {
                    var before = plans.beforeChange(U, false, U);
                    db.update("UPDATE user SET status=0 WHERE id=?", U);
                    plans.afterLimits(U, false, U, before);
                });
        assertEquals(0, count("WHERE status='PENDING'"));
        assertFalse(worker.send());
        txn(
                () -> {
                    plans.suspend(U, null, true);
                    db.update("DELETE FROM user WHERE id=?", U);
                });
        assertEquals(0, count(""));
        assertEquals(1, requests.size());
    }

    @Test
    void s04IndexRecoversWithoutCommitSignal() throws Exception {
        account(U, 4, START + 10 * DAY);
        init(U);
        db.update(
                "UPDATE telegram_reminder_event SET next_attempt_at=? WHERE user_id=?",
                START + 10000,
                U);
        worker.start();
        Thread.sleep(700);
        assertEquals(0, requests.size());
        // Direct database update models a commit from a different process with no local wakeup.
        db.update("UPDATE telegram_reminder_event SET next_attempt_at=? WHERE user_id=?", START, U);
        awaitRequests(1);
        assertTrue(requests.get(0).getString("text").contains("账号流量提醒"));
    }

    @Test
    void s04ConcurrentClaimLeaseTakeoverAndFencedReceipt() throws Exception {
        account(U, 4, START + 10 * DAY);
        init(U);
        long id = db.queryForObject("SELECT id FROM telegram_reminder_event", Long.class);
        var first = CompletableFuture.supplyAsync(() -> tx.execute(s -> worker.claim(id)));
        var second = tx.execute(s -> worker.claim(id));
        var other = first.get(8, TimeUnit.SECONDS);
        assertNotEquals(second == null, other == null);
        var stale = second != null ? second : other;
        now.addAndGet(61000);
        assertTrue(worker.send());
        txn(
                () ->
                        worker.finish(
                                stale,
                                TelegramApiClient.TelegramApiResult.failure(
                                        503, 503, "late", null)));
        txn(
                () ->
                        worker.finish(
                                stale,
                                TelegramApiClient.TelegramApiResult.failure(
                                        401, 401, "late", null)));
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT notify_auth_failed FROM telegram_config WHERE id=1",
                        Integer.class));
        assertEquals(1, count("WHERE status='SENT' AND attempts=2 AND message_id=7"));
        assertEquals(1, requests.size());
    }

    @Test
    void s05HttpErrorsAndAccountingDuringBlockedHttp() throws Exception {
        account(U, 6, START + 20 * DAY);
        use(U, GB);
        replies.addAll(List.of(429, 503, 0, 200));
        assertTrue(worker.send());
        now.addAndGet(4999);
        assertFalse(worker.send());
        now.incrementAndGet();
        assertTrue(worker.send());
        assertFalse(worker.send());
        now.addAndGet(4000);
        assertTrue(worker.send());
        now.addAndGet(8000);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        beforeResponse =
                () -> {
                    entered.countDown();
                    try {
                        resume.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                };
        var sending = CompletableFuture.supplyAsync(worker::send);
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        try {
            CompletableFuture.runAsync(() -> use(U, 3 * GB)).get(2, TimeUnit.SECONDS);
        } finally {
            resume.countDown();
        }
        assertTrue(sending.get(3, TimeUnit.SECONDS));
        assertEquals(1, count("WHERE status='SENT' AND attempts=4"));
        now.addAndGet(1000);
        replies.add(401);
        worker.send();
        now.addAndGet(10000);
        assertFalse(worker.send());
        db.update(
                "UPDATE telegram_config SET bot_token_enc='rotated',notify_auth_failed=0 WHERE"
                        + " id=1");
        assertTrue(worker.send());
        assertEquals(2, count("WHERE status='SENT'"));
    }

    @Test
    void s06LargeGrantFanoutAndFairness() {
        account(U, 20, START + 20 * DAY);
        for (int n = 0; n < 75; n++) grant(G + n, 4, START + DAY);
        init(U);
        assertEquals(150, count(""));
        init(U);
        assertEquals(150, count(""));
        account(U + 1, 4, START + 20 * DAY);
        init(U + 1);
        replies.add(429);
        assertTrue(worker.send());
        assertTrue(worker.send());
        assertEquals(Long.toString(U + 1), requests.get(1).getString("chat_id"));
        now.addAndGet(5000);
        for (int i = 0; i < 150; i++) {
            assertTrue(worker.send());
            now.addAndGet(1000);
        }
        assertEquals(151, count("WHERE status='SENT'"));
        assertEquals(152, requests.size());
    }

    @Test
    void s06InitializationRaceAndFutureIndex() throws Exception {
        account(U, 6, START + 30 * DAY);
        var initialize = CompletableFuture.runAsync(() -> init(U));
        use(U, 6 * GB);
        initialize.get(8, TimeUnit.SECONDS);
        assertEquals(List.of(1, 2, 4), stages("FLOW"));
        txn(
                () -> {
                    for (int k = 0; k < 20; k++) {
                        var rows = new ArrayList<Object[]>();
                        for (int n = 0; n < 100; n++)
                            rows.add(new Object[] {U, 100000 + k * 100 + n, START + 30 * DAY});
                        db.batchUpdate(
                                "INSERT INTO"
                                    + " telegram_reminder_state(user_id,subject_id,subject_type,metric,threshold_value,chat_id,epoch,next_due_at)"
                                    + " VALUES(?,?,'GRANT','TIME',3,'fixture',0,?)",
                                rows);
                    }
                });
        var explain =
                db.queryForMap(
                        "EXPLAIN SELECT user_id,subject_type,subject_id FROM"
                                + " telegram_reminder_state WHERE metric='TIME' AND next_due_at<=?"
                                + " ORDER BY next_due_at,id LIMIT 32",
                        START);
        assertEquals("idx_reminder_due", explain.get("key"));
        assertEquals("range", explain.get("type"));
        System.out.println(
                "TG_EXPLAIN future_rows=2000 key="
                        + explain.get("key")
                        + " access="
                        + explain.get("type"));
    }

    @Test
    void s06ReturnFromRc1StartsAtCurrentBalance() {
        account(U, 6, START + 20 * DAY);
        use(U, 6 * GB);
        for (int i = 0; i < 3; i++) {
            worker.send();
            now.addAndGet(1000);
        }
        db.update("UPDATE user SET in_flow=? WHERE id=?", 5 * GB, U);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource(
                                "db/rebaseline_after_rc1.sql"))
                .execute(db.getDataSource());
        init(U);
        init(U);
        assertEquals(3, count("WHERE status='SENT' AND cycle_no=1"));
        assertEquals(1, count("WHERE status='PENDING' AND cycle_no=2 AND stage=2"));
        assertTrue(worker.send());
        assertFalse(worker.send());
    }

    @Test
    void s07RealWorkerCommitAndExpiryLatency() throws Exception {
        realtime = true;
        long expiry = System.currentTimeMillis() + 5500;
        account(U, 6, expiry);
        init(U);
        worker.start();
        awaitRequests(1);
        Thread.sleep(1100);
        use(U, GB);
        long commit = System.currentTimeMillis();
        awaitRequests(2);
        long flowLag = arrivals.get(1) - commit;
        awaitRequests(3);
        long expiryLag = arrivals.get(2) - expiry;
        System.out.printf(
                "TG_ACCEPT flow_commit_to_http_ms=%d expiry_to_http_ms=%d%n", flowLag, expiryLag);
        assertTrue(flowLag < 2000 && flowLag >= -50);
        assertTrue(expiryLag >= 0 && expiryLag < 2000);
        int initial = count("");
        var users = mock(com.admin.mapper.UserMapper.class);
        var user = new com.admin.entity.User();
        user.setId(U);
        user.setStatus(1);
        user.setUser("fixture");
        user.setTelegramNotifyEnabled(true);
        user.setTelegramChatId(Long.toString(U));
        when(users.selectById(U)).thenReturn(user);
        var manual = new TelegramUserNotifyService(config, users, plans, null, api, clock);
        assertEquals(0, manual.sendTestNotification(U, 1).getCode());
        assertEquals(initial, count(""));
        assertEquals(4, requests.size());
    }

    void awaitRequests(int size) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
        while (requests.size() < size && System.nanoTime() < until) Thread.sleep(10);
        assertEquals(size, requests.size());
    }
}
