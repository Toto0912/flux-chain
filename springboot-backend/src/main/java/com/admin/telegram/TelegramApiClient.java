package com.admin.telegram;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class TelegramApiClient {

    private static final String BASE_URL = "https://api.telegram.org";
    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private final HttpClient httpClient;
    private final String baseUrl;

    @Autowired
    public TelegramApiClient() {
        this(HttpClient.newBuilder()
                .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                .build());
    }

    TelegramApiClient(HttpClient httpClient) {
        this(httpClient, BASE_URL);
    }

    TelegramApiClient(HttpClient httpClient, String baseUrl) {
        this.httpClient = httpClient;
        this.baseUrl = baseUrl;
    }

    @Getter
    public static final class TelegramApiResult<T> {
        private final boolean ok;
        private final int httpStatus;
        private final Integer errorCode;
        private final String description;
        private final Integer retryAfterSeconds;
        private final T data;

        private TelegramApiResult(boolean ok, int httpStatus, Integer errorCode,
                                  String description, Integer retryAfterSeconds, T data) {
            this.ok = ok;
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
            this.description = description;
            this.retryAfterSeconds = retryAfterSeconds;
            this.data = data;
        }

        public static <T> TelegramApiResult<T> success(int httpStatus, T data) {
            return new TelegramApiResult<>(true, httpStatus, null, null, null, data);
        }

        public static <T> TelegramApiResult<T> failure(int httpStatus, Integer errorCode,
                                                       String description, Integer retryAfterSeconds) {
            return new TelegramApiResult<>(false, httpStatus, errorCode, description, retryAfterSeconds, null);
        }
    }

    public TelegramApiResult<JSONObject> getMe(String token) {
        TelegramApiResult<Object> res = postJson(token, "getMe", new JSONObject(), DEFAULT_REQUEST_TIMEOUT);
        if (!res.isOk()) {
            return TelegramApiResult.failure(res.getHttpStatus(), res.getErrorCode(),
                    res.getDescription(), res.getRetryAfterSeconds());
        }
        JSONObject obj = res.getData() instanceof JSONObject ? (JSONObject) res.getData() : null;
        return TelegramApiResult.success(res.getHttpStatus(), obj);
    }

    public TelegramApiResult<JSONArray> getUpdates(String token, long offset, int timeoutSeconds) {
        JSONObject body = new JSONObject();
        body.put("offset", offset);
        body.put("timeout", timeoutSeconds);
        body.put("allowed_updates", List.of("message", "callback_query"));
        Duration timeout = Duration.ofSeconds(Math.max(15, timeoutSeconds + 15L));
        TelegramApiResult<Object> res = postJson(token, "getUpdates", body, timeout);
        if (!res.isOk()) {
            return TelegramApiResult.failure(res.getHttpStatus(), res.getErrorCode(),
                    res.getDescription(), res.getRetryAfterSeconds());
        }
        JSONArray arr = res.getData() instanceof JSONArray ? (JSONArray) res.getData() : new JSONArray();
        return TelegramApiResult.success(res.getHttpStatus(), arr);
    }

    public TelegramApiResult<String> getChatMember(String token, String chatId, long userId) {
        JSONObject body = new JSONObject();
        body.put("chat_id", chatId);
        body.put("user_id", userId);
        TelegramApiResult<Object> res = postJson(token, "getChatMember", body, DEFAULT_REQUEST_TIMEOUT);
        if (!res.isOk()) {
            return TelegramApiResult.failure(res.getHttpStatus(), res.getErrorCode(),
                    res.getDescription(), res.getRetryAfterSeconds());
        }
        String status = res.getData() instanceof JSONObject obj ? obj.getString("status") : null;
        return TelegramApiResult.success(res.getHttpStatus(), status);
    }

    public TelegramApiResult<JSONObject> sendMessage(String token, String chatId, String htmlText, JSONObject replyMarkup) {
        JSONObject body = new JSONObject();
        body.put("chat_id", chatId);
        body.put("text", htmlText);
        body.put("parse_mode", "HTML");
        body.put("disable_web_page_preview", true);
        if (replyMarkup != null) {
            body.put("reply_markup", replyMarkup);
        }
        TelegramApiResult<Object> res = postJson(token, "sendMessage", body, DEFAULT_REQUEST_TIMEOUT);
        if (!res.isOk()) {
            return TelegramApiResult.failure(res.getHttpStatus(), res.getErrorCode(),
                    res.getDescription(), res.getRetryAfterSeconds());
        }
        JSONObject obj = res.getData() instanceof JSONObject ? (JSONObject) res.getData() : null;
        return TelegramApiResult.success(res.getHttpStatus(), obj);
    }

    public TelegramApiResult<JSONObject> editMessageText(String token, String chatId, long messageId,
                                                         String htmlText, JSONObject replyMarkup) {
        JSONObject body = new JSONObject();
        body.put("chat_id", chatId);
        body.put("message_id", messageId);
        body.put("text", htmlText);
        body.put("parse_mode", "HTML");
        body.put("disable_web_page_preview", true);
        if (replyMarkup != null) {
            body.put("reply_markup", replyMarkup);
        }
        TelegramApiResult<Object> res = postJson(token, "editMessageText", body, DEFAULT_REQUEST_TIMEOUT);
        if (!res.isOk()) {
            if (Integer.valueOf(400).equals(res.getErrorCode())
                    && res.getDescription() != null
                    && res.getDescription().toLowerCase().contains("message is not modified")) {
                return TelegramApiResult.success(res.getHttpStatus(), null);
            }
            return TelegramApiResult.failure(res.getHttpStatus(), res.getErrorCode(),
                    res.getDescription(), res.getRetryAfterSeconds());
        }
        JSONObject obj = res.getData() instanceof JSONObject ? (JSONObject) res.getData() : null;
        return TelegramApiResult.success(res.getHttpStatus(), obj);
    }

    public TelegramApiResult<Boolean> answerCallbackQuery(String token, String callbackQueryId, String text) {
        JSONObject body = new JSONObject();
        body.put("callback_query_id", callbackQueryId);
        if (text != null && !text.isBlank()) {
            body.put("text", text);
        }
        TelegramApiResult<Object> res = postJson(token, "answerCallbackQuery", body, DEFAULT_REQUEST_TIMEOUT);
        if (!res.isOk()) {
            return TelegramApiResult.failure(res.getHttpStatus(), res.getErrorCode(),
                    res.getDescription(), res.getRetryAfterSeconds());
        }
        return TelegramApiResult.success(res.getHttpStatus(), Boolean.TRUE);
    }

    public TelegramApiResult<Boolean> setMyCommands(String token, List<Map<String, String>> commands) {
        return setMyCommands(token, commands, null);
    }

    public TelegramApiResult<Boolean> setMyCommands(String token,
                                                    List<Map<String, String>> commands,
                                                    Map<String, Object> scope) {
        JSONObject body = new JSONObject();
        body.put("commands", commands);
        if (scope != null && !scope.isEmpty()) {
            body.put("scope", scope);
        }
        TelegramApiResult<Object> res = postJson(token, "setMyCommands", body, DEFAULT_REQUEST_TIMEOUT);
        if (!res.isOk()) {
            return TelegramApiResult.failure(res.getHttpStatus(), res.getErrorCode(),
                    res.getDescription(), res.getRetryAfterSeconds());
        }
        return TelegramApiResult.success(res.getHttpStatus(), Boolean.TRUE);
    }

    public TelegramApiResult<Boolean> deleteMyCommands(String token, Map<String, Object> scope) {
        JSONObject body = new JSONObject();
        if (scope != null && !scope.isEmpty()) {
            body.put("scope", scope);
        }
        TelegramApiResult<Object> res = postJson(token, "deleteMyCommands", body, DEFAULT_REQUEST_TIMEOUT);
        if (!res.isOk()) {
            return TelegramApiResult.failure(res.getHttpStatus(), res.getErrorCode(),
                    res.getDescription(), res.getRetryAfterSeconds());
        }
        return TelegramApiResult.success(res.getHttpStatus(), Boolean.TRUE);
    }

    private TelegramApiResult<Object> postJson(String token, String method, JSONObject payload, Duration timeout) {
        if (token == null || token.isBlank()) {
            return TelegramApiResult.failure(0, null, "Bot Token 未配置", null);
        }
        URI uri = URI.create(baseUrl + "/bot" + token + "/" + method);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toJSONString(), StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int httpStatus = response.statusCode();
            String body = response.body();
            if (body == null || body.isBlank()) {
                return TelegramApiResult.failure(httpStatus, httpStatus, "Telegram API 返回空响应", null);
            }
            JSONObject parsed = JSON.parseObject(body);
            if (parsed == null) {
                return TelegramApiResult.failure(httpStatus, httpStatus, "Telegram API 返回非 JSON 响应", null);
            }
            boolean ok = Boolean.TRUE.equals(parsed.getBoolean("ok"));
            if (ok) {
                return TelegramApiResult.success(httpStatus, parsed.get("result"));
            }
            Integer errorCode = parsed.getInteger("error_code");
            String desc = sanitize(parsed.getString("description"), token);
            Integer retryAfter = null;
            JSONObject params = parsed.getJSONObject("parameters");
            if (params != null) {
                retryAfter = params.getInteger("retry_after");
            }
            log.warn("Telegram API {} 调用失败: httpStatus={}, errorCode={}, desc={}",
                    method, httpStatus, errorCode, desc);
            return TelegramApiResult.failure(httpStatus, errorCode != null ? errorCode : httpStatus, desc, retryAfter);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Telegram API {} 请求被中断", method);
            return TelegramApiResult.failure(0, null, "请求被中断", null);
        } catch (IOException e) {
            log.warn("Telegram API {} 网络异常: {}", method, e.getClass().getSimpleName());
            return TelegramApiResult.failure(0, null, "网络请求失败: " + e.getClass().getSimpleName(), null);
        } catch (Exception e) {
            log.warn("Telegram API {} 解析异常: {}", method, e.getClass().getSimpleName());
            return TelegramApiResult.failure(0, null, "响应解析异常: " + e.getClass().getSimpleName(), null);
        }
    }

    private static String sanitize(String text, String token) {
        if (text == null) {
            return null;
        }
        String cleaned = text;
        if (token != null && !token.isEmpty()) {
            cleaned = cleaned.replace(token, "***");
        }
        return cleaned;
    }
}
