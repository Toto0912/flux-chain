package com.admin.telegram;

import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Node;
import com.admin.entity.TelegramConfig;
import com.admin.mapper.NodeMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class TelegramNodeMonitorService {

    public static final long STARTUP_GRACE_MS = 90_000L;
    public static final long RECOVERY_DEBOUNCE_MS = 10_000L;
    private static final long SCAN_INTERVAL_SECONDS = 30L;
    private static final int ALERT_QUEUE_CAPACITY = 256;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    public enum MonitorState {
        NEVER_SEEN,
        ONLINE,
        OFFLINE_GRACE,
        ALERTED,
        RECOVERING
    }

    static final class NodeStatusEntry {
        MonitorState state;
        long offlineSince;
        long recoveredAt;
        boolean alertSent;

        NodeStatusEntry(MonitorState state, long offlineSince, long recoveredAt, boolean alertSent) {
            this.state = state;
            this.offlineSince = offlineSince;
            this.recoveredAt = recoveredAt;
            this.alertSent = alertSent;
        }
    }

    private final ConcurrentHashMap<Long, NodeStatusEntry> states = new ConcurrentHashMap<>();
    private final Clock clock;
    private final long startedAt;

    private ScheduledExecutorService scheduler;
    private ThreadPoolExecutor alertDispatcher;

    @Autowired
    private TelegramConfigService configService;

    @Autowired
    private NodeMapper nodeMapper;

    @Autowired
    private TelegramApiClient telegramApiClient;

    public TelegramNodeMonitorService() {
        this.clock = Clock.systemUTC();
        this.startedAt = this.clock.millis();
    }

    TelegramNodeMonitorService(TelegramConfigService configService,
                               NodeMapper nodeMapper,
                               TelegramApiClient telegramApiClient,
                               Clock clock) {
        this.configService = configService;
        this.nodeMapper = nodeMapper;
        this.telegramApiClient = telegramApiClient;
        this.clock = clock;
        this.startedAt = clock.millis();
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        alertDispatcher = new ThreadPoolExecutor(
                1, 1,
                0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(ALERT_QUEUE_CAPACITY),
                r -> {
                    Thread t = new Thread(r, "telegram-alert-sender");
                    t.setDaemon(true);
                    return t;
                },
                (r, executor) -> log.warn("Telegram 告警发送队列已满，丢弃一条通知")
        );
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "telegram-node-monitor");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::safeEvaluateNodes, SCAN_INTERVAL_SECONDS, SCAN_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (alertDispatcher != null) {
            alertDispatcher.shutdownNow();
            alertDispatcher = null;
        }
    }

    public void onNodeOnline(long nodeId) {
        long now = clock.millis();
        states.compute(nodeId, (id, entry) -> {
            if (entry == null) {
                return new NodeStatusEntry(MonitorState.ONLINE, 0L, 0L, false);
            }
            if (entry.state == MonitorState.ALERTED) {
                entry.state = MonitorState.RECOVERING;
                entry.recoveredAt = now;
                return entry;
            }
            if (entry.state == MonitorState.RECOVERING) {
                if (entry.recoveredAt <= 0L) {
                    entry.recoveredAt = now;
                }
                return entry;
            }
            entry.state = MonitorState.ONLINE;
            entry.offlineSince = 0L;
            entry.recoveredAt = 0L;
            entry.alertSent = false;
            return entry;
        });
    }

    public void onNodeOffline(long nodeId) {
        long now = clock.millis();
        states.compute(nodeId, (id, entry) -> {
            if (entry == null) {
                return new NodeStatusEntry(MonitorState.OFFLINE_GRACE, now, 0L, false);
            }
            if (entry.state == MonitorState.ALERTED) {
                entry.recoveredAt = 0L;
                return entry;
            }
            if (entry.state == MonitorState.RECOVERING) {
                entry.state = MonitorState.ALERTED;
                entry.recoveredAt = 0L;
                return entry;
            }
            if (entry.state != MonitorState.OFFLINE_GRACE) {
                entry.state = MonitorState.OFFLINE_GRACE;
                entry.offlineSince = now;
                entry.recoveredAt = 0L;
                entry.alertSent = false;
            }
            return entry;
        });
    }

    public void onNodeDeleted(long nodeId) {
        states.remove(nodeId);
    }

    public void onConfigChanged() {
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled()) || !Boolean.TRUE.equals(cfg.getNodeAlertEnabled())) {
            states.clear();
        }
    }

    public long getOfflineSince(long nodeId) {
        NodeStatusEntry entry = states.get(nodeId);
        if (entry == null) {
            return 0L;
        }
        if (entry.state == MonitorState.OFFLINE_GRACE || entry.state == MonitorState.ALERTED) {
            return entry.offlineSince;
        }
        return 0L;
    }

    MonitorState getState(long nodeId) {
        NodeStatusEntry entry = states.get(nodeId);
        return entry != null ? entry.state : null;
    }

    private void safeEvaluateNodes() {
        try {
            evaluateNodes();
        } catch (Exception e) {
            log.warn("节点离线监控巡检异常: {}", e.getClass().getSimpleName());
        }
    }

    void evaluateNodes() {
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled()) || !Boolean.TRUE.equals(cfg.getNodeAlertEnabled())) {
            return;
        }
        String token = configService.decryptBotToken(cfg);
        String targetChatId = configService.resolveAlertChatId(cfg);
        if (token == null || token.isBlank() || targetChatId.isEmpty()) {
            return;
        }
        long now = clock.millis();
        if (now - startedAt < STARTUP_GRACE_MS) {
            return;
        }

        int thresholdMinutes = cfg.getNodeOfflineMinutes() != null && cfg.getNodeOfflineMinutes() >= 1
                ? cfg.getNodeOfflineMinutes()
                : TelegramConfigService.DEFAULT_OFFLINE_MINUTES;
        long thresholdMs = thresholdMinutes * 60_000L;

        List<Node> nodes = nodeMapper != null ? nodeMapper.selectList(null) : null;
        if (nodes == null || nodes.isEmpty()) {
            return;
        }

        for (Node node : nodes) {
            if (node == null || node.getId() == null) {
                continue;
            }
            long nodeId = node.getId();
            boolean online = isNodeOnline(nodeId);
            NodeStatusEntry entry = states.computeIfAbsent(nodeId, id -> {
                if (online) {
                    return new NodeStatusEntry(MonitorState.ONLINE, 0L, 0L, false);
                }
                if (node.getLastOnlineTime() == null) {
                    return new NodeStatusEntry(MonitorState.NEVER_SEEN, 0L, 0L, false);
                }
                long since = node.getLastOfflineTime() != null ? node.getLastOfflineTime() : startedAt;
                return new NodeStatusEntry(MonitorState.OFFLINE_GRACE, since, 0L, false);
            });

            if (online) {
                if (entry.state == MonitorState.RECOVERING) {
                    if (now - entry.recoveredAt >= RECOVERY_DEBOUNCE_MS) {
                        long offlineDurationMs = entry.offlineSince > 0 ? Math.max(0L, now - entry.offlineSince) : 0L;
                        entry.state = MonitorState.ONLINE;
                        entry.offlineSince = 0L;
                        entry.recoveredAt = 0L;
                        entry.alertSent = false;
                        dispatchNotification(token, targetChatId, buildRecoveryMessage(node, now, offlineDurationMs));
                    }
                } else if (entry.state == MonitorState.ALERTED) {
                    entry.state = MonitorState.RECOVERING;
                    entry.recoveredAt = now;
                } else if (entry.state != MonitorState.ONLINE) {
                    entry.state = MonitorState.ONLINE;
                    entry.offlineSince = 0L;
                    entry.recoveredAt = 0L;
                    entry.alertSent = false;
                }
            } else {
                if (entry.state == MonitorState.NEVER_SEEN) {
                    if (node.getLastOnlineTime() != null) {
                        long since = node.getLastOfflineTime() != null ? node.getLastOfflineTime() : startedAt;
                        entry.state = MonitorState.OFFLINE_GRACE;
                        entry.offlineSince = since;
                        entry.alertSent = false;
                    }
                } else if (entry.state == MonitorState.ONLINE) {
                    entry.state = MonitorState.OFFLINE_GRACE;
                    entry.offlineSince = now;
                    entry.recoveredAt = 0L;
                    entry.alertSent = false;
                } else if (entry.state == MonitorState.RECOVERING) {
                    entry.state = MonitorState.ALERTED;
                    entry.recoveredAt = 0L;
                }

                if (entry.state == MonitorState.OFFLINE_GRACE && !entry.alertSent) {
                    long offlineMs = Math.max(0L, now - entry.offlineSince);
                    if (offlineMs >= thresholdMs) {
                        entry.state = MonitorState.ALERTED;
                        entry.alertSent = true;
                        dispatchNotification(token, targetChatId,
                                buildOfflineAlertMessage(node, entry.offlineSince, offlineMs, thresholdMinutes));
                    }
                }
            }
        }
    }

    protected boolean isNodeOnline(long nodeId) {
        return WebSocketServer.online(nodeId);
    }

    protected void dispatchNotification(String token, String chatId, String htmlText) {
        ThreadPoolExecutor dispatcher = this.alertDispatcher;
        if (dispatcher == null || dispatcher.isShutdown()) {
            telegramApiClient.sendMessage(token, chatId, htmlText, null);
            return;
        }
        try {
            dispatcher.execute(() -> {
                try {
                    telegramApiClient.sendMessage(token, chatId, htmlText, null);
                } catch (Exception e) {
                    log.warn("发送 Telegram 节点监控通知失败: {}", e.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException ignored) {
            log.warn("Telegram 告警发送队列繁忙，已跳过通知");
        }
    }

    static String buildOfflineAlertMessage(Node node, long offlineSince, long offlineMs, int thresholdMinutes) {
        String name = TelegramConfigService.escapeHtml(Objects.toString(node.getName(), "未知节点"));
        String ip = TelegramConfigService.escapeHtml(Objects.toString(node.getServerIp(), "-"));
        long minutes = Math.max(1L, offlineMs / 60_000L);
        return "🔴 <b>节点长时间离线告警</b>\n"
                + "━━━━━━━━━━━━━━\n"
                + "节点名称：" + name + " (#" + node.getId() + ")\n"
                + "服务器IP：<code>" + ip + "</code>\n"
                + "离线时间：" + TIME_FMT.format(Instant.ofEpochMilli(offlineSince)) + "\n"
                + "已持续离线：" + minutes + " 分钟（阈值：" + thresholdMinutes + " 分钟）";
    }

    static String buildRecoveryMessage(Node node, long recoveredAt, long offlineDurationMs) {
        String name = TelegramConfigService.escapeHtml(Objects.toString(node.getName(), "未知节点"));
        String ip = TelegramConfigService.escapeHtml(Objects.toString(node.getServerIp(), "-"));
        return "🟢 <b>节点恢复上线通知</b>\n"
                + "━━━━━━━━━━━━━━\n"
                + "节点名称：" + name + " (#" + node.getId() + ")\n"
                + "服务器IP：<code>" + ip + "</code>\n"
                + "恢复时间：" + TIME_FMT.format(Instant.ofEpochMilli(recoveredAt)) + "\n"
                + "本次累计离线：" + formatDuration(offlineDurationMs);
    }

    public static String formatDuration(long durationMs) {
        long totalSeconds = Math.max(0L, durationMs / 1000L);
        long days = totalSeconds / 86400L;
        long hours = (totalSeconds % 86400L) / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        StringBuilder sb = new StringBuilder();
        if (days > 0) sb.append(days).append(" 天 ");
        if (hours > 0) sb.append(hours).append(" 小时 ");
        if (minutes > 0) sb.append(minutes).append(" 分钟 ");
        if (seconds > 0 || sb.isEmpty()) sb.append(seconds).append(" 秒");
        return sb.toString().trim();
    }
}
