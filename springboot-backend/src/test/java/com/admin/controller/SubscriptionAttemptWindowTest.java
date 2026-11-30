package com.admin.controller;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

class SubscriptionAttemptWindowTest {
    @Test void reservationsAreAtomicAndLiveWindowsSurviveCapacity() throws Exception {
        var window = new OpenApiController.AttemptWindow(10);
        var pool = Executors.newFixedThreadPool(12);
        var hits = new AtomicInteger();
        var done = new CountDownLatch(64);
        try {
            for(int i=0;i<64;i++) pool.execute(()->{if(window.reserve("busy")>=0)hits.incrementAndGet();done.countDown();});
            assertTrue(done.await(3, TimeUnit.SECONDS));
            assertEquals(10,hits.get());
            for(int i=0;i<8200;i++) window.reserve("seed-"+i);
            assertEquals(-1,window.reserve("busy"));
            long slot=window.reserve("other-user");
            assertTrue(slot>=0);
            window.refund("other-user",slot);
            assertTrue(window.reserve("other-user")>=0);
        } finally {pool.shutdownNow();}
    }

    @Test void malformedMappedAddressesAreRejectedAndHeaderNamesFallBack(){
        assertThrows(com.admin.common.exception.ForwardValidationException.class,()->
            com.admin.common.utils.ForwardDestination.normalize("[::ffff:192.0.002.1]:80"));
        assertEquals("[::ffff:192.0.2.1]:80",com.admin.common.utils.ForwardDestination.normalize("[::ffff:192.0.2.1]:00080"));
        var controller=new OpenApiController();
        ReflectionTestUtils.setField(controller,"proxyHost","127.0.0.1");
        var request=new MockHttpServletRequest();request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Real-IP","dead.beef");
        assertEquals("127.0.0.1",ReflectionTestUtils.invokeMethod(controller,"source",request));
    }

    @Test void negativeClockAndLateRefundAreIndependent(){
        var now=new java.util.concurrent.atomic.AtomicLong(-5);
        var window=new OpenApiController.AttemptWindow(1,now::get);
        long old=window.reserve("account");
        assertTrue(old>=0);
        now.set(1);assertEquals(-1,window.reserve("account"));
        now.addAndGet(60_000_000_000L);
        long current=window.reserve("account");assertNotEquals(old,current);
        window.refund("account",old);assertEquals(-1,window.reserve("account"));
        window.refund("account",current);assertEquals(current,window.reserve("account"));
    }

    @Test void clientAddressIsAcceptedOnlyFromConfiguredPeer(){
        var controller=new OpenApiController();
        ReflectionTestUtils.setField(controller,"proxyHost","127.0.0.1");
        var request=new MockHttpServletRequest();
        request.addHeader("X-Real-IP","192.0.2.15");
        request.setRemoteAddr("192.0.2.10");
        assertEquals("192.0.2.10",ReflectionTestUtils.invokeMethod(controller,"source",request));
        request.setRemoteAddr("127.0.0.1");
        assertEquals("192.0.2.15",ReflectionTestUtils.invokeMethod(controller,"source",request));
    }
}
