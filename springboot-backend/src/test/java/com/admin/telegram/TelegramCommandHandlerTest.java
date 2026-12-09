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
        assertFalse(text.contains("TOP_SECRET_NODE_KEY"));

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
        assertTrue(msgCaptor.getValue().contains("Chain&lt;Alpha&gt;"));
        assertTrue(msgCaptor.getValue().contains("1.1.1.1:443 (+1)"));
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
    }
}
