package com.admin.common.utils;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ForwardChainTransportConfigTest {
    private String target(JSONObject service) {
        return service.getJSONObject("forwarder").getJSONArray("nodes").getJSONObject(0).getString("addr");
    }

    @Test
    void standardIngressKeepsBothBusinessProtocolsOnTheSelectedChain() {
        JSONArray services = GostUtil.buildChainForwardServices("fc_1", 28100, "target", 26000, "route-2", null, null);
        assertEquals(2, services.size());
        for (int i = 0; i < services.size(); i++) {
            JSONObject service = services.getJSONObject(i);
            assertEquals("route-2", service.getJSONObject("handler").getString("chain"));
            assertEquals("target:26000", target(service));
        }
    }

    @Test
    void splitIngressSendsOnlyUdpToTheFirstHopAndKeepsTcpProbeChain() {
        JSONArray services = GostUtil.buildChainForwardServices("fc_1", 28100, "target", 26000, "route-2", "hop1", 28203);
        JSONObject tcp = services.getJSONObject(0), udp = services.getJSONObject(1);
        assertEquals("fc_1_tcp", tcp.getString("name"));
        assertEquals("route-2", tcp.getJSONObject("handler").getString("chain"));
        assertEquals("target:26000", target(tcp));
        assertEquals("fc_1_udp", udp.getString("name"));
        assertFalse(udp.getJSONObject("handler").containsKey("chain"));
        assertEquals("udp", udp.getJSONObject("handler").getString("type"));
        assertEquals("hop1:28203", target(udp));
        assertEquals(tcp.getString("addr"), udp.getString("addr"));
    }

    @Test
    void changingSelectedPathChangesUdpNextHopAlongsideTcpRoute() {
        JSONArray oldServices = GostUtil.buildChainForwardServices("fc_1", 28100, "target", 26000, "route-0", "hop1-a", 28200);
        JSONArray newServices = GostUtil.buildChainForwardServices("fc_1", 28100, "target", 26000, "route-3", "hop1-b", 28301);
        assertNotEquals(target(oldServices.getJSONObject(1)), target(newServices.getJSONObject(1)));
        assertEquals("hop1-b:28301", target(newServices.getJSONObject(1)));
        assertEquals("route-3", newServices.getJSONObject(0).getJSONObject("handler").getString("chain"));
        assertEquals(oldServices.getJSONObject(1).getString("name"), newServices.getJSONObject(1).getString("name"));
    }

    @Test
    void rawUdpStageUsesDatagramsWithoutRelayOrEncryptedTransport() {
        JSONObject service = GostUtil.plainUdpStageConfig("fcx_1_suffix_udp", 28200, "hop2", 28400);
        assertEquals("udp", service.getJSONObject("handler").getString("type"));
        assertFalse(service.getJSONObject("handler").containsKey("chain"));
        JSONObject listener = service.getJSONObject("listener");
        assertEquals("udp", listener.getString("type"));
        assertTrue(listener.getJSONObject("metadata").getBooleanValue("keepalive"));
        assertEquals(65535, listener.getJSONObject("metadata").getIntValue("readBufferSize"));
        assertInstanceOf(String.class, listener.getJSONObject("metadata").get("readBufferSize"));
        assertEquals("hop2:28400", target(service));
    }

    @Test
    void udpIngressAndEgressRetainIpv6AddressFormatting() {
        JSONObject terminal = GostUtil.plainUdpStageConfig("fcx_1_exit_udp", 28400, "2001:db8::2", 26000);
        assertEquals("[2001:db8::2]:26000", target(terminal));
        JSONArray ingress = GostUtil.buildChainForwardServices("fc_1", 28100, "target", 26000, "route", "2001:db8::1", 28200);
        assertEquals("[2001:db8::1]:28200", target(ingress.getJSONObject(1)));
    }

    @Test
    void multiTargetIngressUsesSentinelForRelayAndBuildChainForwarderConfiguresHealth() {
        JSONArray ingress = GostUtil.buildChainForwardServices("fc_9", 28100, GostUtil.CHAIN_SENTINEL_TARGET, "route-0", null, null);
        assertEquals(GostUtil.CHAIN_SENTINEL_TARGET, target(ingress.getJSONObject(0)));
        assertEquals(GostUtil.CHAIN_SENTINEL_TARGET, target(ingress.getJSONObject(1)));

        JSONObject tcpHealth = GostUtil.buildChainTargetHealth("tls", "tcp", null, 15000, 2500, 2200, true, null);
        assertNotNull(tcpHealth);
        assertTrue(tcpHealth.getBooleanValue("tcp"));
        assertEquals("off", tcpHealth.getString("udpMode"));
        assertEquals(3, tcpHealth.getIntValue("timeoutSeconds"));
        assertEquals(2500, tcpHealth.getIntValue("timeoutMs"));
        assertEquals(2200, tcpHealth.getIntValue("switchThresholdMs"));

        JSONObject forwarder = GostUtil.buildChainForwarder(java.util.List.of("1.1.1.1:80", "[2001:db8::1]:443"), "latency", tcpHealth);
        assertEquals(2, forwarder.getJSONArray("nodes").size());
        assertEquals("fifo", forwarder.getJSONObject("selector").getString("strategy"));
        assertEquals(1, forwarder.getJSONArray("nodes").getJSONObject(0).getJSONObject("matcher").getIntValue("priority"));
        assertNull(forwarder.getJSONObject("targetHealth"));

        assertNull(GostUtil.buildChainTargetHealth("udp", "udp_stun", 19302, 30000, 3000, 1000, true, null));
        assertNull(GostUtil.buildChainTargetHealth("udp", "udp_echo", 19302, 30000, 3000, 1000, true, "k"));

        JSONObject udpHealth = GostUtil.buildChainTargetHealth("udp", "udp_echo", 29302, 30000, 3000, 1000, false, "abc");
        assertNotNull(udpHealth);
        assertFalse(udpHealth.getBooleanValue("tcp"));
        assertEquals("echo_fixed", udpHealth.getString("udpMode"));
        assertEquals(29302, udpHealth.getIntValue("udpEchoPort"));
        assertEquals("abc", udpHealth.getString("udpEchoKey"));
    }
}
