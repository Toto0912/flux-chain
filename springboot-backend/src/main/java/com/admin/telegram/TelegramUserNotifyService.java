package com.admin.telegram;

import com.admin.common.lang.R;
import com.admin.entity.TelegramConfig;
import com.admin.entity.TelegramUserAlertLog;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.entity.ViteConfig;
import com.admin.mapper.TelegramUserAlertLogMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.mapper.UserTunnelMapper;
import com.admin.service.ViteConfigService;
import com.admin.telegram.dto.TelegramUserNotifyUpdateRequest;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
public class TelegramUserNotifyService {

    public static final int DEFAULT_EXPIRE_DAYS = 3;
    public static final int DEFAULT_REMAIN_FLOW_GB = 5;
    public static final int MAX_EXPIRE_DAYS = 365;
    public static final int MAX_REMAIN_FLOW_GB = 10000;
    public static final long ALERT_COOLDOWN_MS = 24L * 60L * 60L * 1000L;
    public static final long TEST_RATE_LIMIT_MS = 15_000L;
    private static final long SCAN_INTERVAL_MINUTES = 10L;
    private static final int ALERT_QUEUE_CAPACITY = 256;
    private static final long BYTES_PER_GB = 1073741824L;
    private static final long MILLIS_PER_DAY = 86_400_000L;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private static final DateTimeFormatter SHORT_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final ConcurrentHashMap<Long, Long> lastTestSentAt = new ConcurrentHashMap<>();
    private final Clock clock;

    private ScheduledExecutorService scheduler;
    private ThreadPoolExecutor alertDispatcher;

    @Autowired
    private TelegramConfigService configService;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private UserTunnelMapper userTunnelMapper;

    @Autowired
    private TunnelMapper tunnelMapper;

    @Autowired
    private TelegramUserAlertLogMapper alertLogMapper;

    @Autowired
    private ViteConfigService viteConfigService;

    @Autowired
    private TelegramApiClient telegramApiClient;

    public TelegramUserNotifyService() {
        this.clock = Clock.systemUTC();
    }

    TelegramUserNotifyService(TelegramConfigService configService,
                              UserMapper userMapper,
                              UserTunnelMapper userTunnelMapper,
                              TunnelMapper tunnelMapper,
                              TelegramUserAlertLogMapper alertLogMapper,
                              ViteConfigService viteConfigService,
                              TelegramApiClient telegramApiClient,
                              Clock clock) {
        this.configService = configService;
        this.userMapper = userMapper;
        this.userTunnelMapper = userTunnelMapper;
        this.tunnelMapper = tunnelMapper;
        this.alertLogMapper = alertLogMapper;
        this.viteConfigService = viteConfigService;
        this.telegramApiClient = telegramApiClient;
        this.clock = clock;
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
                    Thread t = new Thread(r, "telegram-user-notify-sender");
                    t.setDaemon(true);
                    return t;
                },
                (r, executor) -> log.warn("Telegram 用户提醒队列已满，丢弃一条通知")
        );
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "telegram-user-notify-monitor");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::safeEvaluateUserAlerts, 1L, SCAN_INTERVAL_MINUTES, TimeUnit.MINUTES);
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

    public R updateNotifySettings(long userId, int roleId, TelegramUserNotifyUpdateRequest req) {
        if (roleId == 0) {
            return R.err("管理员无需在此配置用户通知提醒");
        }
        if (req == null) {
            return R.err("请求参数不能为空");
        }
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return R.err("管理员暂未启用 Telegram Bot");
        }
        User user = userMapper.selectById(userId);
        if (user == null || !Objects.equals(user.getStatus(), 1)) {
            return R.err("当前账号不存在或已停用");
        }

        boolean enabled = Boolean.TRUE.equals(req.getNotifyEnabled());
        if (enabled && !hasText(user.getTelegramChatId())) {
            return R.err("请先绑定 Telegram 后再开启通知与提醒");
        }

        Integer rawDays = req.getNotifyExpireDays();
        Integer rawFlow = req.getNotifyRemainFlowGb();

        if (enabled) {
            if (rawDays == null || rawDays < 1 || rawDays > MAX_EXPIRE_DAYS) {
                return R.err("到期时间提醒阈值必须为 1 到 " + MAX_EXPIRE_DAYS + " 之间的整数（天）");
            }
            if (rawFlow == null || rawFlow < 1 || rawFlow > MAX_REMAIN_FLOW_GB) {
                return R.err("剩余流量提醒阈值必须为 1 到 " + MAX_REMAIN_FLOW_GB + " 之间的整数（GB）");
            }
        }

        int expireDays = rawDays != null && rawDays >= 1 && rawDays <= MAX_EXPIRE_DAYS
                ? rawDays
                : (user.getTelegramNotifyExpireDays() != null && user.getTelegramNotifyExpireDays() >= 1
                ? user.getTelegramNotifyExpireDays() : DEFAULT_EXPIRE_DAYS);
        int remainFlowGb = rawFlow != null && rawFlow >= 1 && rawFlow <= MAX_REMAIN_FLOW_GB
                ? rawFlow
                : (user.getTelegramNotifyRemainFlowGb() != null && user.getTelegramNotifyRemainFlowGb() >= 1
                ? user.getTelegramNotifyRemainFlowGb() : DEFAULT_REMAIN_FLOW_GB);

        userMapper.update(null, new UpdateWrapper<User>()
                .eq("id", userId)
                .set("telegram_notify_enabled", enabled)
                .set("telegram_notify_expire_days", expireDays)
                .set("telegram_notify_remain_flow_gb", remainFlowGb));

        clearUserAlertLogs(userId);
        return R.ok("通知与提醒设置已保存");
    }

    public R sendTestNotification(long userId, int roleId) {
        if (roleId == 0) {
            return R.err("管理员请前往网站配置页测试通知");
        }
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return R.err("管理员暂未启用 Telegram Bot");
        }
        User user = userMapper.selectById(userId);
        if (user == null || !Objects.equals(user.getStatus(), 1)) {
            return R.err("当前账号不存在或已停用");
        }
        if (!hasText(user.getTelegramChatId())) {
            return R.err("请先绑定 Telegram 后再发送测试提醒");
        }
        if (!Boolean.TRUE.equals(user.getTelegramNotifyEnabled())) {
            return R.err("请先开启通知与提醒开关并保存设置");
        }

        String token = configService.decryptBotToken(cfg);
        if (!hasText(token)) {
            return R.err("Bot Token 未配置或解密失败");
        }

        long now = clock.millis();
        Long lastSent = lastTestSentAt.get(userId);
        if (lastSent != null && now - lastSent < TEST_RATE_LIMIT_MS) {
            long waitSec = Math.max(1L, (TEST_RATE_LIMIT_MS - (now - lastSent) + 999L) / 1000L);
            return R.err("测试请求过于频繁，请 " + waitSec + " 秒后再试");
        }

        int expireDays = effectiveExpireDays(user);
        int remainFlowGb = effectiveRemainFlowGb(user);
        String appName = resolveAppName();

        String html = "✅ <b>" + TelegramConfigService.escapeHtml(appName) + " 通知与提醒测试</b>\n"
                + "━━━━━━━━━━━━━━\n"
                + "账号：<b>" + TelegramConfigService.escapeHtml(user.getUser()) + "</b>\n"
                + "到期提醒阈值：" + expireDays + " 天\n"
                + "流量提醒阈值：" + remainFlowGb + " GB\n"
                + "服务器时间：" + TIME_FMT.format(Instant.ofEpochMilli(now)) + "\n"
                + "状态：提醒推送通路正常";

        TelegramApiClient.TelegramApiResult<JSONObject> res =
                telegramApiClient.sendMessage(token, user.getTelegramChatId().trim(), html, null);
        if (res.isOk()) {
            lastTestSentAt.put(userId, now);
            return R.ok("测试提醒已发送，请查看 Telegram 私聊");
        }
        if (Integer.valueOf(403).equals(res.getErrorCode())) {
            return R.err("发送失败（403）：请先在 Telegram 中打开机器人并点击 Start，然后再试");
        }
        if (Integer.valueOf(400).equals(res.getErrorCode())) {
            return R.err("发送失败（400）：当前绑定的 Chat ID 无效或机器人无法私聊该账号");
        }
        return R.err("发送测试提醒失败：" + Objects.toString(res.getDescription(), "请稍后重试"));
    }

    public void clearUserAlertLogs(long userId) {
        if (alertLogMapper == null) {
            return;
        }
        try {
            alertLogMapper.delete(new QueryWrapper<TelegramUserAlertLog>().likeRight("alert_key", "u:" + userId + ":"));
        } catch (Exception e) {
            log.warn("清理用户 {} 提醒日志失败: {}", userId, e.getClass().getSimpleName());
        }
    }

    private void safeEvaluateUserAlerts() {
        try {
            evaluateUserAlerts();
        } catch (Exception e) {
            log.warn("用户到期与流量提醒巡检异常: {}", e.getClass().getSimpleName());
        }
    }

    void evaluateUserAlerts() {
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return;
        }
        String token = configService.decryptBotToken(cfg);
        if (!hasText(token)) {
            return;
        }

        List<User> subscribers = userMapper.selectList(new QueryWrapper<User>()
                .ne("role_id", 0)
                .eq("status", 1)
                .isNotNull("telegram_chat_id")
                .ne("telegram_chat_id", "")
                .eq("telegram_notify_enabled", 1));
        if (subscribers == null || subscribers.isEmpty()) {
            return;
        }

        Map<Integer, String> tunnelNames = loadTunnelNames();
        Map<String, Long> alertLogs = loadAlertLogs();
        long now = clock.millis();

        for (User user : subscribers) {
            if (user == null || user.getId() == null || !hasText(user.getTelegramChatId())) {
                continue;
            }
            evaluateSingleUser(token, user, tunnelNames, alertLogs, now);
        }
    }

    private void evaluateSingleUser(String token, User user, Map<Integer, String> tunnelNames,
                                    Map<String, Long> alertLogs, long now) {
        long uid = user.getId();
        int expireDays = effectiveExpireDays(user);
        int remainFlowGb = effectiveRemainFlowGb(user);
        long expireThresholdMs = expireDays * MILLIS_PER_DAY;
        long flowThresholdBytes = remainFlowGb * BYTES_PER_GB;

        List<String> items = new ArrayList<>();
        List<String> keysToMark = new ArrayList<>();

        // 1. 账号有效期检查
        String accExpKey = "u:" + uid + ":acc:exp";
        Long accExp = user.getExpTime();
        if (accExp != null && accExp > 0 && (accExp - now) < expireThresholdMs) {
            if (!isInCooldown(alertLogs, accExpKey, now)) {
                items.add("• <b>账号有效期</b>：剩余 " + formatRemainingTime(accExp - now)
                        + "（到期：" + SHORT_DATE_FMT.format(Instant.ofEpochMilli(accExp)) + "）");
                keysToMark.add(accExpKey);
            }
        } else {
            removeAlertLogIfPresent(alertLogs, accExpKey);
        }

        // 2. 账号剩余流量检查
        String accFlowKey = "u:" + uid + ":acc:flow";
        if (user.getFlow() != null && user.getFlow() > 0) {
            long totalBytes = user.getFlow() * BYTES_PER_GB;
            long usedBytes = safeLong(user.getInFlow()) + safeLong(user.getOutFlow());
            long remainBytes = Math.max(0L, totalBytes - usedBytes);
            if (remainBytes < flowThresholdBytes) {
                if (!isInCooldown(alertLogs, accFlowKey, now)) {
                    items.add("• <b>账号剩余流量</b>：仅剩 " + formatGb(remainBytes)
                            + "（总配额 " + user.getFlow() + " GB）");
                    keysToMark.add(accFlowKey);
                }
            } else {
                removeAlertLogIfPresent(alertLogs, accFlowKey);
            }
        } else {
            removeAlertLogIfPresent(alertLogs, accFlowKey);
        }

        // 3. 授权隧道权限检查
        List<UserTunnel> grants = userTunnelMapper != null
                ? userTunnelMapper.selectList(new QueryWrapper<UserTunnel>().eq("user_id", (int) uid).eq("status", 1))
                : Collections.emptyList();
        if (grants != null) {
            for (UserTunnel ut : grants) {
                if (ut == null || ut.getId() == null) continue;
                String rawTunnelName = ut.getTunnelId() != null ? tunnelNames.get(ut.getTunnelId()) : null;
                String tunnelName = TelegramConfigService.escapeHtml(Objects.toString(rawTunnelName, "未命名隧道"));

                String tunExpKey = "u:" + uid + ":tun:" + ut.getId() + ":exp";
                Long utExp = ut.getExpTime();
                if (utExp != null && utExp > 0 && (utExp - now) < expireThresholdMs) {
                    if (!isInCooldown(alertLogs, tunExpKey, now)) {
                        items.add("• <b>隧道「" + tunnelName + "」有效期</b>：剩余 " + formatRemainingTime(utExp - now)
                                + "（到期：" + SHORT_DATE_FMT.format(Instant.ofEpochMilli(utExp)) + "）");
                        keysToMark.add(tunExpKey);
                    }
                } else {
                    removeAlertLogIfPresent(alertLogs, tunExpKey);
                }

                String tunFlowKey = "u:" + uid + ":tun:" + ut.getId() + ":flow";
                if (ut.getFlow() != null && ut.getFlow() > 0) {
                    long totalBytes = ut.getFlow() * BYTES_PER_GB;
                    long usedBytes = safeLong(ut.getInFlow()) + safeLong(ut.getOutFlow());
                    long remainBytes = Math.max(0L, totalBytes - usedBytes);
                    if (remainBytes < flowThresholdBytes) {
                        if (!isInCooldown(alertLogs, tunFlowKey, now)) {
                            items.add("• <b>隧道「" + tunnelName + "」剩余流量</b>：仅剩 " + formatGb(remainBytes)
                                    + "（配额 " + ut.getFlow() + " GB）");
                            keysToMark.add(tunFlowKey);
                        }
                    } else {
                        removeAlertLogIfPresent(alertLogs, tunFlowKey);
                    }
                } else {
                    removeAlertLogIfPresent(alertLogs, tunFlowKey);
                }
            }
        }

        if (items.isEmpty()) {
            return;
        }

        StringBuilder msg = new StringBuilder();
        msg.append("⏰ <b>账号与权限提醒</b>\n")
                .append("━━━━━━━━━━━━━━\n")
                .append("账号：<b>").append(TelegramConfigService.escapeHtml(user.getUser())).append("</b>\n")
                .append("以下项目已低于您设置的提醒阈值（").append(expireDays).append(" 天 / ").append(remainFlowGb).append(" GB）：\n");
        for (String item : items) {
            msg.append(item).append("\n");
        }
        msg.append("━━━━━━━━━━━━━━\n")
                .append("发送 /account 可查看完整套餐与隧道详情。");

        dispatchUserAlert(token, user.getTelegramChatId().trim(), msg.toString().trim(), keysToMark, now);
    }

    protected void dispatchUserAlert(String token, String chatId, String htmlText, List<String> keysToMark, long sentAt) {
        ThreadPoolExecutor dispatcher = this.alertDispatcher;
        Runnable task = () -> {
            try {
                TelegramApiClient.TelegramApiResult<JSONObject> res =
                        telegramApiClient.sendMessage(token, chatId, htmlText, null);
                if (res.isOk()) {
                    recordAlertLogs(keysToMark, sentAt);
                }
            } catch (Exception e) {
                log.warn("发送用户到期与流量提醒失败: {}", e.getClass().getSimpleName());
            }
        };
        if (dispatcher == null || dispatcher.isShutdown()) {
            task.run();
            return;
        }
        try {
            dispatcher.execute(task);
        } catch (RejectedExecutionException ignored) {
            log.warn("Telegram 用户提醒队列繁忙，已跳过通知");
        }
    }

    private void recordAlertLogs(List<String> keys, long sentAt) {
        if (alertLogMapper == null || keys == null || keys.isEmpty()) {
            return;
        }
        for (String key : keys) {
            try {
                TelegramUserAlertLog existing = alertLogMapper.selectById(key);
                if (existing == null) {
                    alertLogMapper.insert(new TelegramUserAlertLog(key, sentAt));
                } else {
                    existing.setLastSentTime(sentAt);
                    alertLogMapper.updateById(existing);
                }
            } catch (Exception e) {
                log.warn("写入提醒去重记录失败: {}", e.getClass().getSimpleName());
            }
        }
    }

    private void removeAlertLogIfPresent(Map<String, Long> alertLogs, String key) {
        if (alertLogs.containsKey(key) && alertLogMapper != null) {
            try {
                alertLogMapper.deleteById(key);
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean isInCooldown(Map<String, Long> alertLogs, String key, long now) {
        Long last = alertLogs.get(key);
        return last != null && (now - last) < ALERT_COOLDOWN_MS;
    }

    private Map<Integer, String> loadTunnelNames() {
        Map<Integer, String> map = new HashMap<>();
        if (tunnelMapper == null) {
            return map;
        }
        List<Tunnel> tunnels = tunnelMapper.selectList(null);
        if (tunnels != null) {
            for (Tunnel t : tunnels) {
                if (t != null && t.getId() != null) {
                    map.put(t.getId().intValue(), t.getName());
                }
            }
        }
        return map;
    }

    private Map<String, Long> loadAlertLogs() {
        Map<String, Long> map = new HashMap<>();
        if (alertLogMapper == null) {
            return map;
        }
        List<TelegramUserAlertLog> logs = alertLogMapper.selectList(null);
        if (logs != null) {
            for (TelegramUserAlertLog entry : logs) {
                if (entry != null && entry.getAlertKey() != null && entry.getLastSentTime() != null) {
                    map.put(entry.getAlertKey(), entry.getLastSentTime());
                }
            }
        }
        return map;
    }

    private String resolveAppName() {
        try {
            if (viteConfigService != null) {
                ViteConfig cfg = viteConfigService.getOne(new QueryWrapper<ViteConfig>().eq("name", "app_name"));
                if (cfg != null && hasText(cfg.getValue())) {
                    return cfg.getValue().trim();
                }
            }
        } catch (Exception ignored) {
        }
        return "FluxChain";
    }

    static int effectiveExpireDays(User user) {
        if (user == null || user.getTelegramNotifyExpireDays() == null || user.getTelegramNotifyExpireDays() < 1) {
            return DEFAULT_EXPIRE_DAYS;
        }
        return user.getTelegramNotifyExpireDays();
    }

    static int effectiveRemainFlowGb(User user) {
        if (user == null || user.getTelegramNotifyRemainFlowGb() == null || user.getTelegramNotifyRemainFlowGb() < 1) {
            return DEFAULT_REMAIN_FLOW_GB;
        }
        return user.getTelegramNotifyRemainFlowGb();
    }

    private static String formatRemainingTime(long remainMs) {
        if (remainMs <= 0L) {
            return "已到期";
        }
        long totalHours = remainMs / 3_600_000L;
        long days = totalHours / 24L;
        long hours = totalHours % 24L;
        if (days > 0) {
            return days + " 天 " + hours + " 小时";
        }
        if (hours > 0) {
            return hours + " 小时";
        }
        long minutes = Math.max(1L, remainMs / 60_000L);
        return minutes + " 分钟";
    }

    private static String formatGb(long bytes) {
        return String.format(Locale.ROOT, "%.2f GB", Math.max(0L, bytes) / (double) BYTES_PER_GB);
    }

    private static long safeLong(Long v) {
        return v == null ? 0L : Math.max(0L, v);
    }

    private static boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
