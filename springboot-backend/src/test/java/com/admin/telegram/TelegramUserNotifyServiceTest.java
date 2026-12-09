package com.admin.telegram;

import com.admin.common.lang.R;
import com.admin.entity.TelegramConfig;
import com.admin.entity.TelegramUserAlertLog;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.entity.ViteConfig;
import com.admin.mapper.TelegramUserAlertLogMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.mapper.UserTunnelMapper;
import com.admin.service.ViteConfigService;
import com.admin.telegram.dto.TelegramUserNotifyUpdateRequest;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelegramUserNotifyServiceTest {

    private static final long GB = 1073741824L;
    private static final long DAY = 86_400_000L;

    private TelegramConfigService configService;
    private UserMapper userMapper;
    private UserTunnelMapper userTunnelMapper;
    private TunnelMapper tunnelMapper;
    private TelegramUserAlertLogMapper alertLogMapper;
    private ViteConfigService viteConfigService;
    private TelegramApiClient apiClient;
    private AtomicLong nowMillis;
    private ConcurrentHashMap<String, TelegramUserAlertLog> logStore;
    private TelegramUserNotifyService notifyService;
    private User alice;

    @BeforeEach
    void setUp() {
        configService = mock(TelegramConfigService.class);
        userMapper = mock(UserMapper.class);
        userTunnelMapper = mock(UserTunnelMapper.class);
        tunnelMapper = mock(TunnelMapper.class);
        alertLogMapper = mock(TelegramUserAlertLogMapper.class);
        viteConfigService = mock(ViteConfigService.class);
        apiClient = mock(TelegramApiClient.class);
        nowMillis = new AtomicLong(1_765_000_000_000L);
        logStore = new ConcurrentHashMap<>();

        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override
            public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override
            public Instant instant() { return Instant.ofEpochMilli(nowMillis.get()); }
        };

        notifyService = new TelegramUserNotifyService(
                configService, userMapper, userTunnelMapper, tunnelMapper,
                alertLogMapper, viteConfigService, apiClient, clock);

        TelegramConfig cfg = new TelegramConfig();
        cfg.setEnabled(true);
        when(configService.getConfigEntity()).thenReturn(cfg);
        when(configService.decryptBotToken(cfg)).thenReturn("123:token");

        alice = new User();
        alice.setId(2L);
        alice.setUser("alice");
        alice.setRoleId(1);
        alice.setStatus(1);
        alice.setTelegramChatId("5181794621");
        alice.setTelegramNotifyEnabled(true);
        alice.setTelegramNotifyExpireDays(3);
        alice.setTelegramNotifyRemainFlowGb(5);
        when(userMapper.selectById(2L)).thenReturn(alice);

        when(alertLogMapper.selectList(null)).thenAnswer(inv -> List.copyOf(logStore.values()));
        when(alertLogMapper.selectById(any())).thenAnswer(inv -> logStore.get(inv.getArgument(0).toString()));
        when(alertLogMapper.insert(any(TelegramUserAlertLog.class))).thenAnswer(inv -> {
            TelegramUserAlertLog log = inv.getArgument(0);
            logStore.put(log.getAlertKey(), new TelegramUserAlertLog(log.getAlertKey(), log.getLastSentTime()));
            return 1;
        });
        when(alertLogMapper.updateById(any(TelegramUserAlertLog.class))).thenAnswer(inv -> {
            TelegramUserAlertLog log = inv.getArgument(0);
            logStore.put(log.getAlertKey(), new TelegramUserAlertLog(log.getAlertKey(), log.getLastSentTime()));
            return 1;
        });
        when(alertLogMapper.deleteById(any())).thenAnswer(inv -> logStore.remove(inv.getArgument(0).toString()) != null ? 1 : 0);
        when(apiClient.sendMessage(anyString(), anyString(), anyString(), isNull()))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, new JSONObject()));
    }

    @Test
    void validatesSettingsAndClearsAlertLogsOnSave() {
        TelegramUserNotifyUpdateRequest req = new TelegramUserNotifyUpdateRequest();
        req.setNotifyEnabled(true);
        req.setNotifyExpireDays(7);
        req.setNotifyRemainFlowGb(10);

        // Admin blocked
        assertNotEquals(0, notifyService.updateNotifySettings(1L, 0, req).getCode());

        // Invalid ranges blocked
        req.setNotifyExpireDays(0);
        assertNotEquals(0, notifyService.updateNotifySettings(2L, 1, req).getCode());
        req.setNotifyExpireDays(7);
        req.setNotifyRemainFlowGb(10001);
        assertNotEquals(0, notifyService.updateNotifySettings(2L, 1, req).getCode());

        // Unbound user blocked from enabling
        alice.setTelegramChatId(null);
        req.setNotifyRemainFlowGb(10);
        assertNotEquals(0, notifyService.updateNotifySettings(2L, 1, req).getCode());

        // Valid save succeeds and clears user's alert logs
        alice.setTelegramChatId("5181794621");
        when(userMapper.update(isNull(), any())).thenReturn(1);
        R ok = notifyService.updateNotifySettings(2L, 1, req);
        assertEquals(0, ok.getCode());
        verify(userMapper).update(isNull(), any());
        verify(alertLogMapper).delete(any());
    }

    @Test
    void testNotificationEnforcesRateLimitAndTranslates403() {
        ViteConfig vc = new ViteConfig();
        vc.setValue("FluxChain");
        when(viteConfigService.getOne(any())).thenReturn(vc);

        // 403 error prompt
        when(apiClient.sendMessage(eq("123:token"), eq("5181794621"), anyString(), isNull()))
                .thenReturn(TelegramApiClient.TelegramApiResult.failure(403, 403, "Forbidden", null));
        R err403 = notifyService.sendTestNotification(2L, 1);
        assertNotEquals(0, err403.getCode());
        assertTrue(err403.getMsg().contains("Start"));

        // Success then 15s rate limit
        when(apiClient.sendMessage(eq("123:token"), eq("5181794621"), anyString(), isNull()))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, new JSONObject()));
        R ok = notifyService.sendTestNotification(2L, 1);
        assertEquals(0, ok.getCode());

        R rateLimited = notifyService.sendTestNotification(2L, 1);
        assertNotEquals(0, rateLimited.getCode());
        assertTrue(rateLimited.getMsg().contains("频繁"));

        nowMillis.addAndGet(16_000L);
        assertEquals(0, notifyService.sendTestNotification(2L, 1).getCode());
    }

    @Test
    void consolidatesAlertsRespects24hCooldownAndClearsOnRecovery() {
        long now = nowMillis.get();
        alice.setExpTime(now + 10 * DAY);
        alice.setFlow(100L);
        alice.setInFlow(10 * GB);
        alice.setOutFlow(10 * GB);

        Tunnel t1 = new Tunnel();
        t1.setId(88L);
        t1.setName("JP-Direct");
        when(tunnelMapper.selectList(null)).thenReturn(List.of(t1));

        UserTunnel ut = new UserTunnel();
        ut.setId(55);
        ut.setUserId(2);
        ut.setTunnelId(88);
        ut.setStatus(1);
        ut.setExpTime(now + 10 * DAY);
        ut.setFlow(50L);
        ut.setInFlow(10 * GB);
        ut.setOutFlow(0L);

        when(userMapper.selectList(any())).thenReturn(List.of(alice));
        when(userTunnelMapper.selectList(any())).thenReturn(List.of(ut));

        // 1. Everything above threshold -> no alert
        notifyService.evaluateUserAlerts();
        verify(apiClient, never()).sendMessage(any(), any(), any(), any());

        // 2. Account expiry < 3d AND tunnel remain flow < 5GB -> 1 consolidated alert with zero DB IDs
        alice.setExpTime(now + 2 * DAY);
        ut.setInFlow(47 * GB); // 3 GB remaining < 5 GB
        notifyService.evaluateUserAlerts();

        ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
        verify(apiClient, times(1)).sendMessage(eq("123:token"), eq("5181794621"), msgCaptor.capture(), isNull());
        String msg = msgCaptor.getValue();
        assertTrue(msg.contains("账号有效期"));
        assertTrue(msg.contains("隧道「JP-Direct」剩余流量"));
        assertFalse(msg.contains("#55"));
        assertFalse(msg.contains("#88"));

        // 3. Re-evaluate within 24h -> suppressed by cooldown
        nowMillis.addAndGet(6 * 3_600_000L);
        notifyService.evaluateUserAlerts();
        verify(apiClient, times(1)).sendMessage(any(), any(), any(), any());

        // 4. After >24h -> sends again
        nowMillis.addAndGet(19 * 3_600_000L);
        alice.setExpTime(nowMillis.get() + 2 * DAY);
        notifyService.evaluateUserAlerts();
        verify(apiClient, times(2)).sendMessage(any(), any(), any(), any());

        // 5. Recover above threshold -> clears alert log, then dropping again alerts immediately
        alice.setExpTime(nowMillis.get() + 10 * DAY);
        ut.setInFlow(10 * GB);
        notifyService.evaluateUserAlerts();
        assertTrue(logStore.isEmpty());

        alice.setExpTime(nowMillis.get() + DAY);
        notifyService.evaluateUserAlerts();
        verify(apiClient, times(3)).sendMessage(any(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void nullThresholdsFallbackToDefaultsOnSave() {
        alice.setTelegramNotifyExpireDays(10);
        alice.setTelegramNotifyRemainFlowGb(20);
        when(userMapper.update(isNull(), any())).thenReturn(1);

        TelegramUserNotifyUpdateRequest req = new TelegramUserNotifyUpdateRequest();
        req.setNotifyEnabled(true);
        req.setNotifyExpireDays(null);
        req.setNotifyRemainFlowGb(null);

        R ok = notifyService.updateNotifySettings(2L, 1, req);
        assertEquals(0, ok.getCode());

        ArgumentCaptor<UpdateWrapper<User>> wrapperCaptor = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(userMapper).update(isNull(), wrapperCaptor.capture());
        UpdateWrapper<User> wrapper = wrapperCaptor.getValue();
        assertTrue(wrapper.getSqlSet().contains("telegram_notify_expire_days"));
        assertTrue(wrapper.getSqlSet().contains("telegram_notify_remain_flow_gb"));
        assertTrue(wrapper.getParamNameValuePairs().containsValue(TelegramUserNotifyService.DEFAULT_EXPIRE_DAYS));
        assertTrue(wrapper.getParamNameValuePairs().containsValue(TelegramUserNotifyService.DEFAULT_REMAIN_FLOW_GB));
    }
}
