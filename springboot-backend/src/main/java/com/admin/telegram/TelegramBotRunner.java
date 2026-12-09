package com.admin.telegram;

import com.admin.entity.TelegramConfig;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
@Component
public class TelegramBotRunner {

    private static final int POLL_TIMEOUT_SECONDS = 25;
    private static final long[] BACKOFF_SECONDS = {2L, 5L, 10L, 30L};

    static final List<Map<String, String>> USER_COMMANDS = List.of(
            Map.of("command", "menu", "description", "打开只读查询菜单"),
            Map.of("command", "account", "description", "查询个人账号与授权隧道"),
            Map.of("command", "forwards", "description", "查询我的转发规则")
    );

    static final List<Map<String, String>> ADMIN_COMMANDS = List.of(
            Map.of("command", "menu", "description", "打开管理员只读控制台"),
            Map.of("command", "nodes", "description", "查看节点状态"),
            Map.of("command", "chains", "description", "查看转发链信息"),
            Map.of("command", "users", "description", "查看用户信息"),
            Map.of("command", "find", "description", "按用户名模糊查询用户")
    );

    @Autowired
    private TelegramConfigService configService;

    @Autowired
    private TelegramApiClient telegramApiClient;

    @Autowired
    private TelegramCommandHandler commandHandler;

    private final Object monitor = new Object();
    private final AtomicLong configEpoch = new AtomicLong(0);
    private volatile boolean running = false;
    private Thread workerThread;
    private String lastScopedToken;
    private String lastScopedAdminChatId;

    public TelegramBotRunner() {
    }

    TelegramBotRunner(TelegramConfigService configService,
                      TelegramApiClient telegramApiClient,
                      TelegramCommandHandler commandHandler) {
        this.configService = configService;
        this.telegramApiClient = telegramApiClient;
        this.commandHandler = commandHandler;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        workerThread = new Thread(this::pollLoop, "telegram-bot-poller");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    public void reload() {
        configEpoch.incrementAndGet();
        synchronized (monitor) {
            monitor.notifyAll();
        }
    }

    @PreDestroy
    public synchronized void stop() {
        running = false;
        synchronized (monitor) {
            monitor.notifyAll();
        }
        if (workerThread != null) {
            workerThread.interrupt();
        }
    }

    private void pollLoop() {
        long offset = 0L;
        long initializedEpoch = -1L;
        int errorStreak = 0;

        while (running) {
            long currentEpoch = configEpoch.get();
            TelegramConfig cfg = configService.getConfigEntity();
            String token = Boolean.TRUE.equals(cfg.getEnabled()) ? configService.decryptBotToken(cfg) : null;

            if (token == null || token.isBlank()) {
                initializedEpoch = -1L;
                errorStreak = 0;
                waitForChange(10_000L, currentEpoch);
                continue;
            }

            if (initializedEpoch != currentEpoch) {
                initializeBotEpoch(token, cfg);
                initializedEpoch = currentEpoch;
                errorStreak = 0;
            }

            TelegramApiClient.TelegramApiResult<JSONArray> updatesRes =
                    telegramApiClient.getUpdates(token, offset, POLL_TIMEOUT_SECONDS);
            if (!running) {
                break;
            }
            if (configEpoch.get() != currentEpoch) {
                continue;
            }

            if (updatesRes.isOk()) {
                errorStreak = 0;
                JSONArray updates = updatesRes.getData();
                if (updates != null && !updates.isEmpty()) {
                    long maxId = offset - 1;
                    for (int i = 0; i < updates.size(); i++) {
                        JSONObject update = updates.getJSONObject(i);
                        if (update == null) continue;
                        Long updateId = update.getLong("update_id");
                        if (updateId != null && updateId > maxId) {
                            maxId = updateId;
                        }
                        try {
                            commandHandler.handleUpdate(token, update);
                        } catch (Exception e) {
                            log.warn("处理 Telegram 更新异常: {}", e.getClass().getSimpleName());
                        }
                    }
                    if (maxId >= offset) {
                        offset = maxId + 1;
                    }
                }
                continue;
            }

            Integer code = updatesRes.getErrorCode();
            long sleepMs;
            if (Integer.valueOf(409).equals(code)) {
                log.warn("Telegram getUpdates 返回 409 Conflict：同一 Bot Token 可能正被另一实例轮询，20 秒后重试");
                sleepMs = 20_000L;
            } else if (Integer.valueOf(429).equals(code)) {
                int retryAfter = updatesRes.getRetryAfterSeconds() != null ? updatesRes.getRetryAfterSeconds() : 10;
                log.warn("Telegram getUpdates 触发限流 429，{} 秒后重试", retryAfter);
                sleepMs = Math.max(1, retryAfter) * 1000L;
            } else if (Integer.valueOf(401).equals(code)) {
                log.warn("Telegram Bot Token 无效 (401)，60 秒后重试");
                sleepMs = 60_000L;
            } else {
                long sec = BACKOFF_SECONDS[Math.min(errorStreak, BACKOFF_SECONDS.length - 1)];
                errorStreak++;
                sleepMs = sec * 1000L;
            }
            waitForChange(sleepMs, currentEpoch);
        }
    }

    private void initializeBotEpoch(String token, TelegramConfig cfg) {
        try {
            TelegramApiClient.TelegramApiResult<JSONObject> me = telegramApiClient.getMe(token);
            if (me.isOk() && me.getData() != null) {
                configService.updateBotUsernameIfChanged(me.getData().getString("username"));
            }
            syncBotCommands(token, cfg);
        } catch (Exception e) {
            log.warn("初始化 Telegram Bot 元数据异常: {}", e.getClass().getSimpleName());
        }
    }

    void syncBotCommands(String token, TelegramConfig cfg) {
        String currentAdminChatId = cfg != null && cfg.getAdminChatId() != null ? cfg.getAdminChatId().trim() : "";

        if (lastScopedAdminChatId != null && !lastScopedAdminChatId.isEmpty()
                && token.equals(lastScopedToken)
                && !lastScopedAdminChatId.equals(currentAdminChatId)) {
            Map<String, Object> oldScope = buildAdminScope(lastScopedAdminChatId);
            if (oldScope != null) {
                telegramApiClient.deleteMyCommands(token, oldScope);
            }
        }

        telegramApiClient.deleteMyCommands(token, Map.of("type", "default"));
        telegramApiClient.deleteMyCommands(token, Map.of("type", "all_group_chats"));
        telegramApiClient.setMyCommands(token, USER_COMMANDS, Map.of("type", "all_private_chats"));

        if (!currentAdminChatId.isEmpty()) {
            Map<String, Object> adminScope = buildAdminScope(currentAdminChatId);
            if (adminScope != null) {
                telegramApiClient.setMyCommands(token, ADMIN_COMMANDS, adminScope);
            }
        }

        lastScopedToken = token;
        lastScopedAdminChatId = currentAdminChatId;
    }

    private static Map<String, Object> buildAdminScope(String chatIdText) {
        if (chatIdText == null || chatIdText.isBlank()) {
            return null;
        }
        String trimmed = chatIdText.trim();
        Object chatIdValue;
        try {
            chatIdValue = Long.parseLong(trimmed);
        } catch (NumberFormatException e) {
            chatIdValue = trimmed;
        }
        String scopeType = trimmed.startsWith("-") ? "chat_administrators" : "chat";
        return Map.of("type", scopeType, "chat_id", chatIdValue);
    }

    private void waitForChange(long millis, long expectedEpoch) {
        synchronized (monitor) {
            if (!running || configEpoch.get() != expectedEpoch) {
                return;
            }
            try {
                monitor.wait(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
