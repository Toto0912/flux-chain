package com.admin.telegram;

import com.admin.common.lang.R;
import com.admin.entity.TelegramConfig;
import com.admin.entity.User;
import com.admin.entity.ViteConfig;
import com.admin.mapper.UserMapper;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelegramUserNotifyServiceTest {


    private TelegramConfigService configService;
    private UserMapper userMapper;
    private ViteConfigService viteConfigService;
    private TelegramApiClient apiClient;
    private AtomicLong nowMillis;
    private TelegramUserNotifyService notifyService;
    private final TelegramReminderPlans plans = mock(TelegramReminderPlans.class);
    private User alice;

    @BeforeEach
    void setUp() {
        configService = mock(TelegramConfigService.class);
        userMapper = mock(UserMapper.class);
        viteConfigService = mock(ViteConfigService.class);
        apiClient = mock(TelegramApiClient.class);
        nowMillis = new AtomicLong(1_765_000_000_000L);

        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override
            public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override
            public Instant instant() { return Instant.ofEpochMilli(nowMillis.get()); }
        };

        notifyService = new TelegramUserNotifyService(
                configService, userMapper, plans, viteConfigService, apiClient, clock);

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
        when(userMapper.selectOne(any())).thenReturn(alice);

        when(apiClient.sendMessage(anyString(), anyString(), anyString(), isNull()))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, new JSONObject()));
    }

    @Test
    void validatesSettingsAndReplansOnChange() {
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

        // Valid save succeeds and replans the subscription
        alice.setTelegramChatId("5181794621");
        when(userMapper.update(isNull(), any())).thenReturn(1);
        R ok = notifyService.updateNotifySettings(2L, 1, req);
        assertEquals(0, ok.getCode());
        verify(userMapper).update(isNull(), any());
        verify(plans).reconcileOwner(2L,true,true);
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
