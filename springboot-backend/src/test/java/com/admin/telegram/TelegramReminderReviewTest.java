package com.admin.telegram;

import static com.admin.telegram.ReminderRules.DAY;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.admin.entity.User;
import com.admin.mapper.UserMapper;

import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;

import java.util.List;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
        named = "FLUXCHAIN_REMINDER_TEST_DB",
        matches = "flux_tg_accept")
class TelegramReminderReviewTest extends TelegramReminderFixture {
    private TelegramReminderWorker fresh(TelegramReminderPlans coordinator) {
        var cfg = config.getConfigEntity();
        var mapper = mock(com.admin.mapper.TelegramConfigMapper.class);
        when(mapper.selectOne(any())).thenReturn(cfg);
        return new TelegramReminderWorker(
                coordinator, tx, mapper, config, api, new ReminderSignal(), db, clock);
    }

    private List<String> requestedBands() {
        return requests.stream()
                .map(
                        x ->
                                x.getString("text")
                                        .lines()
                                        .filter(line -> line.startsWith("触发档位："))
                                        .findFirst()
                                        .orElse("其他消息"))
                .toList();
    }

    private void toggle(boolean on) {
        db.update(
                "UPDATE telegram_config SET enabled=?, notify_epoch=notify_epoch+1 WHERE id=1", on);
    }

    @Test
    void auditOrderedTerminalAfterRateLimit() {
        account(U, 6, START + 20 * DAY);
        init(U);
        use(U, 6 * GB);
        replies.add(429);
        assertTrue(worker.send());
        now.addAndGet(5000);
        for (int i = 0; i < 3; i++) {
            assertTrue(worker.send());
            now.addAndGet(1000);
        }
        var seen = requestedBands();
        System.out.println("AUDIT retry successful order = " + seen.subList(1, 4));
        assertEquals(3, count("WHERE status='SENT'"));
        assertEquals(List.of("触发档位：5 GiB", "触发档位：2 GiB", "触发档位：已耗尽"), seen.subList(1, 4));
    }

    @Test
    void auditKnownNaturalTerminalAcrossBotToggle() {
        account(U, 10, START);
        expire(U);
        assertEquals(1, count("WHERE status='PENDING' AND stage=0"));
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM telegram_reminder_state WHERE natural_expiry=?",
                        Integer.class,
                        START));
        toggle(false);
        worker.plan();
        assertFalse(worker.send());
        toggle(true);
        for (int n = 0; n < 4; n++) {
            worker.plan();
            worker.send();
            now.addAndGet(1000);
        }
        System.out.printf(
                "AUDIT natural before switch: sent=%d cancelled=%d requests=%d%n",
                count("WHERE status='SENT'"), count("WHERE status='CANCELLED'"), requests.size());
        assertEquals(1, requests.size(), "subscribed account's already established terminal event");
    }

    @Test
    void auditExpiryWhileBotDisabled() {
        account(U, 10, START + DAY);
        init(U);
        toggle(false);
        now.set(START + DAY);
        expire(U);
        toggle(true);
        for (int n = 0; n < 4; n++) {
            worker.plan();
            worker.send();
            now.addAndGet(1000);
        }
        System.out.printf(
                "AUDIT natural during switch: proof=%d terminal_sent=%d%n",
                db.queryForObject(
                        "SELECT COUNT(*) FROM telegram_reminder_state WHERE natural_expiry IS NOT"
                                + " NULL",
                        Integer.class),
                count("WHERE status='SENT' AND stage=0"));
        assertEquals(1, count("WHERE status='SENT' AND stage=0"));
    }

    @Test
    void auditRetryBootstrapAfterDbFailure() {
        account(U, 10, START + 5 * DAY);
        var firstAttempt = spy(plans);
        doThrow(new TransientDataAccessResourceException("isolated one-time database failure"))
                .doCallRealMethod()
                .when(firstAttempt)
                .reconcile(U, false, U);
        var boot = fresh(firstAttempt);
        try {
            assertThrows(TransientDataAccessResourceException.class, boot::plan);
            for (int i = 0; i < 6; i++) boot.plan();
            now.set(START + 2 * DAY);
            boot.plan();
            boot.send();
            int states =
                    db.queryForObject(
                            "SELECT COUNT(*) FROM telegram_reminder_state WHERE user_id=? AND"
                                    + " metric='TIME'",
                            Integer.class,
                            U);
            System.out.printf(
                    "AUDIT boot after temporary error: time_plans=%d requests=%d%n",
                    states, requests.size());
            assertEquals(1, requests.size());
        } finally {
            boot.stop();
        }
    }

    @Test
    void auditNewQuotaDuringExpiryThenRenewal() {
        account(U, 2, START + DAY);
        init(U);
        use(U, 2 * GB);
        for (int i = 0; i < 4; i++) {
            worker.send();
            now.addAndGet(1000);
        }
        now.set(START + DAY);
        expire(U);
        now.addAndGet(1000);
        txn(() -> assertTrue(plans.reset(false, U)));
        txn(
                () -> {
                    var before = plans.beforeChange(U, false, U);
                    db.update(
                            "UPDATE user SET exp_time=?,status=1 WHERE id=?", START + 20 * DAY, U);
                    plans.afterLimits(U, false, U, before);
                });
        int current =
                db.queryForObject(
                        "SELECT COUNT(*) FROM telegram_reminder_event e JOIN"
                                + " telegram_reminder_state s ON s.id=e.state_id AND"
                                + " s.cycle_no=e.cycle_no WHERE s.user_id=? AND s.metric='FLOW' AND"
                                + " e.status='PENDING'",
                        Integer.class,
                        U);
        long cycle =
                db.queryForObject(
                        "SELECT cycle_no FROM telegram_reminder_state WHERE user_id=? AND"
                                + " metric='FLOW'",
                        Long.class,
                        U);
        System.out.printf(
                "AUDIT renewed with replenished quota: flow_cycle=%d initial_events=%d%n",
                cycle, current);
        assertEquals(2, cycle);
        assertEquals(1, current, "newly available 2 GiB in the new cycle");
    }

    @Test
    void auditRecoveredCredentialUnblocksAutomation() {
        account(U, 6, START + 20 * DAY);
        init(U);
        use(U, GB);
        var cfg = config.getConfigEntity();
        var mapper = mock(com.admin.mapper.TelegramConfigMapper.class);
        var right = new TelegramConfigService(mapper, null, null, api, "correct-local-fixture-key");
        var wrong =
                new TelegramConfigService(mapper, null, null, api, "temporary-local-fixture-key");
        com.admin.common.utils.AESCrypto crypto =
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(right, "getCrypto");
        String saved = crypto.encrypt("123:test");
        cfg.setId(1);
        cfg.setBotTokenEnc(saved);
        when(mapper.selectOne(any())).thenReturn(cfg);
        when(mapper.selectById(1)).thenReturn(cfg);
        db.update("UPDATE telegram_config SET bot_token_enc=? WHERE id=1", saved);
        var broken =
                new TelegramReminderWorker(
                        plans, tx, mapper, wrong, api, new ReminderSignal(), db, clock);
        try {
            broken.send();
        } finally {
            broken.stop();
        }
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT notify_auth_failed FROM telegram_config WHERE id=1", Integer.class),
                "local key failure must not disable the bot globally");
        assertEquals("123:test", right.decryptBotToken(cfg));
        var recovered =
                new TelegramReminderWorker(
                        plans, tx, mapper, right, api, new ReminderSignal(), db, clock);
        try {
            var users = mock(UserMapper.class);
            var user = new User();
            user.setId(U);
            user.setUser("review");
            user.setStatus(1);
            user.setTelegramNotifyEnabled(true);
            user.setTelegramChatId(Long.toString(U));
            when(users.selectById(U)).thenReturn(user);
            var test = new TelegramUserNotifyService(right, users, plans, null, api, clock);
            assertTrue(recovered.send(), "restoring the key is sufficient without a manual test");
            db.update("UPDATE telegram_config SET notify_auth_failed=1 WHERE id=1");
            assertEquals(0, test.sendTestNotification(U, 1).getCode());
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT notify_auth_failed FROM telegram_config WHERE id=1",
                            Integer.class));
            for (int i = 0; i < 4; i++) {
                now.addAndGet(DAY);
                recovered.plan();
                recovered.send();
            }
            System.out.printf(
                    "AUDIT recovered key: total_http=%d formal_sent=%d pending=%d flag=%d%n",
                    requests.size(),
                    count("WHERE status='SENT'"),
                    count("WHERE status='PENDING'"),
                    db.queryForObject(
                            "SELECT notify_auth_failed FROM telegram_config WHERE id=1",
                            Integer.class));
            assertEquals(1, count("WHERE status='SENT'"));
        } finally {
            recovered.stop();
        }
    }

    @Test
    void auditIndependentSubscribersCanInitializeConcurrently() throws Exception {
        int successes = 0;
        int deadlocks = 0;
        var workers = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < 3; round++) {
                long first = U + round * 3;
                for (int i = 0; i < 3; i++) account(first + i, 10, START + 10 * DAY);
                var go = new java.util.concurrent.CyclicBarrier(3);
                var outcomes = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < 3; i++) {
                    long uid = first + i;
                    outcomes.add(
                            workers.submit(
                                    () -> {
                                        go.await(5, java.util.concurrent.TimeUnit.SECONDS);
                                        try {
                                            init(uid);
                                            return true;
                                        } catch (org.springframework.dao.DataAccessException err) {
                                            for (Throwable cause = err;
                                                    cause != null;
                                                    cause = cause.getCause())
                                                if (cause instanceof java.sql.SQLException sql
                                                        && sql.getErrorCode() == 1213) return false;
                                            throw err;
                                        }
                                    }));
                }
                for (var attempt : outcomes) {
                    if (attempt.get(15, java.util.concurrent.TimeUnit.SECONDS)) successes++;
                    else deadlocks++;
                }
            }
        } finally {
            workers.shutdownNow();
        }
        System.out.printf(
                "AUDIT new-subscriber initialization: succeeded=%d database_deadlocks=%d"
                        + " isolation=%s%n",
                successes, deadlocks, db.queryForObject("SELECT @@tx_isolation", String.class));
        assertEquals(0, deadlocks);
    }

    @Test
    void auditRenameQueryCost() {
        account(U, 10, START + 15 * DAY);
        for (int i = 0; i < 75; i++) grant(G + i, 10, START + 15 * DAY);
        init(U);
        txn(
                () -> {
                    long start =
                            Long.parseLong(
                                    db.queryForMap("SHOW SESSION STATUS LIKE 'Com_select'")
                                            .get("Value")
                                            .toString());
                    var before = plans.beforeChange(U, false, U);
                    db.update("UPDATE user SET user=? WHERE id=?", "review_renamed", U);
                    plans.afterLimits(U, false, U, before);
                    long end =
                            Long.parseLong(
                                    db.queryForMap("SHOW SESSION STATUS LIKE 'Com_select'")
                                            .get("Value")
                                            .toString());
                    System.out.printf(
                            "AUDIT rename: grants=75 notify_selects_in_transaction=%d"
                                    + " new_events=%d%n",
                            end - start, count(""));
                    assertEquals(0, count(""));
                });
    }

    @Test
    void auditHappyPathControl() {
        account(U, 6, START + DAY);
        init(U);
        use(U, 6 * GB);
        for (int i = 0; i < 4; i++) {
            assertTrue(worker.send());
            now.addAndGet(1000);
        }
        now.set(START + DAY);
        expire(U);
        assertTrue(worker.send());
        System.out.printf(
                "AUDIT control: normal_successes=%d distinct_flow_steps=%s%n",
                requests.size(), stages("FLOW"));
        assertEquals(5, count("WHERE status='SENT'"));
        assertEquals(List.of(1, 2, 4), stages("FLOW"));
    }

    @Test
    void bootstrapRetriesMiddleAccountBeforeAdvancing() {
        for (long id = U; id < U + 3; id++) account(id, 10, START + 5 * DAY);
        var flaky = spy(plans);
        doAnswer(
                        call -> {
                            call.callRealMethod();
                            throw new TransientDataAccessResourceException("before commit");
                        })
                .doCallRealMethod()
                .when(flaky)
                .reconcile(U + 1, false, U + 1);
        var boot = fresh(flaky);
        try {
            boot.plan();
            assertThrows(TransientDataAccessResourceException.class, boot::plan);
            for (int i = 0; i < 6; i++) boot.plan();
            now.set(START + 2 * DAY);
            boot.plan();
            while (boot.send()) {}
            assertEquals(3, requests.size());
            assertEquals(3, count("WHERE stage=3 AND status='SENT'"));
        } finally {
            boot.stop();
        }
    }

    @Test
    void serviceUnavailableKeepsOrderAndAllowsAnotherUser() {
        account(U, 6, START + 20 * DAY);
        use(U, 6 * GB);
        account(U + 1, 4, START + 20 * DAY);
        init(U + 1);
        replies.add(503);
        assertTrue(worker.send());
        assertTrue(worker.send());
        assertEquals(Long.toString(U + 1), requests.get(1).getString("chat_id"));
        for (int n = 0; n < 3; n++) {
            now.addAndGet(1000);
            assertTrue(worker.send());
        }
        assertEquals(
                List.of("触发档位：5 GiB", "触发档位：2 GiB", "触发档位：已耗尽"), requestedBands().subList(2, 5));
        assertFalse(worker.send());
    }

    @Test
    void switchedOffParentAndGrantRecoverOnceAndRespectRevocation() {
        account(U, 10, START + DAY);
        grant(G, 10, START + DAY);
        init(U);
        toggle(false);
        now.addAndGet(DAY);
        expire(U);
        expire(G);
        toggle(true);
        for (int n = 0; n < 7; n++) {
            worker.plan();
            worker.send();
            now.addAndGet(1000);
        }
        assertEquals(2, count("WHERE stage=0 AND status='SENT'"));
        toggle(false);
        toggle(true);
        for (int n = 0; n < 6; n++) {
            worker.plan();
            worker.send();
            now.addAndGet(1000);
        }
        assertEquals(2, requests.size());
        for (long id = U + 1; id <= U + 3; id++) account(id, 10, now.get());
        toggle(false);
        db.update("UPDATE user SET status=0 WHERE id=?", U + 1);
        for (long id : List.of(U + 2, U + 3)) {
            txn(
                    () -> {
                        plans.naturalExpiry(id, false, id, now.get());
                        db.update("UPDATE user SET status=0 WHERE id=?", id);
                    });
        }
        txn(() -> plans.bind(U + 2, null, now.get()));
        db.update("UPDATE user SET exp_time=?,status=1 WHERE id=?", now.get() + 10 * DAY, U + 3);
        toggle(true);
        for (int n = 0; n < 8; n++) {
            worker.plan();
            worker.send();
            now.addAndGet(1000);
        }
        assertEquals(2, requests.size());
    }

    @Test
    void credentialProofFromPreviousGenerationCannotClearNewFailure() {
        account(U, 4, START + 20 * DAY);
        init(U);
        db.update("UPDATE telegram_config SET notify_auth_failed=1 WHERE id=1");
        assertEquals(0L, plans.blockedCredentialEpoch("test"));
        db.update("UPDATE telegram_config SET notify_auth_failed=0 WHERE id=1");
        long eventId = db.queryForObject("SELECT id FROM telegram_reminder_event", Long.class);
        var old = tx.execute(s -> worker.claim(eventId));
        assertNotNull(old);
        db.update("UPDATE telegram_config SET bot_token_enc='other' WHERE id=1");
        txn(
                () ->
                        worker.finish(
                                old,
                                TelegramApiClient.TelegramApiResult.failure(
                                        401, 401, "old credential", null)));
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT notify_auth_failed FROM telegram_config WHERE id=1",
                        Integer.class));
        db.update("UPDATE telegram_config SET notify_auth_failed=1 WHERE id=1");
        db.update("UPDATE telegram_config SET notify_epoch=1,bot_token_enc='other' WHERE id=1");
        assertFalse(plans.restoreCredential(0L, "test"));
        assertFalse(plans.restoreCredential(1L, "OTHER"));
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT notify_auth_failed FROM telegram_config WHERE id=1",
                        Integer.class));
    }

    @Test
    void legacyBlockedCredentialRechecksWithGetMeAndBacksOffOn401() {
        account(U, 4, START + 20 * DAY);
        init(U);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext(
                "/bot123:test/getMe",
                exchange -> {
                    int attempt = calls.incrementAndGet();
                    byte[] response =
                            (attempt == 1
                                            ? "{\"ok\":false,\"error_code\":401}"
                                            : "{\"ok\":true,\"result\":{\"id\":42}}")
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(attempt == 1 ? 401 : 200, response.length);
                    exchange.getResponseBody().write(response);
                    exchange.close();
                });
        when(config.decryptBotToken(any())).thenReturn("123:test");
        db.update("UPDATE telegram_config SET notify_auth_failed=1 WHERE id=1");
        assertFalse(worker.send());
        now.addAndGet(59_999);
        assertFalse(worker.send());
        assertEquals(1, calls.get());
        now.incrementAndGet();
        assertTrue(worker.send());
        assertEquals(2, calls.get());
        assertEquals(1, count("WHERE status='SENT'"));
        assertFalse(worker.send());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void dormantRolloverInitializesOnceOnRenewal(boolean automatic) {
        account(U, 2, START + DAY);
        init(U);
        use(U, 2 * GB);
        now.set(START + DAY);
        expire(U);
        now.incrementAndGet();
        txn(
                () -> {
                    if (automatic) {
                        db.update(
                                "UPDATE user SET flow_reset_time=1,settled_period=200001 WHERE"
                                        + " id=?",
                                U);
                        var cycle = new com.admin.service.BillingCycle(db);
                        org.springframework.test.util.ReflectionTestUtils.setField(
                                cycle, "reminders", plans);
                        assertTrue(cycle.settle(false, U, java.time.LocalDate.of(2026, 12, 11)));
                    } else assertTrue(plans.reset(false, U));
                    var before = plans.beforeChange(U, false, U);
                    db.update(
                            "UPDATE user SET exp_time=?,status=1 WHERE id=?",
                            now.get() + 10 * DAY,
                            U);
                    plans.afterLimits(U, false, U, before);
                });
        assertTrue(worker.send());
        assertEquals("触发档位：2 GiB", requestedBands().get(0));
        init(U);
        init(U);
        now.addAndGet(1000);
        assertFalse(worker.send());
        use(U, 2 * GB);
        assertTrue(worker.send());
        assertEquals("触发档位：已耗尽", requestedBands().get(1));
        txn(
                () -> {
                    var before = plans.beforeChange(U, false, U);
                    db.update("UPDATE user SET exp_time=exp_time+? WHERE id=?", DAY, U);
                    plans.afterLimits(U, false, U, before);
                });
        init(U);
        assertEquals(2, count("WHERE cycle_no=2 AND status='SENT'"));
    }

    @Test
    void renameQueriesStayConstantButRenewalReplansGrants() {
        account(U, 10, START - DAY);
        grant(G, 10, START + 2 * DAY);
        init(U);
        txn(
                () -> {
                    var previous = plans.beforeChange(U, false, U);
                    db.update("UPDATE user SET exp_time=? WHERE id=?", START + 20 * DAY, U);
                    plans.afterLimits(U, false, U, previous);
                });
        assertEquals(List.of(2), stages("TIME").stream().filter(n -> n == 2).toList());
        clear();
        account(U, 10, START + 20 * DAY);
        init(U);
        long empty = renameCost();
        for (int n = 0; n < 75; n++) grant(G + n, 10, START + 20 * DAY);
        init(U);
        long loaded = renameCost();
        System.out.printf("REVIEW rename SELECTs 0 grants=%d 75 grants=%d%n", empty, loaded);
        assertEquals(empty, loaded);
        assertEquals(0, count(""));
    }

    private long renameCost() {
        return tx.execute(
                status -> {
                    long before = selectCount();
                    var previous = plans.beforeChange(U, false, U);
                    db.update("UPDATE user SET user=CONCAT(user,'x') WHERE id=?", U);
                    plans.afterLimits(U, false, U, previous);
                    return selectCount() - before;
                });
    }

    private long selectCount() {
        return Long.parseLong(
                db.queryForMap("SHOW SESSION STATUS LIKE 'Com_select'").get("Value").toString());
    }
}
