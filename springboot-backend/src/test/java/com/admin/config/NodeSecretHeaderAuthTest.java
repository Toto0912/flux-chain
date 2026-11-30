package com.admin.config;

import com.admin.controller.FlowController;
import com.admin.entity.Node;
import com.admin.service.NodeService;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketHandler;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NodeSecretHeaderAuthTest {

    @Test
    void webSocketHandshakeAcceptsHeaderAndLegacyQueryAndRejectsMissingSecret() throws Exception {
        WebSocketInterceptor interceptor = new WebSocketInterceptor();
        NodeService nodeService = mock(NodeService.class);
        ReflectionTestUtils.setField(interceptor, "nodeService", nodeService);

        Node node = new Node();
        node.setId(42L);
        when(nodeService.getOne(any())).thenReturn(node);

        MockHttpServletRequest headerReq = new MockHttpServletRequest();
        headerReq.setParameter("type", "1");
        headerReq.setParameter("version", "1.1.6");
        headerReq.addHeader("X-Node-Secret", "header-secret");
        Map<String, Object> headerAttrs = new HashMap<>();
        assertTrue(interceptor.beforeHandshake(new ServletServerHttpRequest(headerReq), null, mock(WebSocketHandler.class), headerAttrs));
        assertEquals("header-secret", headerAttrs.get("nodeSecret"));
        assertEquals(42L, headerAttrs.get("id"));

        MockHttpServletRequest queryReq = new MockHttpServletRequest();
        queryReq.setParameter("type", "1");
        queryReq.setParameter("secret", "query-secret");
        Map<String, Object> queryAttrs = new HashMap<>();
        assertTrue(interceptor.beforeHandshake(new ServletServerHttpRequest(queryReq), null, mock(WebSocketHandler.class), queryAttrs));
        assertEquals("query-secret", queryAttrs.get("nodeSecret"));

        MockHttpServletRequest missingReq = new MockHttpServletRequest();
        missingReq.setParameter("type", "1");
        assertFalse(interceptor.beforeHandshake(new ServletServerHttpRequest(missingReq), null, mock(WebSocketHandler.class), new HashMap<>()));
    }

    @Test
    void onlyKnownRolledBackTransactionsCanBeRetried() {
        FlowController controller = new FlowController();
        var template = mock(org.springframework.transaction.support.TransactionTemplate.class);
        ReflectionTestUtils.setField(controller, "transactions", template);
        var deadlock = new org.springframework.dao.CannotAcquireLockException("fixture",
                new java.sql.SQLException("fixture","40001",1213));
        when(template.execute(any())).thenThrow(deadlock);
        var response=controller.uploadFlowData("{}",null,"fixture");
        assertEquals(409,response.getStatusCodeValue());
        assertEquals("rolled-back",response.getHeaders().getFirst("X-FluxChain-Accounting"));
        verify(template,times(2)).execute(any());
        reset(template);
        when(template.execute(any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("connection lost"));
        assertThrows(org.springframework.dao.DataAccessResourceFailureException.class,()->controller.uploadFlowData("{}",null,"fixture"));
        verify(template,times(1)).execute(any());
    }

    @Test
    void flowControllerAcceptsHeaderSecretAndLegacyQuerySecret() {
        FlowController controller = new FlowController();
        org.springframework.transaction.PlatformTransactionManager manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        ReflectionTestUtils.setField(controller, "transactions", new org.springframework.transaction.support.TransactionTemplate(manager));
        NodeService nodeService = mock(NodeService.class);
        ReflectionTestUtils.setField(controller, "nodeService", nodeService);

        Node node = new Node();
        node.setId(42L);
        when(nodeService.getOne(any())).thenReturn(node);
        String payload = "{\"n\":\"web_api\",\"u\":0,\"d\":0}";
        assertEquals("ok", controller.uploadFlowData(payload, null, "header-secret").getBody());
        assertEquals("ok", controller.uploadFlowData(payload, "query-secret", null).getBody());
        assertEquals(401, controller.uploadFlowData(payload, null, null).getStatusCodeValue());
        assertEquals(401, controller.config("{}", null, null).getStatusCodeValue());
        when(nodeService.getOne(any())).thenReturn(null);
        assertEquals(401, controller.uploadFlowData(payload, null, "obsolete").getStatusCodeValue());
    }
}
