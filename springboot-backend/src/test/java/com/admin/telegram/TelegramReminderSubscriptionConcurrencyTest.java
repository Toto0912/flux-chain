package com.admin.telegram;

import static org.junit.jupiter.api.Assertions.*;

import com.admin.telegram.dto.TelegramUserNotifyUpdateRequest;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.concurrent.*;

@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:mysql://${DB_HOST}:3306/flux_tg_accept?useSSL=false&serverTimezone=UTC")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
        named = "FLUXCHAIN_REMINDER_TEST_DB",
        matches = "flux_tg_accept")
class TelegramReminderSubscriptionConcurrencyTest {
    @Autowired TelegramUserNotifyService subscriptions;
    @Autowired TelegramConfigService config;
    @Autowired JdbcTemplate db;
    @Autowired TelegramReminderPlans plans;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @MockBean TelegramReminderWorker background;
    @MockBean TelegramBotRunner bot;
    @MockBean TelegramNodeMonitorService nodes;

    @Test
    void distinctUsersSaveTheirSettingsAtTheSameTime() throws Exception {
        var pool = Executors.newFixedThreadPool(3);
        int successes = 0, deadlocks = 0;
        int low = 96001, high = 96009;
        try {
            db.update(
                    "INSERT INTO telegram_config(id,enabled,bot_token_enc) VALUES(1,1,'fixture') ON"
                        + " DUPLICATE KEY UPDATE enabled=1");
            ReflectionTestUtils.setField(config, "cachedConfig", null);
            for (int uid = low; uid <= high; uid++)
                db.update(
                        "INSERT INTO"
                            + " user(id,user,pwd,role_id,exp_time,flow,flow_reset_time,num,created_time,status,telegram_chat_id,telegram_notify_enabled)"
                            + " VALUES(?,?, 'fixture',1,?,10,0,100,1,1,?,0)",
                        uid,
                        "settings_" + uid,
                        System.currentTimeMillis() + 20 * 86400000L,
                        Integer.toString(uid));
            for (int i = 0; i < 3; i++) {
                var go = new CyclicBarrier(3);
                var futures = new ArrayList<Future<Boolean>>();
                for (int j = 0; j < 3; j++) {
                    int user = low + 3 * i + j;
                    futures.add(
                            pool.submit(
                                    () -> {
                                        var request = new TelegramUserNotifyUpdateRequest();
                                        request.setNotifyEnabled(true);
                                        request.setNotifyExpireDays(3);
                                        request.setNotifyRemainFlowGb(5);
                                        go.await(8, TimeUnit.SECONDS);
                                        try {
                                            assertEquals(
                                                    0,
                                                    subscriptions
                                                            .updateNotifySettings(user, 1, request)
                                                            .getCode());
                                            return true;
                                        } catch (RuntimeException failure) {
                                            for (Throwable t = failure; t != null; t = t.getCause())
                                                if (t instanceof java.sql.SQLException sql
                                                        && sql.getErrorCode() == 1213) return false;
                                            throw failure;
                                        }
                                    }));
                }
                for (var response : futures) {
                    if (response.get(20, TimeUnit.SECONDS)) successes++;
                    else deadlocks++;
                }
            }
            // Force saved settings and startup planning to compete for the same user.
            var req = new TelegramUserNotifyUpdateRequest();
            req.setNotifyEnabled(false);
            assertEquals(0, subscriptions.updateNotifySettings(low, 1, req).getCode());
            req.setNotifyEnabled(true);
            var start = new CyclicBarrier(3);
            var a =
                    pool.submit(
                            () -> {
                                start.await();
                                return subscriptions.updateNotifySettings(low, 1, req).getCode();
                            });
            var b =
                    pool.submit(
                            () -> {
                                start.await();
                                return subscriptions.updateNotifySettings(low, 1, req).getCode();
                            });
            var c =
                    pool.submit(
                            () -> {
                                start.await();
                                tx.executeWithoutResult(s -> plans.reconcile(low, false, low));
                                return 0;
                            });
            assertEquals(0, a.get(15, TimeUnit.SECONDS));
            assertEquals(0, b.get(15, TimeUnit.SECONDS));
            assertEquals(0, c.get(15, TimeUnit.SECONDS));
            int subscribed =
                    db.queryForObject(
                            "SELECT COUNT(*) FROM user WHERE id BETWEEN ? AND ? AND"
                                + " telegram_notify_enabled=1",
                            Integer.class,
                            low,
                            high);
            System.out.printf(
                    "AUDIT real Spring updateNotifySettings: successes=%d sql_1213=%d"
                        + " subscribed_in_db=%d total=9%n",
                    successes, deadlocks, subscribed);
            assertEquals(9, subscribed);
            assertEquals(9, successes);
            assertEquals(
                    18,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM telegram_reminder_state WHERE user_id BETWEEN ?"
                                + " AND ?",
                            Integer.class,
                            low,
                            high));
        } finally {
            pool.shutdownNow();
            db.update(
                    "DELETE FROM telegram_reminder_state WHERE user_id BETWEEN ? AND ?", low, high);
            db.update("DELETE FROM user WHERE id BETWEEN ? AND ?", low, high);
            db.update("UPDATE telegram_config SET enabled=0 WHERE id=1");
        }
    }
}
