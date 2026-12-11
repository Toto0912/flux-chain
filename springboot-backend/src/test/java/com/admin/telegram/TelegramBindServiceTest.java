package com.admin.telegram;

import com.admin.common.lang.R;
import com.admin.entity.TelegramConfig;
import com.admin.entity.User;
import com.admin.mapper.UserMapper;
import com.admin.telegram.dto.TelegramBindCodeView;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelegramBindServiceTest {

    private TelegramConfigService configService;
    private UserMapper userMapper;
    private TelegramApiClient apiClient;
    private AtomicLong nowMillis;
    private TelegramBindService bindService;
    private TelegramConfig cfg;
    private User alice;

    private final TelegramReminderPlans plans = mock(TelegramReminderPlans.class);

    @BeforeEach
    void setUp() {
        configService = mock(TelegramConfigService.class);
        userMapper = mock(UserMapper.class);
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
        bindService = new TelegramBindService(configService, userMapper, apiClient, clock, plans);

        cfg = new TelegramConfig();
        cfg.setEnabled(true);
        cfg.setBotUsername("FluxChainBot");
        cfg.setBotUrl("https://t.me/FluxChainBot");
        cfg.setAdminChatId("111222333");
        cfg.setAlertChatId("-1001987654321");
        when(configService.getConfigEntity()).thenReturn(cfg);
        when(configService.decryptBotToken(cfg)).thenReturn("123456:token");

        alice = new User();
        alice.setId(2L);
        alice.setUser("alice");
        alice.setRoleId(1);
        alice.setStatus(1);
        when(userMapper.selectById(2L)).thenReturn(alice);
    }

    @Test
    void optionBBindCodeSingleUseAndExpiryAndConflictProtection() {
        R codeRes = bindService.createBindCode(2L, 1);
        assertEquals(0, codeRes.getCode());
        TelegramBindCodeView view = (TelegramBindCodeView) codeRes.getData();
        assertTrue(view.getCode().startsWith("bind_"));
        assertEquals("https://t.me/FluxChainBot?start=" + view.getCode(), view.getDeepLink());
        assertEquals(300, view.getExpiresInSeconds());

        // Cannot bind using adminChatId
        assertTrue(bindService.consumeBindCode(view.getCode(), "111222333").isEmpty());
        // Code was consumed on attempt, so generate a fresh one
        TelegramBindCodeView view2 = (TelegramBindCodeView) bindService.createBindCode(2L, 1).getData();
        when(userMapper.selectOne(any())).thenReturn(null);
        when(plans.bind(anyLong(), nullable(String.class), anyLong())).thenReturn(true);

        Optional<User> bound = bindService.consumeBindCode(view2.getCode(), "987654321");
        assertTrue(bound.isPresent());
        assertEquals("987654321", bound.get().getTelegramChatId());
        // Replay fails
        assertTrue(bindService.consumeBindCode(view2.getCode(), "987654321").isEmpty());

        // Expired code fails
        TelegramBindCodeView view3 = (TelegramBindCodeView) bindService.createBindCode(2L, 1).getData();
        nowMillis.addAndGet(301_000L);
        assertTrue(bindService.consumeBindCode(view3.getCode(), "987654321").isEmpty());
    }

    @Test
    void optionAManualBindValidatesAndHandlesUnstartedDmGracefully() {
        assertNotEquals(0, bindService.manualBind(1L, 0, "987654321").getCode());
        assertNotEquals(0, bindService.manualBind(2L, 1, "-100123456").getCode());
        assertNotEquals(0, bindService.manualBind(2L, 1, "111222333").getCode());

        User bob = new User();
        bob.setId(3L);
        when(userMapper.selectOne(any())).thenReturn(bob);
        assertNotEquals(0, bindService.manualBind(2L, 1, "987654321").getCode());

        when(userMapper.selectOne(any())).thenReturn(null);
        when(plans.bind(anyLong(), nullable(String.class), anyLong())).thenReturn(true);
        when(apiClient.sendMessage(anyString(), eq("987654321"), anyString(), isNull()))
                .thenReturn(TelegramApiClient.TelegramApiResult.failure(403, 403, "Forbidden", null));

        R saved = bindService.manualBind(2L, 1, "987654321");
        assertEquals(0, saved.getCode());
        assertTrue(saved.getData().toString().contains("Start"));

        // DuplicateKeyException fallback
        when(plans.bind(anyLong(), anyString(), anyLong())).thenThrow(new DuplicateKeyException("dup"));
        assertNotEquals(0, bindService.manualBind(2L, 1, "987654322").getCode());
    }

    @Test
    void unbindClearsBindingAndAdminCannotBind() {
        assertNotEquals(0, bindService.createBindCode(1L, 0).getCode());
        assertNotEquals(0, bindService.unbind(1L, 0).getCode());

        when(plans.bind(anyLong(), nullable(String.class), anyLong())).thenReturn(true);
        assertEquals(0, bindService.unbind(2L, 1).getCode());
        verify(plans).bind(anyLong(), isNull(), anyLong());
    }
}
