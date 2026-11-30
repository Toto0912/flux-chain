package com.admin.common.utils;

import com.admin.entity.User;
import com.admin.service.NodeService;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class WebSocketMonitorIsolationTest {
    private WebSocketSession session(Map<String,Object> attributes) {
        WebSocketSession s=mock(WebSocketSession.class);
        when(s.getAttributes()).thenReturn(new HashMap<>(attributes));
        when(s.getId()).thenReturn(UUID.randomUUID().toString());
        when(s.isOpen()).thenReturn(true);
        return s;
    }
    @Test void blockedMonitorDoesNotDelayAnotherMonitorAndRevocationStopsDelivery() throws Exception {
        var handler=new WebSocketServer();
        handler.nodeService=mock(NodeService.class);
        when(handler.nodeService.update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(true);
        handler.accounts=mock(AccountAccess.class);
        User admin=new User();admin.setRoleId(0);
        var revoked=new AtomicBoolean();
        when(handler.accounts.authenticate(anyString())).thenAnswer(call->revoked.get()?null:admin);
        var slow=session(Map.of("type","0","monitorToken","slow"));
        var fast=session(Map.of("type","0","monitorToken","fast"));
        var nodeA=session(Map.of("type","1","id",18001L,"nodeSecret","a"));
        var nodeB=session(Map.of("type","1","id",18002L,"nodeSecret","b"));
        var release=new CountDownLatch(1); var started=new CountDownLatch(1);
        List<String> received=new CopyOnWriteArrayList<>();
        doAnswer(call->{started.countDown();release.await(5,TimeUnit.SECONDS);return null;}).when(slow).sendMessage(any());
        doAnswer(call->{received.add(((TextMessage)call.getArgument(0)).getPayload());return null;}).when(fast).sendMessage(any());
        try {
            handler.afterConnectionEstablished(slow);handler.afterConnectionEstablished(fast);
            handler.afterConnectionEstablished(nodeA);
            assertTrue(started.await(2,TimeUnit.SECONDS));
            handler.afterConnectionEstablished(nodeB);
            for(int sample=0;sample<=25;sample++)
                ReflectionTestUtils.invokeMethod(handler,"broadcast",18001L,"info","sample-"+sample,nodeA);
            for(int i=0;i<100 && received.stream().noneMatch(e->e.contains("sample-25"));i++)Thread.sleep(10);
            assertTrue(received.stream().anyMatch(e->e.contains("18002")));
            assertTrue(received.stream().anyMatch(e->e.contains("sample-25")));
            int before=received.size();revoked.set(true);
            ReflectionTestUtils.invokeMethod(handler,"broadcast",18002L,"info","revoked",nodeB);
            verify(fast,timeout(2000)).close();
            assertEquals(before,received.size());
        } finally {
            release.countDown();
            when(handler.nodeService.update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class)))
                .thenThrow(new IllegalStateException("fixture update failed")).thenReturn(true);
            handler.stopMonitors();
            verify(nodeA,atLeastOnce()).close();verify(nodeB,atLeastOnce()).close();
            var senders=(ExecutorService)ReflectionTestUtils.getField(handler,"senders");
            assertTrue(senders.awaitTermination(2,TimeUnit.SECONDS));
            assertFalse(WebSocketServer.online(18001));assertFalse(WebSocketServer.online(18002));
            for(var session:List.of(slow,fast,nodeA,nodeB))handler.afterConnectionClosed(session,CloseStatus.NORMAL);
        }
    }
}
