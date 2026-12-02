package com.admin.service.impl;

import com.admin.common.dto.ForwardChainProbeStatus;
import com.admin.entity.ForwardChain;
import com.admin.mapper.ForwardChainMapper;
import com.alibaba.fastjson2.JSONArray;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ForwardChainProbeGenerationTest {
    private ForwardChain chain(String protocol, String ports) {
        ForwardChain chain = new ForwardChain();
        chain.setId(1L);
        chain.setStatus(1);
        chain.setProtocol(protocol);
        chain.setInNodeId(1L);
        chain.setInPort(28100);
        chain.setTargetHost("target");
        chain.setTargetPort(26000);
        chain.setHopsJson("[{\"nodeIds\":[2]}]");
        chain.setEndpointPortsJson(ports);
        return chain;
    }

    private void staleProbeDoesNotWrite(ForwardChain snapshot, ForwardChain current) {
        ForwardChainServiceImpl service = new ForwardChainServiceImpl();
        ForwardChainMapper mapper = mock(ForwardChainMapper.class);
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        when(mapper.selectById(any())).thenReturn(current);
        ForwardChainProbeStatus result = ReflectionTestUtils.invokeMethod(service, "applyProbeResults", snapshot, new JSONArray(), java.util.List.of(), null, false);
        assertEquals(ForwardChainProbeStatus.State.CANCELLED, result.state());
        verify(mapper, never()).update(any(), any());
    }

    @Test void protocolSwitchCannotApplyOldProbePaths() {
        staleProbeDoesNotWrite(chain("tcp", "{\"2\":28200}"), chain("udp", "{\"2\":28200}"));
    }

    @Test void redeploymentWithDifferentPortsRejectsInFlightProbes() {
        staleProbeDoesNotWrite(chain("udp", "{\"2\":28200}"), chain("udp", "{\"2\":28201}"));
    }

    @Test void changedTargetRejectsInFlightProbes() {
        ForwardChain current = chain("udp", "{\"2\":28200}");
        current.setTargetHost("different-target");
        staleProbeDoesNotWrite(chain("udp", "{\"2\":28200}"), current);
    }

    @Test void changingFromStunToEchoRejectsInFlightProbes() {
        ForwardChain stun = chain("udp", "{\"2\":28200}");
        stun.setProbeMode("udp_stun");
        ForwardChain echo = chain("udp", "{\"2\":28200}");
        echo.setProbeMode("udp_echo");
        staleProbeDoesNotWrite(stun, echo);
    }

    @Test void changingUdpEchoPortRejectsInFlightProbes() {
        ForwardChain defaultPort = chain("udp", "{\"2\":28200}");
        defaultPort.setProbeMode("udp_echo");
        defaultPort.setUdpEchoPort(19302);
        ForwardChain customPort = chain("udp", "{\"2\":28200}");
        customPort.setProbeMode("udp_echo");
        customPort.setUdpEchoPort(29302);
        staleProbeDoesNotWrite(defaultPort, customPort);
    }

    @Test void pausedChainRejectsInFlightProbes() {
        ForwardChain current = chain("udp", "{\"2\":28200}");
        current.setStatus(0);
        staleProbeDoesNotWrite(chain("udp", "{\"2\":28200}"), current);
    }

    @Test void resumedChainRejectsTheProbeThatStartedBeforeItsStatusChanged() {
        ForwardChain snapshot = chain("udp", "{\"2\":28200}");
        snapshot.setUpdatedTime(1000L);
        ForwardChain resumed = chain("udp", "{\"2\":28200}");
        resumed.setUpdatedTime(2000L);
        staleProbeDoesNotWrite(snapshot, resumed);
    }

    @Test void sameDeploymentAllowsUpdatedStatisticsAndSelection() {
        ForwardChain snapshot = chain("udp", "{\"2\":28200}");
        ForwardChain current = chain("udp", "{\"2\":28200}");
        current.setInFlow(65536L);
        current.setSelectedPathIndex(3);
        assertTrue((Boolean) ReflectionTestUtils.invokeMethod(new ForwardChainServiceImpl(), "sameDeployment", snapshot, current));
    }

    @Test void changedRemoteAddrOrStrategyRejectsInFlightProbes() {
        ForwardChain snapshot = chain("tls", "{\"2\":28200}");
        snapshot.setRemoteAddr("10.0.0.1:80,10.0.0.2:80");
        snapshot.setStrategy("fifo");

        ForwardChain changedTargets = chain("tls", "{\"2\":28200}");
        changedTargets.setRemoteAddr("10.0.0.1:80,10.0.0.3:80");
        changedTargets.setStrategy("fifo");
        staleProbeDoesNotWrite(snapshot, changedTargets);

        ForwardChain changedStrategy = chain("tls", "{\"2\":28200}");
        changedStrategy.setRemoteAddr("10.0.0.1:80,10.0.0.2:80");
        changedStrategy.setStrategy("latency");
        staleProbeDoesNotWrite(snapshot, changedStrategy);
    }
}
