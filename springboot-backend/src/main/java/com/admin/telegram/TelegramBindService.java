package com.admin.telegram;

import com.admin.common.lang.R;
import com.admin.entity.TelegramConfig;
import com.admin.entity.User;
import com.admin.mapper.UserMapper;
import com.admin.telegram.dto.TelegramBindCodeView;
import com.admin.telegram.dto.TelegramUserStatusView;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class TelegramBindService {

    public static final int BIND_CODE_TTL_SECONDS = 300;
    private static final long BIND_CODE_TTL_MS = BIND_CODE_TTL_SECONDS * 1000L;
    private static final long RATE_LIMIT_WINDOW_MS = 60_000L;
    private static final int MAX_CODES_PER_WINDOW = 5;
    private static final String BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final Pattern SIMPLE_TME_USERNAME = Pattern.compile("^https://t\\.me/([A-Za-z0-9_]{3,64})/?$");

    private final SecureRandom secureRandom = new SecureRandom();
    private final ConcurrentHashMap<String, BindCodeEntry> bindCodes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Deque<Long>> rateLimitWindows = new ConcurrentHashMap<>();

    @Autowired
    private TelegramConfigService configService;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private TelegramApiClient telegramApiClient;

    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private TelegramUserNotifyService telegramUserNotifyService;

    private Clock clock = Clock.systemUTC();

    public TelegramBindService() {
    }

    TelegramBindService(TelegramConfigService configService,
                        UserMapper userMapper,
                        TelegramApiClient telegramApiClient,
                        Clock clock) {
        this.configService = configService;
        this.userMapper = userMapper;
        this.telegramApiClient = telegramApiClient;
        this.clock = clock;
    }

    private record BindCodeEntry(long userId, long expiresAtMillis) {
        boolean isExpired(long nowMillis) {
            return nowMillis >= expiresAtMillis;
        }
    }

    public R getUserStatus(long userId, int roleId) {
        TelegramConfig cfg = configService.getConfigEntity();
        boolean enabled = Boolean.TRUE.equals(cfg.getEnabled());

        TelegramUserStatusView view = new TelegramUserStatusView();
        view.setEnabled(enabled);

        if (roleId == 0) {
            view.setVisibleToUser(false);
            return R.ok(view);
        }

        if (!enabled) {
            return R.ok(view);
        }

        User user = userMapper.selectById(userId);
        if (user == null || !Objects.equals(user.getStatus(), 1)) {
            return R.err("账号不存在或已停用");
        }

        view.setVisibleToUser(true);
        view.setBotUrl(Objects.toString(cfg.getBotUrl(), ""));
        view.setBotUsername(Objects.toString(cfg.getBotUsername(), ""));
        boolean bound = hasText(user.getTelegramChatId());
        view.setBound(bound);
        if (bound) {
            view.setChatId(user.getTelegramChatId());
            view.setBoundTime(user.getTelegramBoundTime());
        }
        view.setNotifyEnabled(Boolean.TRUE.equals(user.getTelegramNotifyEnabled()));
        view.setNotifyExpireDays(TelegramUserNotifyService.effectiveExpireDays(user));
        view.setNotifyRemainFlowGb(TelegramUserNotifyService.effectiveRemainFlowGb(user));
        view.setChannels(configService.parseChannels(cfg.getChannelsJson()));
        return R.ok(view);
    }

    public R createBindCode(long userId, int roleId) {
        if (roleId == 0) {
            return R.err("管理员无需在此绑定，请前往网站配置页设置管理员 Chat ID");
        }
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return R.err("管理员暂未启用 Telegram Bot");
        }
        User user = userMapper.selectById(userId);
        if (user == null || !Objects.equals(user.getStatus(), 1)) {
            return R.err("当前账号不存在或已停用");
        }

        long now = clock.millis();
        purgeExpiredCodes(now);

        if (!allowRateLimit(userId, now)) {
            return R.err("生成绑定链接过于频繁，请 1 分钟后再试");
        }

        invalidateUserCodes(userId);

        String code = "bind_" + randomBase62(16);
        bindCodes.put(code, new BindCodeEntry(userId, now + BIND_CODE_TTL_MS));
        String deepLink = buildDeepLink(cfg, code);

        return R.ok(new TelegramBindCodeView(code, deepLink, BIND_CODE_TTL_SECONDS));
    }

    public Optional<User> consumeBindCode(String rawCode, String rawChatId) {
        String code = trimToEmpty(rawCode);
        String chatId = trimToEmpty(rawChatId);
        if (code.isEmpty() || !TelegramConfigService.USER_CHAT_ID_PATTERN.matcher(chatId).matches()) {
            return Optional.empty();
        }
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return Optional.empty();
        }

        BindCodeEntry entry = bindCodes.remove(code);
        if (entry == null) {
            return Optional.empty();
        }
        long now = clock.millis();
        if (entry.isExpired(now)) {
            return Optional.empty();
        }

        if (chatId.equals(trimToEmpty(cfg.getAdminChatId())) || chatId.equals(trimToEmpty(cfg.getAlertChatId()))) {
            return Optional.empty();
        }

        User user = userMapper.selectById(entry.userId());
        if (user == null || Objects.equals(user.getRoleId(), 0) || !Objects.equals(user.getStatus(), 1)) {
            return Optional.empty();
        }

        User existingOwner = findUserByChatId(chatId);
        if (existingOwner != null && !Objects.equals(existingOwner.getId(), user.getId())) {
            return Optional.empty();
        }

        try {
            int updated = userMapper.update(null, new UpdateWrapper<User>()
                    .eq("id", user.getId())
                    .set("telegram_chat_id", chatId)
                    .set("telegram_bound_time", now));
            if (updated <= 0) {
                return Optional.empty();
            }
        } catch (DuplicateKeyException e) {
            log.warn("一键绑定 Chat ID 冲突: userId={}", user.getId());
            return Optional.empty();
        }

        invalidateUserCodes(user.getId());
        user.setTelegramChatId(chatId);
        user.setTelegramBoundTime(now);
        return Optional.of(user);
    }

    public R manualBind(long userId, int roleId, String rawChatId) {
        if (roleId == 0) {
            return R.err("管理员无需在此绑定，请前往网站配置页设置管理员 Chat ID");
        }
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return R.err("管理员暂未启用 Telegram Bot");
        }
        String chatId = trimToEmpty(rawChatId);
        if (!TelegramConfigService.USER_CHAT_ID_PATTERN.matcher(chatId).matches()) {
            return R.err("请输入有效的个人私聊数字 Chat ID（5–20 位正整数）");
        }
        if (chatId.equals(trimToEmpty(cfg.getAdminChatId())) || chatId.equals(trimToEmpty(cfg.getAlertChatId()))) {
            return R.err("该 Chat ID 已被系统管理员或告警配置占用");
        }

        User user = userMapper.selectById(userId);
        if (user == null || !Objects.equals(user.getStatus(), 1)) {
            return R.err("当前账号不存在或已停用");
        }

        User existingOwner = findUserByChatId(chatId);
        if (existingOwner != null && !Objects.equals(existingOwner.getId(), userId)) {
            return R.err("该 Chat ID 已被其他账号绑定");
        }

        long now = clock.millis();
        try {
            userMapper.update(null, new UpdateWrapper<User>()
                    .eq("id", userId)
                    .set("telegram_chat_id", chatId)
                    .set("telegram_bound_time", now));
        } catch (DuplicateKeyException e) {
            return R.err("该 Chat ID 已被其他账号绑定");
        }

        invalidateUserCodes(userId);

        String token = configService.decryptBotToken(cfg);
        if (hasText(token)) {
            String msg = "✅ <b>Telegram 账号绑定成功</b>\n"
                    + "已关联 FluxChain 账号：<b>" + TelegramConfigService.escapeHtml(user.getUser()) + "</b>\n"
                    + "发送 /menu 可随时查询个人套餐、流量与转发状态。";
            TelegramApiClient.TelegramApiResult<JSONObject> dmRes =
                    telegramApiClient.sendMessage(token, chatId, msg, null);
            if (!dmRes.isOk()) {
                return R.ok("绑定已保存，请先打开机器人点击 Start 以接收消息");
            }
        }
        return R.ok("Chat ID 绑定成功");
    }

    public R unbind(long userId, int roleId) {
        if (roleId == 0) {
            return R.err("管理员配置请在网站配置页修改");
        }
        userMapper.update(null, new UpdateWrapper<User>()
                .eq("id", userId)
                .set("telegram_chat_id", null)
                .set("telegram_bound_time", null)
                .set("telegram_notify_enabled", false));
        invalidateUserCodes(userId);
        if (telegramUserNotifyService != null) {
            telegramUserNotifyService.clearUserAlertLogs(userId);
        }
        return R.ok("已解除 Telegram 绑定");
    }

    public void invalidateUserCodes(long userId) {
        bindCodes.entrySet().removeIf(entry -> entry.getValue().userId() == userId);
    }

    private boolean allowRateLimit(long userId, long now) {
        Deque<Long> deque = rateLimitWindows.computeIfAbsent(userId, k -> new ArrayDeque<>());
        synchronized (deque) {
            while (!deque.isEmpty() && now - deque.peekFirst() >= RATE_LIMIT_WINDOW_MS) {
                deque.pollFirst();
            }
            if (deque.size() >= MAX_CODES_PER_WINDOW) {
                return false;
            }
            deque.addLast(now);
            return true;
        }
    }

    private void purgeExpiredCodes(long now) {
        bindCodes.entrySet().removeIf(entry -> entry.getValue().isExpired(now));
    }

    private User findUserByChatId(String chatId) {
        return userMapper.selectOne(new QueryWrapper<User>()
                .eq("telegram_chat_id", chatId)
                .last("LIMIT 1"));
    }

    private String randomBase62(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(BASE62.charAt(secureRandom.nextInt(BASE62.length())));
        }
        return sb.toString();
    }

    private static String buildDeepLink(TelegramConfig cfg, String code) {
        String botUsername = trimToEmpty(cfg.getBotUsername());
        if (!botUsername.isEmpty()) {
            return "https://t.me/" + botUsername + "?start=" + code;
        }
        String botUrl = trimToEmpty(cfg.getBotUrl());
        Matcher matcher = SIMPLE_TME_USERNAME.matcher(botUrl);
        if (matcher.matches()) {
            return "https://t.me/" + matcher.group(1) + "?start=" + code;
        }
        return null;
    }

    private static boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }
}
