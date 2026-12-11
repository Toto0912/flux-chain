package com.admin.telegram;

import static org.junit.jupiter.api.Assertions.*;

import com.admin.controller.FlowController;
import com.admin.telegram.dto.TelegramAdminConfigUpdateRequest;
import com.admin.telegram.dto.TelegramUserNotifyUpdateRequest;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.annotation.Resource;

@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:mysql://${DB_HOST}:3306/flux_tg_accept?useSSL=false&serverTimezone=UTC")
@EnabledIfEnvironmentVariable(named = "FLUXCHAIN_REMINDER_TEST_DB", matches = "flux_tg_accept")
@DirtiesContext
class TelegramReminderSpringTest {
    record Request(long at, String text) {}

    static final List<Request> requests = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class LocalTelegram {
        @Bean(destroyMethod = "stopServer")
        Stub localStub() throws Exception {
            return new Stub();
        }

        @Bean
        @Primary
        TelegramApiClient localClient(Stub stub) {
            return new TelegramApiClient(
                    HttpClient.newHttpClient(),
                    "http://127.0.0.1:" + stub.server.getAddress().getPort());
        }
    }

    static class Stub {
        final HttpServer server;

        Stub() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/",
                    exchange -> {
                        String request =
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8);
                        if (exchange.getRequestURI().getPath().endsWith("sendMessage"))
                            requests.add(
                                    new Request(
                                            System.currentTimeMillis(),
                                            JSONObject.parseObject(request).getString("text")));
                        byte[] body =
                                "{\"ok\":true,\"result\":{\"username\":\"test_bot\",\"message_id\":851}}"
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                        exchange.close();
                    });
            server.start();
        }

        public void stopServer() {
            server.stop(0);
        }
    }

    @MockBean TelegramBotRunner botPolling;
    @MockBean TelegramNodeMonitorService nodeAlerts;
    @Resource TelegramConfigService config;
    @Resource TelegramUserNotifyService notify;
    @Resource FlowController flow;
    @Resource JdbcTemplate db;
    @Resource org.springframework.transaction.support.TransactionTemplate transactions;

    @AfterEach
    void clean() {
        db.update("UPDATE telegram_config SET enabled=0 WHERE id=1");
        db.update("DELETE FROM telegram_reminder_state WHERE user_id=96501");
        db.update("DELETE FROM forward WHERE id=96506");
        db.update("DELETE FROM user_tunnel WHERE id=96505");
        db.update("DELETE FROM user WHERE id=96501");
        db.update("DELETE FROM tunnel WHERE id=96504");
        db.update("DELETE FROM node WHERE id=96503");
    }

    Request await(String text) throws InterruptedException {
        long deadline = System.nanoTime() + 9_000_000_000L;
        do {
            var match = requests.stream().filter(r -> r.text.contains(text)).findFirst();
            if (match.isPresent()) return match.get();
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("未收到 " + text + "，已收到 " + requests);
    }

    @Test
    void realSpringSchedulerAndAuthenticatedAccounting() throws Exception {
        clean();
        requests.clear();
        var admin = new TelegramAdminConfigUpdateRequest();
        admin.setEnabled(true);
        admin.setBotToken("712345678:TEST_" + "a".repeat(26));
        admin.setBotUrl("https://t.me/test_bot");
        admin.setAdminChatId("123456789");
        assertEquals(0, config.updateAdminConfig(admin).getCode());
        long epoch =
                db.queryForObject(
                        "SELECT notify_epoch FROM telegram_config WHERE id=1", Long.class);
        admin.setBotToken("");
        assertEquals(0, config.updateAdminConfig(admin).getCode());
        assertEquals(
                epoch,
                db.queryForObject(
                        "SELECT notify_epoch FROM telegram_config WHERE id=1", Long.class));
        long expiry = System.currentTimeMillis() + 6500;
        db.update(
                "INSERT INTO"
                    + " user(id,user,pwd,role_id,exp_time,flow,flow_reset_time,num,created_time,status,telegram_chat_id)"
                    + " VALUES(96501,'tg-fixture','test',1,?,6,0,10,1,1,'96501')",
                expiry);
        db.update(
                "INSERT INTO node(id,name,secret,server_ip,port_sta,port_end,created_time,status)"
                        + " VALUES(96503,'fixture','local-test-node','127.0.0.1',1000,65000,1,1)");
        db.update(
                "INSERT INTO"
                    + " tunnel(id,name,in_node_id,in_ip,out_node_id,out_ip,type,flow,created_time,updated_time,status)"
                    + " VALUES(96504,'fixture',96503,'127.0.0.1',96503,'127.0.0.1',1,1,1,1,1)");
        db.update(
                "INSERT INTO"
                    + " user_tunnel(id,user_id,tunnel_id,num,flow,flow_reset_time,exp_time,status)"
                    + " VALUES(96505,96501,96504,10,50,0,?,1)",
                expiry + 10 * ReminderRules.DAY);
        db.update(
                "INSERT INTO"
                    + " forward(id,user_id,user_name,name,tunnel_id,in_port,remote_addr,created_time,updated_time,status)"
                    + " VALUES(96506,96501,'fixture','fixture',96504,12001,'127.0.0.1:80',1,1,1)");
        var settings = new TelegramUserNotifyUpdateRequest();
        settings.setNotifyEnabled(true);
        assertEquals(0, notify.updateNotifySettings(96501, 1, settings).getCode());
        await("已进入到期前");
        Thread.sleep(1100);
        var commitTime = new java.util.concurrent.atomic.AtomicLong();
        transactions.executeWithoutResult(
                status -> {
                    org.springframework.transaction.support.TransactionSynchronizationManager
                            .registerSynchronization(
                                    new org.springframework.transaction.support
                                            .TransactionSynchronization() {
                                        @Override
                                        public void afterCommit() {
                                            commitTime.set(System.currentTimeMillis());
                                        }
                                    });
                    assertEquals(
                            200,
                            flow.uploadFlowData(
                                            "{\"n\":\"96506_96501_96505_tcp\",\"d\":1073741824,\"u\":0}",
                                            null,
                                            "local-test-node")
                                    .getStatusCodeValue());
                });
        assertTrue(commitTime.get() > 0);
        long flowLag = await("账号流量提醒").at - commitTime.get();
        long expiryLag = await("已到期").at - expiry;
        int before =
                db.queryForObject(
                        "SELECT COUNT(*) FROM telegram_reminder_event WHERE user_id=96501",
                        Integer.class);
        assertEquals(0, notify.sendTestNotification(96501, 1).getCode());
        await("通知与提醒测试");
        assertEquals(3, before);
        assertEquals(
                before,
                db.queryForObject(
                        "SELECT COUNT(*) FROM telegram_reminder_event WHERE user_id=96501",
                        Integer.class));
        System.out.printf(
                "TG_SPRING flow_commit_to_http_ms=%d expiry_to_http_ms=%d formal=%d manual=1%n",
                flowLag, expiryLag, before);
        assertTrue(flowLag >= 0 && flowLag < 2000);
        assertTrue(expiryLag >= 0 && expiryLag < 2000);
    }
}
