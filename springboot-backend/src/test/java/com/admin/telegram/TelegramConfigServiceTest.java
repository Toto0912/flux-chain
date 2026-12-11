package com.admin.telegram;

import com.admin.common.lang.R;
import com.admin.entity.TelegramConfig;
import com.admin.entity.User;
import com.admin.entity.ViteConfig;
import com.admin.mapper.TelegramConfigMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.ViteConfigService;
import com.admin.telegram.dto.TelegramAdminConfigUpdateRequest;
import com.admin.telegram.dto.TelegramAdminConfigView;
import com.admin.telegram.dto.TelegramChannelDto;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelegramConfigServiceTest {

    private static final String SAMPLE_TOKEN = "712345678" + ":" + "TEST_" + "a".repeat(26);

    private TelegramConfigMapper configMapper;
    private UserMapper userMapper;
    private ViteConfigService viteConfigService;
    private TelegramApiClient apiClient;
    private TelegramConfigService service;

    @BeforeEach
    void setUp() {
        configMapper = mock(TelegramConfigMapper.class);
        userMapper = mock(UserMapper.class);
        viteConfigService = mock(ViteConfigService.class);
        apiClient = mock(TelegramApiClient.class);
        service = new TelegramConfigService(configMapper, userMapper, viteConfigService, apiClient, "test-jwt-secret-key");
    }

    @Test
    void encryptsTokenMasksOutputAndRetainsWhenBlank() {
        when(configMapper.selectById(TelegramConfigService.CONFIG_ROW_ID)).thenReturn(null);
        when(userMapper.selectOne(any())).thenReturn(null);
        JSONObject meObj = new JSONObject();
        meObj.put("username", "FluxChainBot");
        when(apiClient.getMe(SAMPLE_TOKEN)).thenReturn(TelegramApiClient.TelegramApiResult.success(200, meObj));

        TelegramAdminConfigUpdateRequest req = new TelegramAdminConfigUpdateRequest();
        req.setEnabled(true);
        req.setBotToken(SAMPLE_TOKEN);
        req.setBotUrl("http://t.me/FluxChainBot");
        req.setAdminChatId("123456789");
        req.setAlertChatId("-1001987654321");
        req.setNodeAlertEnabled(true);
        req.setNodeOfflineMinutes(10);
        req.setChannels(List.of(
                new TelegramChannelDto("官方公告频道", "http://t.me/fluxchain_news"),
                new TelegramChannelDto("", "")
        ));

        R saveRes = service.updateAdminConfig(req);
        assertEquals(0, saveRes.getCode());

        ArgumentCaptor<TelegramConfig> captor = ArgumentCaptor.forClass(TelegramConfig.class);
        verify(configMapper).insert(captor.capture());
        TelegramConfig saved = captor.getValue();
        assertNotNull(saved.getBotTokenEnc());
        assertFalse(saved.getBotTokenEnc().contains(SAMPLE_TOKEN));
        assertEquals(SAMPLE_TOKEN, service.decryptBotToken(saved));
        assertEquals("https://t.me/FluxChainBot", saved.getBotUrl());
        assertEquals("FluxChainBot", saved.getBotUsername());
        assertTrue(saved.getBotTokenMask().contains("***"));

        TelegramAdminConfigView view = service.getAdminConfigView();
        assertTrue(view.isEnabled());
        assertTrue(view.isTokenConfigured());
        assertEquals(saved.getBotTokenMask(), view.getBotTokenMask());
        assertEquals(1, view.getChannels().size());
        assertEquals("https://t.me/fluxchain_news", view.getChannels().get(0).getUrl());

        // Second update with blank token preserves existing encrypted token
        when(configMapper.selectById(TelegramConfigService.CONFIG_ROW_ID)).thenReturn(saved);
        TelegramAdminConfigUpdateRequest update2 = new TelegramAdminConfigUpdateRequest();
        update2.setEnabled(true);
        update2.setBotToken("");
        update2.setBotUrl("https://t.me/FluxChainBot");
        update2.setAdminChatId("123456789");
        update2.setNodeAlertEnabled(false);
        update2.setNodeOfflineMinutes(5);
        update2.setChannels(List.of());

        R res2 = service.updateAdminConfig(update2);
        assertEquals(0, res2.getCode());
        ArgumentCaptor<TelegramConfig> updateCaptor = ArgumentCaptor.forClass(TelegramConfig.class);
        verify(configMapper).saveAdminSettings(updateCaptor.capture());
        assertEquals(saved.getBotTokenEnc(), updateCaptor.getValue().getBotTokenEnc());
    }

    @Test
    void rejectsInvalidTokenUrlsDuplicateChannelsAndUserConflicts() {
        when(configMapper.selectById(TelegramConfigService.CONFIG_ROW_ID)).thenReturn(null);

        TelegramAdminConfigUpdateRequest badToken = new TelegramAdminConfigUpdateRequest();
        badToken.setEnabled(true);
        badToken.setBotToken("not-a-valid-token");
        assertNotEquals(0, service.updateAdminConfig(badToken).getCode());

        TelegramAdminConfigUpdateRequest badUrl = new TelegramAdminConfigUpdateRequest();
        badUrl.setEnabled(true);
        badUrl.setBotToken(SAMPLE_TOKEN);
        badUrl.setAdminChatId("123456789");
        badUrl.setBotUrl("javascript:alert(1)");
        assertNotEquals(0, service.updateAdminConfig(badUrl).getCode());

        TelegramAdminConfigUpdateRequest dupChannels = new TelegramAdminConfigUpdateRequest();
        dupChannels.setEnabled(true);
        dupChannels.setBotToken(SAMPLE_TOKEN);
        dupChannels.setAdminChatId("123456789");
        dupChannels.setBotUrl("https://t.me/FluxChainBot");
        dupChannels.setChannels(List.of(
                new TelegramChannelDto("A", "https://t.me/dup"),
                new TelegramChannelDto("B", "http://t.me/dup")
        ));
        assertNotEquals(0, service.updateAdminConfig(dupChannels).getCode());

        User boundUser = new User();
        boundUser.setId(5L);
        boundUser.setUser("alice");
        when(userMapper.selectOne(any())).thenReturn(boundUser);

        TelegramAdminConfigUpdateRequest conflictReq = new TelegramAdminConfigUpdateRequest();
        conflictReq.setEnabled(true);
        conflictReq.setBotToken(SAMPLE_TOKEN);
        conflictReq.setAdminChatId("123456789");
        conflictReq.setBotUrl("https://t.me/FluxChainBot");
        assertNotEquals(0, service.updateAdminConfig(conflictReq).getCode());
    }

    @Test
    void sendTestNotificationRoutesToAdminOrAlertTarget() {
        when(configMapper.selectById(TelegramConfigService.CONFIG_ROW_ID)).thenReturn(null);
        when(userMapper.selectOne(any())).thenReturn(null);
        JSONObject meObj = new JSONObject();
        meObj.put("username", "FluxChainBot");
        when(apiClient.getMe(SAMPLE_TOKEN)).thenReturn(TelegramApiClient.TelegramApiResult.success(200, meObj));
        when(apiClient.sendMessage(eq(SAMPLE_TOKEN), anyString(), anyString(), isNull()))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, new JSONObject()));
        ViteConfig vc = new ViteConfig();
        vc.setValue("FluxChain");
        when(viteConfigService.getOne(any())).thenReturn(vc);

        TelegramAdminConfigUpdateRequest req = new TelegramAdminConfigUpdateRequest();
        req.setEnabled(true);
        req.setBotToken(SAMPLE_TOKEN);
        req.setBotUrl("https://t.me/FluxChainBot");
        req.setAdminChatId("123456789");
        req.setAlertChatId("-1001987654321");
        assertEquals(0, service.updateAdminConfig(req).getCode());

        assertEquals(0, service.sendTestNotification("admin").getCode());
        verify(apiClient).sendMessage(eq(SAMPLE_TOKEN), eq("123456789"), anyString(), isNull());

        assertEquals(0, service.sendTestNotification("alert").getCode());
        verify(apiClient).sendMessage(eq(SAMPLE_TOKEN), eq("-1001987654321"), anyString(), isNull());
    }

    @Test
    void masksIpv4AndIpv6LastTwoSegmentsInIpAndHostPort() {
        assertEquals("-", TelegramConfigService.maskIp(null));
        assertEquals("133.5.*.*", TelegramConfigService.maskIp("133.5.12.34"));
        assertEquals("133.5.*.*, 10.0.*.*", TelegramConfigService.maskIp("133.5.12.34,10.0.1.2"));
        assertEquals("2001:db8:*:*", TelegramConfigService.maskIp("2001:db8:85a3::1"));
        assertEquals("[2001:db8:*:*]:443", TelegramConfigService.maskHostPort("[2001:db8:85a3::1]:443"));
        assertEquals("1.1.*.*:443", TelegramConfigService.maskHostPort("1.1.1.1:443"));
        assertEquals("ex*.com:8443", TelegramConfigService.maskHostPort("example.com:8443"));
        assertEquals("ak*.*.xyz:11301", TelegramConfigService.maskHostPort("akira.node.xyz:11301"));
        assertEquals("ak*.*.xyz", TelegramConfigService.maskIp("akira.a.b.xyz"));
        assertEquals("*.xyz", TelegramConfigService.maskIp("a.xyz"));
        assertEquals("*.xyz:443", TelegramConfigService.maskHostPort("ab.xyz:443"));
        assertEquals("*.xyz", TelegramConfigService.maskIp("ab.sub.xyz"));
    }
}
