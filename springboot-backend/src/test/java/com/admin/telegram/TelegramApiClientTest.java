package com.admin.telegram;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TelegramApiClientTest {

    private static final String SECRET_TOKEN = "123456789" + ":" + "TEST_" + "b".repeat(26);

    private HttpClient httpClient;
    private TelegramApiClient client;
    private Logger logger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        httpClient = mock(HttpClient.class);
        client = new TelegramApiClient(httpClient);
        logger = (Logger) LoggerFactory.getLogger(TelegramApiClient.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        logger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logAppender);
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> mockResponse(int status, String body) {
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(status);
        when(resp.body()).thenReturn(body);
        return resp;
    }

    @Test
    void usesOfficialTelegramHostAndParsesSuccess() throws Exception {
        HttpResponse<String> resp = mockResponse(200,
                "{\"ok\":true,\"result\":{\"id\":123456789,\"is_bot\":true,\"username\":\"FluxChainBot\"}}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(resp);

        TelegramApiClient.TelegramApiResult<JSONObject> result = client.getMe(SECRET_TOKEN);
        assertTrue(result.isOk());
        assertEquals("FluxChainBot", result.getData().getString("username"));

        ArgumentCaptor<HttpRequest> reqCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(reqCaptor.capture(), any());
        assertEquals("https://api.telegram.org/bot" + SECRET_TOKEN + "/getMe", reqCaptor.getValue().uri().toString());
    }

    @Test
    void handles409ConflictAnd429RetryAfterWithoutLeakingTokenInLogsOrDescriptions() throws Exception {
        HttpResponse<String> resp409 = mockResponse(409,
                "{\"ok\":false,\"error_code\":409,\"description\":\"Conflict for " + SECRET_TOKEN + "\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(resp409);

        TelegramApiClient.TelegramApiResult<?> res409 = client.getUpdates(SECRET_TOKEN, 0, 25);
        assertFalse(res409.isOk());
        assertEquals(409, res409.getErrorCode());
        assertFalse(res409.getDescription().contains(SECRET_TOKEN));

        HttpResponse<String> resp429 = mockResponse(429,
                "{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests\",\"parameters\":{\"retry_after\":17}}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(resp429);

        TelegramApiClient.TelegramApiResult<?> res429 = client.getUpdates(SECRET_TOKEN, 0, 25);
        assertFalse(res429.isOk());
        assertEquals(429, res429.getErrorCode());
        assertEquals(17, res429.getRetryAfterSeconds());

        for (ILoggingEvent event : logAppender.list) {
            assertFalse(event.getFormattedMessage().contains(SECRET_TOKEN));
        }
    }

    @Test
    void handlesIOExceptionWithoutLeakingToken() throws Exception {
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new IOException("Connection reset to " + SECRET_TOKEN));

        TelegramApiClient.TelegramApiResult<?> res = client.sendMessage(SECRET_TOKEN, "123456", "hi", null);
        assertFalse(res.isOk());
        assertFalse(res.getDescription().contains(SECRET_TOKEN));
        for (ILoggingEvent event : logAppender.list) {
            assertFalse(event.getFormattedMessage().contains(SECRET_TOKEN));
        }
    }

    @Test
    void sendsScopedSetMyCommandsAndDeleteMyCommands() throws Exception {
        HttpResponse<String> okResp = mockResponse(200, "{\"ok\":true,\"result\":true}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(okResp);

        TelegramApiClient.TelegramApiResult<Boolean> setRes = client.setMyCommands(
                SECRET_TOKEN,
                List.of(Map.of("command", "menu", "description", "打开菜单")),
                Map.of("type", "all_private_chats")
        );
        assertTrue(setRes.isOk());

        TelegramApiClient.TelegramApiResult<Boolean> delRes = client.deleteMyCommands(
                SECRET_TOKEN,
                Map.of("type", "default")
        );
        assertTrue(delRes.isOk());

        ArgumentCaptor<HttpRequest> reqCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient, times(2)).send(reqCaptor.capture(), any());
        assertEquals("https://api.telegram.org/bot" + SECRET_TOKEN + "/setMyCommands",
                reqCaptor.getAllValues().get(0).uri().toString());
        assertEquals("https://api.telegram.org/bot" + SECRET_TOKEN + "/deleteMyCommands",
                reqCaptor.getAllValues().get(1).uri().toString());
    }
}
