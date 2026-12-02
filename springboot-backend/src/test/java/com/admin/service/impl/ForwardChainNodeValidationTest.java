package com.admin.service.impl;

import com.admin.common.dto.ForwardChainDto;
import com.admin.common.lang.R;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.ForwardChain;
import com.admin.entity.Node;
import com.admin.mapper.ForwardChainMapper;
import com.admin.service.NodePortUsageService;
import com.admin.service.NodeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketSession;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ForwardChainNodeValidationTest {
    private ForwardChainServiceImpl service;
    private ForwardChainMapper mapper;
    private NodeService nodes;
    private NodePortUsageService portUsage;

    @BeforeEach
    void setUp() {
        service = new ForwardChainServiceImpl();
        mapper = mock(ForwardChainMapper.class);
        nodes = mock(NodeService.class);
        portUsage = mock(NodePortUsageService.class);
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        ReflectionTestUtils.setField(service, "nodeService", nodes);
        ReflectionTestUtils.setField(service, "portUsageService", portUsage);
        when(mapper.selectList(any())).thenReturn(Collections.emptyList());
        when(portUsage.collectUsedPorts(any(), any())).thenReturn(Collections.emptyMap());
        Node node = new Node();
        node.setStatus(1);
        node.setServerIp("127.0.0.1");
        node.setPortSta(28000);
        node.setPortEnd(29000);
        when(nodes.getById(any())).thenReturn(node);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, WebSocketSession> nodeSessions() {
        return (Map<Long, WebSocketSession>) ReflectionTestUtils.getField(WebSocketServer.class, "nodeSessions");
    }

    private void registerNodeSession(long nodeId, boolean chainMultiTarget) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getAttributes()).thenReturn(new HashMap<>(Map.of("chainMultiTarget", chainMultiTarget)));
        nodeSessions().put(nodeId, session);
    }

    @AfterEach
    void tearDown() {
        nodeSessions().remove(3L);
    }

    @Test
    void rejectsRepeatedCandidatesAcrossHopsBeforeCreatingAnything() {
        R result = service.createChain(dto(new long[]{2, 3}, new long[]{3, 4}), 1L);
        assertTrue(result.getMsg().contains("不同跳"));
        assertNotEquals(0, result.getCode());
        verify(mapper, never()).insert(any());
    }

    @Test
    void rejectsNonAdjacentRepeatedCandidates() {
        R result = service.createChain(dto(new long[]{2}, new long[]{3}, new long[]{2, 4}), 1L);
        assertNotEquals(0, result.getCode());
        assertTrue(result.getMsg().contains("不同跳"));
    }

    @Test
    void rejectsRepeatedCandidatesWithinOneHop() {
        R result = service.createChain(dto(new long[]{2, 2}), 1L);
        assertNotEquals(0, result.getCode());
        assertTrue(result.getMsg().contains("同一跳"));
    }

    @Test
    void rejectsEntryAsCandidate() {
        R result = service.createChain(dto(new long[]{1, 2}), 1L);
        assertNotEquals(0, result.getCode());
        assertTrue(result.getMsg().contains("入口节点"));
    }

    @Test
    void invalidUpdateLeavesSavedChainUntouched() {
        ForwardChain existing = new ForwardChain();
        existing.setId(7L);
        when(mapper.selectById(7L)).thenReturn(existing);
        ForwardChainDto dto = dto(new long[]{2}, new long[]{2, 3});
        dto.setId(7L);
        assertNotEquals(0, service.updateChain(dto).getCode());
        verify(mapper, never()).updateById(any());
    }

    @Test
    void allowsUniqueCandidates() {
        assertNull(ReflectionTestUtils.invokeMethod(service, "validate", dto(new long[]{2, 3}, new long[]{4, 5}), null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tls", "quic", "tcp", "udp"})
    void acceptsSupportedLinkProtocols(String protocol) {
        ForwardChainDto input = dto(new long[]{2, 3}, new long[]{4, 5});
        input.setProtocol(protocol);
        assertNull(ReflectionTestUtils.invokeMethod(service, "validate", input, null));
    }

    @Test
    void rejectsUnimplementedLinkProtocols() {
        ForwardChainDto input = dto(new long[]{2});
        input.setProtocol("dtls");
        assertNotNull(ReflectionTestUtils.invokeMethod(service, "validate", input, null));
        verify(mapper, never()).insert(any());
    }

    @Test
    void otherChainsCanReuseTheSameNodes() {
        when(portUsage.collectUsedPorts(any(), any())).thenReturn(Map.of(1L, Set.of(28101)));
        assertNull(ReflectionTestUtils.invokeMethod(service, "validate", dto(new long[]{2, 3}), null));
    }

    @Test
    void normalizesMultilineTargetsAndEnforcesCapAndUniqueness() {
        ForwardChainDto input = dto(new long[]{2}, new long[]{3});
        input.setTargetHost(null);
        input.setTargetPort(null);
        input.setRemoteAddr("10.0.0.1:0080\n\n[2001:db8::1]:443");
        input.setStrategy("round");
        registerNodeSession(3L, true);
        assertNull(ReflectionTestUtils.invokeMethod(service, "validate", input, null));
        assertEquals("10.0.0.1:80,[2001:db8::1]:443", input.getRemoteAddr());
        assertEquals("10.0.0.1", input.getTargetHost());
        assertEquals(80, input.getTargetPort());
        assertEquals("round", input.getStrategy());

        ForwardChainDto dup = dto(new long[]{2}, new long[]{3});
        dup.setRemoteAddr("10.0.0.1:80\n10.0.0.1:080");
        assertTrue(String.valueOf((Object) ReflectionTestUtils.invokeMethod(service, "validate", dup, null)).contains("重复"));

        ForwardChainDto tooMany = dto(new long[]{2}, new long[]{3});
        tooMany.setRemoteAddr(IntStream.range(1, 6).mapToObj(i -> "10.0.0." + i + ":80").collect(Collectors.joining("\n")));
        assertTrue(String.valueOf((Object) ReflectionTestUtils.invokeMethod(service, "validate", tooMany, null)).contains("4"));
    }

    @Test
    void validatesStrategiesAndMultiTargetCapabilities() {
        ForwardChainDto hashDto = dto(new long[]{2}, new long[]{3});
        hashDto.setRemoteAddr("10.0.0.1:80\n10.0.0.2:80");
        hashDto.setStrategy("hash");
        assertTrue(String.valueOf((Object) ReflectionTestUtils.invokeMethod(service, "validate", hashDto, null)).contains("负载策略"));

        ForwardChainDto stunLatency = dto(new long[]{2}, new long[]{3});
        stunLatency.setProtocol("udp");
        stunLatency.setProbeMode("udp_stun");
        stunLatency.setRemoteAddr("10.0.0.1:80\n10.0.0.2:80");
        stunLatency.setStrategy("latency");
        assertTrue(String.valueOf((Object) ReflectionTestUtils.invokeMethod(service, "validate", stunLatency, null)).contains("UDP STUN"));

        ForwardChainDto unupgradedExit = dto(new long[]{2}, new long[]{3});
        unupgradedExit.setRemoteAddr("10.0.0.1:80\n10.0.0.2:80");
        unupgradedExit.setStrategy("fifo");
        registerNodeSession(3L, false);
        String msg = ReflectionTestUtils.invokeMethod(service, "validate", unupgradedExit, null);
        assertNotNull(msg);
        assertTrue(msg.contains("多目标转发链"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"udp_stun", "udp_echo"})
    void quicUdpProbesRequireCapableEntryAndExitButNoExtraRelayPort(String mode) {
        ForwardChainDto input = dto(new long[]{2}, new long[]{3});
        input.setProtocol("quic");
        input.setProbeMode(mode);
        try {
            registerNodeSession(1L, true);
            registerNodeSession(3L, true);
            String msg = ReflectionTestUtils.invokeMethod(service, "validate", input, null);
            assertTrue(msg.contains("更新入口"));
            nodeSessions().get(1L).getAttributes().put("quicUdpProbe", true);
            msg = ReflectionTestUtils.invokeMethod(service, "validate", input, null);
            assertTrue(msg.contains("更新出口"));
            nodeSessions().get(3L).getAttributes().put("quicUdpProbe", true);
            Node relay = new Node();
            relay.setStatus(1);
            relay.setServerIp("relay");
            relay.setPortSta(28200);
            relay.setPortEnd(28200);
            when(nodes.getById(2L)).thenReturn(relay);
            msg = ReflectionTestUtils.invokeMethod(service, "validate", input, null);
            assertNull(msg);
        } finally {
            nodeSessions().remove(1L);
        }
    }

    @Test
    void rejectsEntryPortSelfLoopAgainstMultiTarget() {
        Node entry = new Node();
        entry.setId(1L);
        entry.setStatus(1);
        entry.setServerIp("198.51.100.10");
        entry.setPortSta(28000);
        entry.setPortEnd(29000);
        when(nodes.getById(1L)).thenReturn(entry);

        ForwardChainDto loopDto = dto(new long[]{2}, new long[]{3});
        loopDto.setInPort(28100);
        loopDto.setRemoteAddr("10.0.0.1:80\n198.51.100.10:28100");
        registerNodeSession(3L, true);
        String msg = ReflectionTestUtils.invokeMethod(service, "validate", loopDto, null);
        assertNotNull(msg);
        assertTrue(msg.contains("循环转发"));
    }

    private ForwardChainDto dto(long[]... hops) {
        ForwardChainDto dto = new ForwardChainDto();
        dto.setName("节点去重测试");
        dto.setInNodeId(1L);
        dto.setInPort(28100);
        dto.setTargetHost("127.0.0.1");
        dto.setTargetPort(28777);
        dto.setHops(Arrays.stream(hops).map(ids -> {
            ForwardChainDto.Hop hop = new ForwardChainDto.Hop();
            hop.setNodeIds(Arrays.stream(ids).boxed().toList());
            return hop;
        }).toList());
        return dto;
    }
    @Test
    void legacyRenameCannotDiscardMultipleTargets() {
        ForwardChain old = new ForwardChain();
        old.setId(81L);
        old.setRemoteAddr("alpha.example:80,beta.example:80");
        old.setStrategy("round");
        when(mapper.selectById(81L)).thenReturn(old);
        var form = dto(new long[]{3});
        form.setId(81L);
        form.setRemoteAddr(null);
        assertTrue(service.updateChain(form).getMsg().contains("完整目标地址"));
        assertEquals("round", old.getStrategy());
        verifyNoInteractions(portUsage);
        form.setRemoteAddr("alpha.example.:80");
        assertNull(ReflectionTestUtils.invokeMethod(service, "validate", form, 81L));
        assertEquals("alpha.example.", form.getTargetHost());
        assertEquals("fifo", form.getStrategy());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"tls", "tcp", "udp", "quic"})
    void capacityExcludesOnlyLocalTargetPortsBeforeEdit(String protocol) {
        Node exit = new Node();
        exit.setId(3L);
        exit.setStatus(1);
        exit.setServerIp("192.0.2.13");
        exit.setPortSta(28050);
        exit.setPortEnd(28050);
        when(nodes.getById(3L)).thenReturn(exit);
        ForwardChain old = new ForwardChain();
        old.setId(81L);
        when(mapper.selectById(81L)).thenReturn(old);
        var form = dto(new long[]{3});
        form.setId(81L);
        form.setProtocol(protocol);
        form.setProbeMode("tcp");
        form.setRemoteAddr("192.0.2.13:28050");
        assertTrue(service.updateChain(form).getMsg().contains("端口不足"));
        form.setRemoteAddr("192.0.2.14:28050");
        assertNull(ReflectionTestUtils.invokeMethod(service, "validate", form, 81L));
    }

    @Test
    void equivalentTargetsShareIdentityWithoutChangingDialNames() {
        var targets = new ForwardChain();
        targets.setRemoteAddr("EXAMPLE.test.:80,example.test.:080,example.test.:81,[2001:db8::1]:80,[2001:0db8::1]:80");
        var distinct = com.admin.common.utils.ForwardChainTargets.effectiveTargets(targets);
        assertEquals(java.util.List.of("EXAMPLE.test.:80", "example.test.:81", "[2001:db8::1]:80"), distinct);
        assertEquals(java.util.List.of("EXAMPLE.test.", "2001:db8::1"), com.admin.common.utils.ForwardChainTargets.distinctHosts(distinct));
        for (String raw : java.util.List.of("TEST.:80,test.:080", "[2001:db8::1]:80,[2001:0db8::1]:80", "example..:80", "a..b:80")) {
            assertThrows(com.admin.common.exception.ForwardValidationException.class,
                    () -> com.admin.common.utils.ForwardChainTargets.normalizeTargets(raw, null, null));
        }
    }
}
