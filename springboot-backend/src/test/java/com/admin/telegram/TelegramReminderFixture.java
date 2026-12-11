package com.admin.telegram;

import static com.admin.telegram.ReminderRules.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.admin.entity.TelegramConfig;
import com.admin.mapper.TelegramConfigMapper;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigInteger;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

abstract class TelegramReminderFixture {
    static final long U = 95001, G = 95101, GB = 1L << 30, START = 1_800_000_000_000L;
    JdbcTemplate db;
    TransactionTemplate tx;
    TelegramReminderPlans plans;
    TelegramReminderWorker worker;
    TelegramApiClient api;
    TelegramConfigService config;
    HttpServer server;
    final List<JSONObject> requests = new CopyOnWriteArrayList<>();
    final List<Long> arrivals = new CopyOnWriteArrayList<>();
    final Queue<Integer> replies = new ConcurrentLinkedQueue<>();
    final AtomicLong now = new AtomicLong(START);
    volatile boolean realtime;
    volatile Runnable beforeResponse = () -> {};
    final Clock clock =
            new Clock() {
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                public Clock withZone(ZoneId zone) {
                    return Clock.fixed(instant(), zone);
                }

                public Instant instant() {
                    return Instant.ofEpochMilli(realtime ? System.currentTimeMillis() : now.get());
                }
            };

    @BeforeEach
    void setup() throws Exception {
        var source =
                new DriverManagerDataSource(
                        "jdbc:mysql://"
                                + System.getenv("DB_HOST")
                                + ":3306/flux_tg_accept?useSSL=false&serverTimezone=UTC",
                        System.getenv("DB_USER"),
                        System.getenv("DB_PASSWORD"));
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        clear();
        db.update(
                "INSERT INTO telegram_config(id,enabled,bot_token_enc) VALUES(1,1,'test') ON"
                        + " DUPLICATE KEY UPDATE"
                        + " enabled=1,notify_auth_failed=0,notify_epoch=0,bot_token_enc='test'");
        var signal = new ReminderSignal();
        plans = new TelegramReminderPlans(db, clock, signal);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/bot123:test/sendMessage",
                exchange -> {
                    arrivals.add(System.currentTimeMillis());
                    requests.add(
                            JSONObject.parseObject(
                                    new String(
                                            exchange.getRequestBody().readAllBytes(),
                                            StandardCharsets.UTF_8)));
                    beforeResponse.run();
                    int code = Optional.ofNullable(replies.poll()).orElse(200);
                    if (code != 0) {
                        String reply =
                                code == 200
                                        ? "{\"ok\":true,\"result\":{\"message_id\":7}}"
                                        : "{\"ok\":false,\"error_code\":"
                                                + code
                                                + ",\"parameters\":{\"retry_after\":5}}";
                        byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(code, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                    exchange.close();
                });
        server.start();
        api =
                new TelegramApiClient(
                        HttpClient.newHttpClient(),
                        "http://127.0.0.1:" + server.getAddress().getPort());
        var mapper = mock(TelegramConfigMapper.class);
        config = mock(TelegramConfigService.class);
        var cfg = new TelegramConfig();
        cfg.setEnabled(true);
        cfg.setBotTokenEnc("test");
        when(mapper.selectOne(any())).thenReturn(cfg);
        when(config.getConfigEntity()).thenReturn(cfg);
        when(config.decryptBotToken(cfg)).thenReturn("123:test");
        worker = new TelegramReminderWorker(plans, tx, mapper, config, api, signal, db, clock);
    }

    void clear() {
        db.update("DELETE FROM telegram_reminder_state WHERE user_id BETWEEN 95001 AND 95020");
        db.update("DELETE FROM user_tunnel WHERE user_id BETWEEN 95001 AND 95020");
        db.update("DELETE FROM user WHERE id BETWEEN 95001 AND 95020");
    }

    @AfterEach
    void close() {
        if (worker != null) worker.stop();
        if (server != null) server.stop(0);
        if (db != null) {
            clear();
            db.update("UPDATE telegram_config SET enabled=0 WHERE id=1");
        }
    }

    void account(long id, long quota, long expiry) {
        db.update(
                "INSERT INTO"
                    + " user(id,user,pwd,role_id,exp_time,flow,flow_reset_time,num,created_time,status,telegram_chat_id,telegram_notify_enabled)"
                    + " VALUES(?,?, 'fixture',1,?,?,0,100,1,1,?,1)",
                id,
                "<fixture>" + id,
                expiry,
                quota,
                Long.toString(id));
    }

    void grant(long id, long quota, long expiry) {
        db.update(
                "INSERT INTO"
                    + " user_tunnel(id,user_id,tunnel_id,num,flow,flow_reset_time,exp_time,status)"
                    + " VALUES(?,?,?,1,?,0,?,1)",
                id,
                U,
                id,
                quota,
                expiry);
    }

    void txn(Runnable work) {
        tx.executeWithoutResult(s -> work.run());
    }

    void init(long uid) {
        txn(() -> plans.reconcileOwner(uid));
    }

    void due(long id) {
        txn(() -> plans.due(new TelegramReminderPlans.Ref(U, id == U ? "ACCOUNT" : "GRANT", id)));
    }

    int count(String tail) {
        return db.queryForObject(
                "SELECT COUNT(*) FROM telegram_reminder_event " + tail, Integer.class);
    }

    List<Integer> stages(String metric) {
        return db.queryForList(
                "SELECT stage FROM telegram_reminder_event e JOIN telegram_reminder_state s ON"
                    + " s.id=e.state_id WHERE s.metric=? AND e.status<>'CANCELLED' ORDER BY e.id",
                Integer.class,
                metric);
    }

    long next() {
        return db.queryForObject(
                "SELECT next_due_at FROM telegram_reminder_state WHERE user_id=? AND metric='TIME'",
                Long.class,
                U);
    }

    void use(long id, long bytes) {
        boolean grant = id != U;
        txn(
                () -> {
                    BigInteger before = plans.currentBalance(U, grant, id);
                    db.update(
                            "UPDATE "
                                    + (grant ? "user_tunnel" : "user")
                                    + " SET in_flow=in_flow+? WHERE id=?",
                            bytes,
                            id);
                    plans.flow(U, grant, id, before, plans.currentBalance(U, grant, id), false);
                });
    }

    void expire(long id) {
        txn(
                () -> {
                    plans.naturalExpiry(U, id != U, id, now.get());
                    db.update(
                            "UPDATE "
                                    + (id == U ? "user" : "user_tunnel")
                                    + " SET status=0 WHERE id=?",
                            id);
                });
    }
}
