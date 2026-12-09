package com.admin.telegram;

import com.admin.common.dto.UserPackageDto;
import com.admin.entity.ForwardChain;
import com.admin.entity.Node;
import com.admin.entity.TelegramConfig;
import com.admin.entity.User;
import com.admin.mapper.ForwardChainMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.UserMapper;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelegramCommandHandlerTest {

    private static final String BOT_TOKEN = "123456789:token";

    private TelegramConfigService configService;
    private TelegramBindService bindService;
    private TelegramApiClient apiClient;
    private TelegramNodeMonitorService monitorService;
    private NodeMapper nodeMapper;
    private ForwardChainMapper chainMapper;
    private UserMapper userMapper;
    private TelegramCommandHandler handler;
    private TelegramConfig cfg;
    private final AtomicBoolean node1Online = new AtomicBoolean(true);

    @BeforeEach
    void setUp() {
        configService = mock(TelegramConfigService.class);
        bindService = mock(TelegramBindService.class);
        apiClient = mock(TelegramApiClient.class);
        monitorService = mock(TelegramNodeMonitorService.class);
        nodeMapper = mock(NodeMapper.class);
        chainMapper = mock(ForwardChainMapper.class);
        userMapper = mock(UserMapper.class);

        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_765_000_000_000L), ZoneOffset.UTC);
        handler = new TelegramCommandHandler(configService, bindService, apiClient, monitorService,
                nodeMapper, chainMapper, userMapper, clock) {
            @Override
            protected boolean isNodeOnline(long nodeId) {
                return nodeId == 1L && node1Online.get();
            }
        };

        cfg = new TelegramConfig();
        cfg.setEnabled(true);
        cfg.setBotUsername("FluxChainBot");
        cfg.setAdminChatId("-100555666");
        when(configService.getConfigEntity()).thenReturn(cfg);
    }

    private JSONObject messageUpdate(long chatId, String chatType, long fromId, String text) {
        JSONObject chat = new JSONObject();
        chat.put("id", chatId);
        chat.put("type", chatType);
        JSONObject from = new JSONObject();
        from.put("id", fromId);
        JSONObject msg = new JSONObject();
        msg.put("chat", chat);
        msg.put("from", from);
        msg.put("text", text);
        JSONObject upd = new JSONObject();
        upd.put("update_id", 1L);
        upd.put("message", msg);
        return upd;
    }

    private JSONObject callbackUpdate(long chatId, String chatType, long fromId, long messageId, String data) {
        JSONObject chat = new JSONObject();
        chat.put("id", chatId);
        chat.put("type", chatType);
        JSONObject msg = new JSONObject();
        msg.put("chat", chat);
        msg.put("message_id", messageId);
        JSONObject from = new JSONObject();
        from.put("id", fromId);
        JSONObject cb = new JSONObject();
        cb.put("id", "cbq-1");
        cb.put("from", from);
        cb.put("message", msg);
        cb.put("data", data);
        JSONObject upd = new JSONObject();
        upd.put("update_id", 2L);
        upd.put("callback_query", cb);
        return upd;
    }

    @Test
    void silentlyIgnoresUnboundDisabledUserAndNonAdminGroupMember() {
        // Stranger private message
        when(userMapper.selectOne(any())).thenReturn(null);
        handler.handleUpdate(BOT_TOKEN, messageUpdate(99999L, "private", 99999L, "/start"));
        verify(apiClient, never()).sendMessage(any(), any(), any(), any());

        // Disabled user
        User disabled = new User();
        disabled.setId(2L);
        disabled.setUser("bob");
        disabled.setRoleId(1);
        disabled.setStatus(0);
        when(userMapper.selectOne(any())).thenReturn(disabled);
        handler.handleUpdate(BOT_TOKEN, messageUpdate(98765L, "private", 98765L, "/account"));
        verify(apiClient, never()).sendMessage(any(), any(), any(), any());

        // Regular group member in admin group
        when(apiClient.getChatMember(BOT_TOKEN, "-100555666", 77777L))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, "member"));
        handler.handleUpdate(BOT_TOKEN, messageUpdate(-100555666L, "supergroup", 77777L, "/nodes@FluxChainBot"));
        verify(apiClient, never()).sendMessage(any(), any(), any(), any());

        // Command directed at another bot
        when(apiClient.getChatMember(BOT_TOKEN, "-100555666", 88888L))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, "administrator"));
        handler.handleUpdate(BOT_TOKEN, messageUpdate(-100555666L, "supergroup", 88888L, "/nodes@OtherBot"));
        verify(apiClient, never()).sendMessage(any(), any(), any(), any());
    }

    @Test
    void adminGroupAdminCanQueryNodesAndChainsWithoutLeakingSecrets() {
        when(apiClient.getChatMember(BOT_TOKEN, "-100555666", 88888L))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, "administrator"));

        Node n1 = new Node();
        n1.setId(1L);
        n1.setName("Node<JP>&1");
        n1.setSecret("TOP_SECRET_NODE_KEY");
        n1.setServerIp("203.0.113.1");
        n1.setPortSta(10000);
        n1.setPortEnd(20000);
        n1.setVersion("1.2.0");
        when(nodeMapper.selectList(any())).thenReturn(List.of(n1));

        handler.handleUpdate(BOT_TOKEN, messageUpdate(-100555666L, "supergroup", 88888L, "/nodes@FluxChainBot"));

        ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
        verify(apiClient).sendMessage(eq(BOT_TOKEN), eq("-100555666"), msgCaptor.capture(), any());
        String text = msgCaptor.getValue();
        assertTrue(text.contains("Node&lt;JP&gt;&amp;1"));
        assertTrue(text.contains("203.0.*.*"));
        assertFalse(text.contains("203.0.113.1"));
        assertFalse(text.contains("TOP_SECRET_NODE_KEY"));
        assertFalse(text.contains("#1 "));

        ForwardChain chain = new ForwardChain();
        chain.setId(10L);
        chain.setName("Chain<Alpha>");
        chain.setStatus(1);
        chain.setInNodeId(1L);
        chain.setInPort(30001);
        chain.setRemoteAddr("1.1.1.1:443,8.8.8.8:443");
        chain.setStrategy("round");
        chain.setProtocol("tls");
        chain.setProbeMode("udp_echo");
        chain.setSelectedPathIndex(0);
        chain.setPathsJson("[{\"available\":true,\"latencyMs\":42.5}]");
        when(chainMapper.selectDisplayList()).thenReturn(List.of(chain));

        handler.handleUpdate(BOT_TOKEN, messageUpdate(-100555666L, "supergroup", 88888L, "/chains"));
        verify(apiClient, times(2)).sendMessage(eq(BOT_TOKEN), eq("-100555666"), msgCaptor.capture(), any());
        String chainText = msgCaptor.getValue();
        assertTrue(chainText.contains("Chain&lt;Alpha&gt;"));
        assertTrue(chainText.contains("1.1.*.*:443 (+1)"));
        assertFalse(chainText.contains("1.1.1.1"));
        assertFalse(chainText.contains("#10 "));
    }

    @Test
    void normalUserBindAndAccountPaginationAndStrictScoping() {
        User alice = new User();
        alice.setId(5L);
        alice.setUser("alice<1>");
        alice.setPwd("HASHED_PWD_NEVER_SHOW");
        alice.setRoleId(1);
        alice.setStatus(1);
        alice.setFlow(100L);
        alice.setInFlow(1024L * 1024L * 1024L);
        alice.setOutFlow(0L);
        alice.setNum(10);
        alice.setFlowResetTime(1L);
        alice.setExpTime(0L);

        when(bindService.consumeBindCode("bind_abc123", "55555")).thenReturn(Optional.of(alice));
        handler.handleUpdate(BOT_TOKEN, messageUpdate(55555L, "private", 55555L, "/start bind_abc123"));
        verify(apiClient).sendMessage(eq(BOT_TOKEN), eq("55555"), contains("alice&lt;1&gt;"), any());

        // Normal user tries admin command -> ignored / falls back to user menu, never admin nodes
        when(userMapper.selectOne(any())).thenReturn(alice);
        handler.handleUpdate(BOT_TOKEN, messageUpdate(55555L, "private", 55555L, "/nodes"));
        verify(nodeMapper, never()).selectList(any());

        // Account with 10 tunnels triggers pagination
        List<UserPackageDto.UserTunnelDetailDto> tunnels = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            UserPackageDto.UserTunnelDetailDto t = new UserPackageDto.UserTunnelDetailDto();
            t.setTunnelId(i);
            t.setTunnelName("Tunnel-" + i);
            t.setFlow(50L);
            t.setInFlow(0L);
            t.setOutFlow(0L);
            tunnels.add(t);
        }
        when(userMapper.getUserTunnelDetails(5)).thenReturn(tunnels);

        handler.handleUpdate(BOT_TOKEN, messageUpdate(55555L, "private", 55555L, "/account"));
        ArgumentCaptor<String> acctCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<JSONObject> markupCaptor = ArgumentCaptor.forClass(JSONObject.class);
        verify(apiClient, atLeastOnce()).sendMessage(eq(BOT_TOKEN), eq("55555"), acctCaptor.capture(), markupCaptor.capture());
        String acctText = acctCaptor.getValue();
        assertTrue(acctText.contains("第 1/2 页"));
        assertTrue(acctText.contains("Tunnel-8"));
        assertFalse(acctText.contains("Tunnel-9"));
        assertFalse(acctText.contains("HASHED_PWD_NEVER_SHOW"));
        assertTrue(markupCaptor.getValue().toJSONString().contains("cb:usr:account:2"));

        // Normal user tries /find -> never queries user list for admin search
        clearInvocations(userMapper);
        handler.handleUpdate(BOT_TOKEN, messageUpdate(55555L, "private", 55555L, "/find alice"));
        verify(userMapper, never()).selectList(any());
    }

    @Test
    void adminUsersClickableButtonsPermissionDetailAndFuzzySearch() {
        when(apiClient.getChatMember(BOT_TOKEN, "-100555666", 88888L))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, "administrator"));

        User alice = new User();
        alice.setId(5L);
        alice.setUser("alice_pro");
        alice.setPwd("SECRET_PWD_HASH");
        alice.setRoleId(1);
        alice.setStatus(1);
        alice.setFlow(200L);
        alice.setInFlow(1024L * 1024L * 1024L);
        alice.setOutFlow(0L);
        alice.setNum(12);
        alice.setFlowResetTime(5L);
        alice.setExpTime(0L);

        User bob = new User();
        bob.setId(6L);
        bob.setUser("bob_alice");
        bob.setPwd("BOB_PWD_HASH");
        bob.setRoleId(1);
        bob.setStatus(1);
        bob.setFlow(100L);
        bob.setInFlow(0L);
        bob.setOutFlow(0L);
        bob.setNum(5);
        bob.setFlowResetTime(1L);
        bob.setExpTime(0L);

        when(userMapper.selectList(any())).thenReturn(List.of(alice, bob));
        handler.handleUpdate(BOT_TOKEN, messageUpdate(-100555666L, "supergroup", 88888L, "/users"));

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<JSONObject> markupCaptor = ArgumentCaptor.forClass(JSONObject.class);
        verify(apiClient).sendMessage(eq(BOT_TOKEN), eq("-100555666"), textCaptor.capture(), markupCaptor.capture());
        String usersMsg = textCaptor.getValue();
        String usersMarkup = markupCaptor.getValue().toJSONString();
        assertTrue(usersMsg.contains("alice_pro"));
        assertTrue(usersMsg.contains("bob_alice"));
        assertFalse(usersMsg.contains("SECRET_PWD_HASH"));
        assertTrue(usersMarkup.contains("cb:adm:u:5:p:1:1"));
        assertTrue(usersMarkup.contains("cb:adm:u:6:p:1:1"));

        // Click user button -> view assigned tunnel permissions (with pagination for >6 tunnels)
        when(userMapper.selectById(5L)).thenReturn(alice);
        List<UserPackageDto.UserTunnelDetailDto> tunnels = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            UserPackageDto.UserTunnelDetailDto t = new UserPackageDto.UserTunnelDetailDto();
            t.setTunnelId(i);
            t.setTunnelName("VIP-Tunnel-" + i);
            t.setTunnelFlow(2);
            t.setFlow(80L);
            t.setInFlow(0L);
            t.setOutFlow(0L);
            t.setNum(4);
            t.setSpeed(100);
            t.setSpeedLimitName("100M");
            t.setFlowResetTime(5L);
            t.setExpTime(0L);
            tunnels.add(t);
        }
        when(userMapper.getUserTunnelDetails(5)).thenReturn(tunnels);
        when(userMapper.getUserForwardDetails(5)).thenReturn(List.of());

        handler.handleUpdate(BOT_TOKEN, callbackUpdate(-100555666L, "supergroup", 88888L, 100L, "cb:adm:u:5:p:1:1"));
        ArgumentCaptor<String> detailText = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<JSONObject> detailMarkup = ArgumentCaptor.forClass(JSONObject.class);
        verify(apiClient).editMessageText(eq(BOT_TOKEN), eq("-100555666"), eq(100L), detailText.capture(), detailMarkup.capture());
        String detail = detailText.getValue();
        assertTrue(detail.contains("alice_pro"));
        assertTrue(detail.contains("已分配隧道权限（7）"));
        assertTrue(detail.contains("VIP-Tunnel-6"));
        assertTrue(detail.contains("双向"));
        assertTrue(detail.contains("100M (100 Mbps)"));
        assertFalse(detail.contains("VIP-Tunnel-7"));
        assertFalse(detail.contains("SECRET_PWD_HASH"));
        assertTrue(detailMarkup.getValue().toJSONString().contains("cb:adm:u:5:p:1:2"));
        assertTrue(detailMarkup.getValue().toJSONString().contains("cb:adm:users:1"));

        // /find without keyword -> shows usage hint
        handler.handleUpdate(BOT_TOKEN, messageUpdate(-100555666L, "supergroup", 88888L, "/find"));
        verify(apiClient, times(1)).sendMessage(eq(BOT_TOKEN), eq("-100555666"), contains("/find 用户名关键词"), any());

        // /find with single match -> directly shows user & permission detail
        when(userMapper.selectList(any())).thenReturn(List.of(alice));
        handler.handleUpdate(BOT_TOKEN, messageUpdate(-100555666L, "supergroup", 88888L, "/find pro"));
        verify(apiClient, times(1)).sendMessage(eq(BOT_TOKEN), eq("-100555666"), contains("已分配隧道权限（7）"), any());
    }
}
