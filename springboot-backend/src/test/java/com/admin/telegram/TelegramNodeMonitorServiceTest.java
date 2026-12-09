package com.admin.telegram;

import com.admin.entity.Node;
import com.admin.entity.TelegramConfig;
import com.admin.mapper.NodeMapper;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelegramNodeMonitorServiceTest {

    private TelegramConfigService configService;
    private NodeMapper nodeMapper;
    private TelegramApiClient apiClient;
    private AtomicLong nowMillis;
    private Map<Long, Boolean> onlineFlags;
    private List<Node> allNodes;
    private TelegramNodeMonitorService monitor;
    private TelegramConfig cfg;

    @BeforeEach
    void setUp() {
        configService = mock(TelegramConfigService.class);
        nodeMapper = mock(NodeMapper.class);
        apiClient = mock(TelegramApiClient.class);
        nowMillis = new AtomicLong(1_765_000_000_000L);
        onlineFlags = new ConcurrentHashMap<>();
        allNodes = new ArrayList<>();

        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override
            public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override
            public Instant instant() { return Instant.ofEpochMilli(nowMillis.get()); }
        };

        monitor = new TelegramNodeMonitorService(configService, nodeMapper, apiClient, clock) {
            @Override
            protected boolean isNodeOnline(long nodeId) {
                return Boolean.TRUE.equals(onlineFlags.get(nodeId));
            }
        };

        cfg = new TelegramConfig();
        cfg.setEnabled(true);
        cfg.setNodeAlertEnabled(true);
        cfg.setNodeOfflineMinutes(5);
        cfg.setAdminChatId("123456");
        when(configService.getConfigEntity()).thenReturn(cfg);
        when(configService.decryptBotToken(cfg)).thenReturn("123:token");
        when(configService.resolveAlertChatId(cfg)).thenReturn("123456");
        when(nodeMapper.selectList(null)).thenAnswer(inv -> allNodes);
        when(apiClient.sendMessage(anyString(), anyString(), anyString(), isNull()))
                .thenReturn(TelegramApiClient.TelegramApiResult.success(200, new JSONObject()));
    }

    private Node node(long id, String name, Long lastOnline) {
        Node n = new Node();
        n.setId(id);
        n.setName(name);
        n.setServerIp("10.0.0." + id);
        n.setLastOnlineTime(lastOnline);
        return n;
    }

    @Test
    void respectsStartupGraceNeverSeenAndBriefDisconnect() {
        Node neverSeen = node(1L, "NeverSeen", null);
        Node active = node(2L, "JP-1", nowMillis.get());
        allNodes.addAll(List.of(neverSeen, active));

        onlineFlags.put(2L, true);
        monitor.onNodeOnline(2L);
        monitor.onNodeOffline(2L);
        onlineFlags.put(2L, false);

        // Within 90s startup grace period -> never sends alerts
        nowMillis.addAndGet(60_000L);
        monitor.evaluateNodes();
        verify(apiClient, never()).sendMessage(any(), any(), any(), any());

        // Past startup grace, reconnect within threshold -> no alert
        nowMillis.addAndGet(40_000L);
        onlineFlags.put(2L, true);
        monitor.onNodeOnline(2L);
        monitor.evaluateNodes();
        verify(apiClient, never()).sendMessage(any(), any(), any(), any());
    }

    @Test
    void alertsOnceAfterThresholdDebouncesRecoveryAndCleansUpOnDelete() {
        Node jp = node(10L, "Tokyo-Node", nowMillis.get());
        allNodes.add(jp);

        // Pass startup grace
        nowMillis.addAndGet(100_000L);
        onlineFlags.put(10L, true);
        monitor.onNodeOnline(10L);
        monitor.evaluateNodes();

        // Go offline
        onlineFlags.put(10L, false);
        monitor.onNodeOffline(10L);

        // 4 minutes offline (< 5 min threshold) -> no alert
        nowMillis.addAndGet(4 * 60_000L);
        monitor.evaluateNodes();
        verify(apiClient, never()).sendMessage(any(), any(), any(), any());

        // 5 minutes offline -> 1 offline alert
        nowMillis.addAndGet(60_000L);
        monitor.evaluateNodes();
        verify(apiClient, times(1)).sendMessage(eq("123:token"), eq("123456"), contains("节点长时间离线告警"), isNull());
        verify(apiClient, times(1)).sendMessage(eq("123:token"), eq("123456"), contains("10.0.*.*"), isNull());
        verify(apiClient, never()).sendMessage(any(), any(), contains("10.0.0.10"), any());
        verify(apiClient, never()).sendMessage(any(), any(), contains("(#10)"), any());

        // Still offline at 10 minutes -> still only 1 offline alert
        nowMillis.addAndGet(5 * 60_000L);
        monitor.evaluateNodes();
        verify(apiClient, times(1)).sendMessage(eq("123:token"), eq("123456"), contains("节点长时间离线告警"), isNull());

        // Reconnects briefly then drops within 10s debounce -> no recovery message, no duplicate offline alert
        onlineFlags.put(10L, true);
        monitor.onNodeOnline(10L);
        nowMillis.addAndGet(5_000L);
        onlineFlags.put(10L, false);
        monitor.onNodeOffline(10L);
        monitor.evaluateNodes();
        verify(apiClient, never()).sendMessage(any(), any(), contains("节点恢复上线通知"), any());

        // Reconnects stably for >= 10s -> sends 1 recovery notification with offline duration
        onlineFlags.put(10L, true);
        monitor.onNodeOnline(10L);
        nowMillis.addAndGet(12_000L);
        monitor.evaluateNodes();
        verify(apiClient, times(1)).sendMessage(eq("123:token"), eq("123456"), contains("节点恢复上线通知"), isNull());
        verify(apiClient, times(2)).sendMessage(eq("123:token"), eq("123456"), contains("10.0.*.*"), isNull());
        verify(apiClient, never()).sendMessage(any(), any(), contains("10.0.0.10"), any());
        verify(apiClient, never()).sendMessage(any(), any(), contains("(#10)"), any());

        // Deleting node clears monitor state
        monitor.onNodeDeleted(10L);
        assertNull(monitor.getState(10L));
    }
}
