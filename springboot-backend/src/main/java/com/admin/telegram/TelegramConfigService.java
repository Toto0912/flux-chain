package com.admin.telegram;

import com.admin.common.lang.R;
import com.admin.common.utils.AESCrypto;
import com.admin.entity.TelegramConfig;
import com.admin.entity.User;
import com.admin.entity.ViteConfig;
import com.admin.mapper.TelegramConfigMapper;
import com.admin.mapper.UserMapper;
import com.admin.service.ViteConfigService;
import com.admin.telegram.dto.TelegramAdminConfigUpdateRequest;
import com.admin.telegram.dto.TelegramAdminConfigView;
import com.admin.telegram.dto.TelegramChannelDto;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

@Slf4j
@Service
public class TelegramConfigService {

    public static final int CONFIG_ROW_ID = 1;
    public static final int DEFAULT_OFFLINE_MINUTES = 5;
    public static final int MAX_CHANNELS = 20;

    public static final Pattern TOKEN_PATTERN = Pattern.compile("^\\d{5,16}:[A-Za-z0-9_-]{20,128}$");
    public static final Pattern ADMIN_CHAT_ID_PATTERN = Pattern.compile("^-?[1-9]\\d{4,19}$");
    public static final Pattern USER_CHAT_ID_PATTERN = Pattern.compile("^[1-9]\\d{4,19}$");
    public static final Pattern TELEGRAM_URL_PATTERN = Pattern.compile("^(https://t\\.me/|tg://)[A-Za-z0-9_/+?=&.-]{1,200}$");
    private static final Pattern IPV4_PATTERN = Pattern.compile("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$");
    private static final Pattern IPV6_PATTERN = Pattern.compile("^[0-9a-fA-F:]+$");

    private static final String KEY_PREFIX = "fluxchain-telegram-token:";
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    @Autowired
    private TelegramConfigMapper telegramConfigMapper;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private ViteConfigService viteConfigService;

    @Autowired
    private TelegramApiClient telegramApiClient;

    @Autowired(required = false)
    @Lazy
    private TelegramBotRunner telegramBotRunner;

    @Autowired(required = false)
    @Lazy
    private TelegramNodeMonitorService telegramNodeMonitorService;

    @Value("${jwt-secret:}")
    private String jwtSecret;

    private volatile AESCrypto aesCrypto;
    private volatile TelegramConfig cachedConfig;

    public TelegramConfigService() {
    }

    TelegramConfigService(TelegramConfigMapper telegramConfigMapper,
                          UserMapper userMapper,
                          ViteConfigService viteConfigService,
                          TelegramApiClient telegramApiClient,
                          String jwtSecret) {
        this.telegramConfigMapper = telegramConfigMapper;
        this.userMapper = userMapper;
        this.viteConfigService = viteConfigService;
        this.telegramApiClient = telegramApiClient;
        this.jwtSecret = jwtSecret;
    }

    public synchronized TelegramConfig getConfigEntity() {
        if (cachedConfig != null) {
            return copyConfig(cachedConfig);
        }
        TelegramConfig fromDb = telegramConfigMapper != null ? telegramConfigMapper.selectById(CONFIG_ROW_ID) : null;
        if (fromDb == null) {
            fromDb = defaultDisabledConfig();
        }
        cachedConfig = normalizeDefaults(fromDb);
        return copyConfig(cachedConfig);
    }

    public TelegramAdminConfigView getAdminConfigView() {
        TelegramConfig cfg = getConfigEntity();
        TelegramAdminConfigView view = new TelegramAdminConfigView();
        view.setEnabled(Boolean.TRUE.equals(cfg.getEnabled()));
        boolean hasToken = hasText(cfg.getBotTokenEnc());
        view.setTokenConfigured(hasToken);
        view.setBotTokenMask(hasToken ? Objects.toString(cfg.getBotTokenMask(), "") : "");
        view.setBotUsername(Objects.toString(cfg.getBotUsername(), ""));
        view.setBotUrl(Objects.toString(cfg.getBotUrl(), ""));
        view.setAdminChatId(Objects.toString(cfg.getAdminChatId(), ""));
        view.setAlertChatId(Objects.toString(cfg.getAlertChatId(), ""));
        view.setNodeAlertEnabled(Boolean.TRUE.equals(cfg.getNodeAlertEnabled()));
        view.setNodeOfflineMinutes(cfg.getNodeOfflineMinutes() != null ? cfg.getNodeOfflineMinutes() : DEFAULT_OFFLINE_MINUTES);
        view.setChannels(parseChannels(cfg.getChannelsJson()));
        return view;
    }

    public synchronized R updateAdminConfig(TelegramAdminConfigUpdateRequest req) {
        if (req == null) {
            return R.err("请求参数不能为空");
        }
        TelegramConfig existing = telegramConfigMapper.selectById(CONFIG_ROW_ID);
        if (existing == null) {
            existing = defaultDisabledConfig();
        }

        boolean enabled = Boolean.TRUE.equals(req.getEnabled());
        String newToken = trimToEmpty(req.getBotToken());
        String adminChatId = trimToEmpty(req.getAdminChatId());
        String alertChatId = trimToEmpty(req.getAlertChatId());
        String botUrl = normalizeTelegramUrl(req.getBotUrl());
        boolean nodeAlertEnabled = Boolean.TRUE.equals(req.getNodeAlertEnabled());
        int offlineMinutes = req.getNodeOfflineMinutes() != null ? req.getNodeOfflineMinutes() : DEFAULT_OFFLINE_MINUTES;

        if (!newToken.isEmpty() && !TOKEN_PATTERN.matcher(newToken).matches()) {
            return R.err("Bot Token 格式不正确（示例：123456789:AA...）");
        }

        String tokenEnc = existing.getBotTokenEnc();
        String tokenMask = existing.getBotTokenMask();
        String botUsername = trimToEmpty(existing.getBotUsername());
        boolean tokenChanged = false;
        String plainToken;

        if (!newToken.isEmpty()) {
            tokenEnc = getCrypto().encrypt(newToken);
            tokenMask = maskToken(newToken);
            plainToken = newToken;
            tokenChanged = true;
            botUsername = "";
        } else {
            plainToken = decryptBotToken(existing);
        }

        if (enabled) {
            if (!hasText(tokenEnc) || !hasText(plainToken)) {
                return R.err("开启 Telegram Bot 时必须填写 Bot Token");
            }
            if (!ADMIN_CHAT_ID_PATTERN.matcher(adminChatId).matches()) {
                return R.err("请填写有效的管理员 Chat ID（私聊为正整数，群组/频道为负整数）");
            }
            if (!botUrl.isEmpty() && !isValidTelegramUrl(botUrl)) {
                return R.err("Telegram 机器人链接必须以 https://t.me/ 或 tg:// 开头");
            }
        } else {
            if (!adminChatId.isEmpty() && !ADMIN_CHAT_ID_PATTERN.matcher(adminChatId).matches()) {
                return R.err("管理员 Chat ID 格式不正确");
            }
            if (!botUrl.isEmpty() && !isValidTelegramUrl(botUrl)) {
                return R.err("Telegram 机器人链接必须以 https://t.me/ 或 tg:// 开头");
            }
        }

        if (!alertChatId.isEmpty() && !ADMIN_CHAT_ID_PATTERN.matcher(alertChatId).matches()) {
            return R.err("告警通知目标 Chat ID 格式不正确");
        }

        if (enabled && nodeAlertEnabled && (offlineMinutes < 1 || offlineMinutes > 1440)) {
            return R.err("离线告警阈值必须为 1 到 1440 之间的整数（分钟）");
        }
        if (offlineMinutes < 1 || offlineMinutes > 1440) {
            offlineMinutes = DEFAULT_OFFLINE_MINUTES;
        }

        List<TelegramChannelDto> cleanedChannels = new ArrayList<>();
        String channelErr = validateAndCleanChannels(req.getChannels(), cleanedChannels);
        if (channelErr != null) {
            return R.err(channelErr);
        }

        if (!adminChatId.isEmpty()) {
            User conflict = findBoundUserByChatId(adminChatId);
            if (conflict != null) {
                return R.err("管理员 Chat ID 已被普通用户「" + conflict.getUser() + "」绑定，请先解除该用户绑定后再保存");
            }
        }
        if (!alertChatId.isEmpty()) {
            User conflict = findBoundUserByChatId(alertChatId);
            if (conflict != null) {
                return R.err("告警通知目标 Chat ID 已被普通用户「" + conflict.getUser() + "」绑定，请先解除该用户绑定后再保存");
            }
        }

        String getMeWarning = null;
        if (enabled && (tokenChanged || botUsername.isEmpty() || botUrl.isEmpty())) {
            TelegramApiClient.TelegramApiResult<JSONObject> meRes = telegramApiClient.getMe(plainToken);
            if (meRes.isOk() && meRes.getData() != null) {
                String fetchedUsername = trimToEmpty(meRes.getData().getString("username"));
                if (!fetchedUsername.isEmpty()) {
                    botUsername = fetchedUsername;
                    if (botUrl.isEmpty()) {
                        botUrl = "https://t.me/" + fetchedUsername;
                    }
                }
            } else {
                getMeWarning = "配置已保存，但校验 Bot Token 时未能连接 Telegram（"
                        + Objects.toString(meRes.getDescription(), "请检查网络或 Token") + "）";
            }
        }

        if (enabled && botUrl.isEmpty()) {
            return R.err("请填写有效的 Telegram 机器人链接（以 https://t.me/ 或 tg:// 开头）");
        }

        TelegramConfig toSave = new TelegramConfig();
        toSave.setId(CONFIG_ROW_ID);
        toSave.setEnabled(enabled);
        toSave.setBotTokenEnc(tokenEnc);
        toSave.setBotTokenMask(tokenMask);
        toSave.setBotUsername(botUsername);
        toSave.setBotUrl(botUrl);
        toSave.setAdminChatId(adminChatId);
        toSave.setAlertChatId(alertChatId);
        toSave.setNodeAlertEnabled(nodeAlertEnabled);
        toSave.setNodeOfflineMinutes(offlineMinutes);
        toSave.setChannelsJson(JSON.toJSONString(cleanedChannels));
        toSave.setUpdatedTime(System.currentTimeMillis());

        TelegramConfig currentInDb = telegramConfigMapper.selectById(CONFIG_ROW_ID);
        if (currentInDb == null) {
            telegramConfigMapper.insert(toSave);
        } else {
            telegramConfigMapper.updateById(toSave);
        }
        cachedConfig = copyConfig(toSave);

        if (telegramBotRunner != null) {
            telegramBotRunner.reload();
        }
        if (telegramNodeMonitorService != null) {
            telegramNodeMonitorService.onConfigChanged();
        }
        return R.ok(getMeWarning != null ? getMeWarning : "Telegram Bot 配置已保存");
    }

    public synchronized void updateBotUsernameIfChanged(String username) {
        String cleaned = trimToEmpty(username);
        if (cleaned.isEmpty()) {
            return;
        }
        TelegramConfig current = getConfigEntity();
        if (cleaned.equals(current.getBotUsername())) {
            return;
        }
        TelegramConfig dbRow = telegramConfigMapper.selectById(CONFIG_ROW_ID);
        if (dbRow == null) {
            return;
        }
        dbRow.setBotUsername(cleaned);
        if (!hasText(dbRow.getBotUrl())) {
            dbRow.setBotUrl("https://t.me/" + cleaned);
        }
        dbRow.setUpdatedTime(System.currentTimeMillis());
        telegramConfigMapper.updateById(dbRow);
        cachedConfig = copyConfig(dbRow);
    }

    public R sendTestNotification(String target) {
        TelegramConfig cfg = getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return R.err("请先开启 Telegram Bot 并保存配置");
        }
        String token = decryptBotToken(cfg);
        if (!hasText(token)) {
            return R.err("Bot Token 未配置或解密失败");
        }
        boolean useAlert = "alert".equalsIgnoreCase(trimToEmpty(target));
        String targetChatId = useAlert && hasText(cfg.getAlertChatId())
                ? cfg.getAlertChatId().trim()
                : trimToEmpty(cfg.getAdminChatId());
        if (targetChatId.isEmpty()) {
            return R.err("目标 Chat ID 未配置");
        }

        String appName = resolveAppName();
        String nowStr = TIME_FMT.format(Instant.now());
        String targetLabel = useAlert && hasText(cfg.getAlertChatId()) ? "告警通知目标" : "管理员目标";
        String html = "✅ <b>" + escapeHtml(appName) + " Telegram 测试消息</b>\n"
                + "━━━━━━━━━━━━━━\n"
                + "发送目标：" + targetLabel + " (<code>" + escapeHtml(targetChatId) + "</code>)\n"
                + "服务器时间：" + nowStr + "\n"
                + "状态：连接正常";

        TelegramApiClient.TelegramApiResult<JSONObject> result =
                telegramApiClient.sendMessage(token, targetChatId, html, null);
        if (result.isOk()) {
            return R.ok("测试消息发送成功（目标 Chat ID: " + targetChatId + "）");
        }
        return R.err(translateSendError(result));
    }

    public String decryptBotToken(TelegramConfig cfg) {
        if (cfg == null || !hasText(cfg.getBotTokenEnc())) {
            return null;
        }
        try {
            return getCrypto().decryptString(cfg.getBotTokenEnc());
        } catch (Exception e) {
            log.warn("解密 Telegram Bot Token 失败: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    public List<TelegramChannelDto> parseChannels(String channelsJson) {
        if (!hasText(channelsJson)) {
            return Collections.emptyList();
        }
        try {
            List<TelegramChannelDto> raw = JSON.parseArray(channelsJson, TelegramChannelDto.class);
            if (raw == null) {
                return Collections.emptyList();
            }
            List<TelegramChannelDto> valid = new ArrayList<>();
            for (TelegramChannelDto item : raw) {
                if (item == null) continue;
                String name = trimToEmpty(item.getName());
                String url = normalizeTelegramUrl(item.getUrl());
                if (!name.isEmpty() && isValidTelegramUrl(url)) {
                    valid.add(new TelegramChannelDto(name, url));
                }
            }
            return valid;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    public String resolveAlertChatId(TelegramConfig cfg) {
        if (cfg == null) {
            return "";
        }
        if (hasText(cfg.getAlertChatId())) {
            return cfg.getAlertChatId().trim();
        }
        return trimToEmpty(cfg.getAdminChatId());
    }

    public static String normalizeTelegramUrl(String raw) {
        String trimmed = trimToEmpty(raw);
        if (trimmed.regionMatches(true, 0, "http://t.me/", 0, "http://t.me/".length())) {
            return "https://t.me/" + trimmed.substring("http://t.me/".length());
        }
        if (trimmed.regionMatches(true, 0, "https://t.me/", 0, "https://t.me/".length())) {
            return "https://t.me/" + trimmed.substring("https://t.me/".length());
        }
        if (trimmed.regionMatches(true, 0, "tg://", 0, "tg://".length())) {
            return "tg://" + trimmed.substring("tg://".length());
        }
        return trimmed;
    }

    public static boolean isValidTelegramUrl(String url) {
        return url != null && TELEGRAM_URL_PATTERN.matcher(url).matches();
    }

    public static String maskToken(String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        String trimmed = token.trim();
        int colonIdx = trimmed.indexOf(':');
        String prefix;
        if (colonIdx > 0) {
            prefix = trimmed.substring(0, Math.min(colonIdx + 3, trimmed.length()));
        } else {
            prefix = trimmed.substring(0, Math.min(6, trimmed.length()));
        }
        String suffix = trimmed.length() > 4 ? trimmed.substring(trimmed.length() - 4) : "";
        return prefix + "***" + suffix;
    }

    public static String escapeHtml(String input) {
        if (input == null) {
            return "";
        }
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    public static String maskIp(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        String[] parts = raw.split("[,\\r\\n]+");
        List<String> masked = new ArrayList<>();
        for (String part : parts) {
            String trimmed = trimToEmpty(part);
            if (!trimmed.isEmpty()) {
                masked.add(maskSingleIp(trimmed));
            }
        }
        return masked.isEmpty() ? "-" : String.join(", ", masked);
    }

    public static String maskHostPort(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return "-";
        }
        String trimmed = endpoint.trim();
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf("]:");
            if (close > 0) {
                String hostPart = trimmed.substring(0, close + 1);
                String portPart = trimmed.substring(close + 2);
                return maskSingleIp(hostPart) + ":" + portPart;
            }
            return maskSingleIp(trimmed);
        }
        int firstColon = trimmed.indexOf(':');
        if (firstColon > 0 && firstColon == trimmed.lastIndexOf(':')) {
            String hostPart = trimmed.substring(0, firstColon);
            String portPart = trimmed.substring(firstColon + 1);
            return maskSingleIp(hostPart) + ":" + portPart;
        }
        return maskIp(trimmed);
    }

    private static String maskSingleIp(String token) {
        boolean bracketed = token.startsWith("[") && token.endsWith("]") && token.length() > 2;
        String core = bracketed ? token.substring(1, token.length() - 1) : token;
        String result;
        if (IPV4_PATTERN.matcher(core).matches()) {
            String[] octets = core.split("\\.");
            result = octets[0] + "." + octets[1] + ".*.*";
        } else if (core.contains(":") && IPV6_PATTERN.matcher(core).matches()) {
            if (core.startsWith("::")) {
                result = "::*:*";
            } else {
                String[] segments = core.split(":", -1);
                if (segments.length >= 2 && !segments[0].isEmpty() && !segments[1].isEmpty()) {
                    result = segments[0] + ":" + segments[1] + ":*:*";
                } else if (segments.length >= 1 && !segments[0].isEmpty()) {
                    result = segments[0] + "::*:*";
                } else {
                    result = "*:*:*";
                }
            }
        } else {
            result = maskDomain(core);
        }
        return bracketed ? "[" + result + "]" : result;
    }

    private static String maskDomain(String domain) {
        String s = domain.endsWith(".") ? domain.substring(0, domain.length() - 1) : domain;
        if (s.isEmpty() || "-".equals(s)) {
            return domain;
        }
        String[] parts = s.split("\\.");
        if (parts.length == 1) {
            return s.length() <= 2 ? "*" : s.substring(0, 2) + "*";
        }
        String first = parts[0];
        String suffix = parts[parts.length - 1];
        if (first.length() <= 2) {
            return "*." + suffix;
        }
        if (parts.length == 2) {
            return first.substring(0, 2) + "*." + suffix;
        }
        return first.substring(0, 2) + "*.*." + suffix;
    }

    private String validateAndCleanChannels(List<TelegramChannelDto> input, List<TelegramChannelDto> out) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        Set<String> seenUrls = new LinkedHashSet<>();
        for (int i = 0; i < input.size(); i++) {
            TelegramChannelDto ch = input.get(i);
            if (ch == null) continue;
            String name = trimToEmpty(ch.getName());
            String url = normalizeTelegramUrl(ch.getUrl());
            if (name.isEmpty() && url.isEmpty()) {
                continue;
            }
            if (name.isEmpty() || name.length() > 40) {
                return "第 " + (i + 1) + " 条官方频道名称需为 1–40 个字符";
            }
            if (url.isEmpty() || !isValidTelegramUrl(url)) {
                return "第 " + (i + 1) + " 条官方频道链接必须以 https://t.me/ 或 tg:// 开头";
            }
            if (!seenUrls.add(url)) {
                return "官方频道链接重复：" + url;
            }
            out.add(new TelegramChannelDto(name, url));
        }
        if (out.size() > MAX_CHANNELS) {
            return "官方频道最多支持配置 " + MAX_CHANNELS + " 条";
        }
        return null;
    }

    private User findBoundUserByChatId(String chatId) {
        return userMapper.selectOne(new QueryWrapper<User>()
                .eq("telegram_chat_id", chatId)
                .last("LIMIT 1"));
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

    private static String translateSendError(TelegramApiClient.TelegramApiResult<?> res) {
        Integer code = res.getErrorCode();
        String desc = Objects.toString(res.getDescription(), "");
        if (Integer.valueOf(401).equals(code)) {
            return "Bot Token 无效或已被吊销（401 Unauthorized）";
        }
        if (Integer.valueOf(403).equals(code)) {
            return "发送被拒绝（403）：请先向机器人发送 /start，或确认机器人已被加入目标群组/设为频道管理员";
        }
        if (Integer.valueOf(400).equals(code)) {
            return "发送失败（400）：目标 Chat ID 不存在或机器人无权发言（" + desc + "）";
        }
        return "发送测试消息失败：" + (desc.isEmpty() ? "请检查服务器网络与 Telegram 连通性" : desc);
    }

    private AESCrypto getCrypto() {
        AESCrypto current = aesCrypto;
        if (current == null) {
            synchronized (this) {
                current = aesCrypto;
                if (current == null) {
                    String secret = jwtSecret != null && !jwtSecret.isEmpty() ? jwtSecret : "default-fallback-secret";
                    current = new AESCrypto(KEY_PREFIX + secret);
                    aesCrypto = current;
                }
            }
        }
        return current;
    }

    private static TelegramConfig defaultDisabledConfig() {
        TelegramConfig cfg = new TelegramConfig();
        cfg.setId(CONFIG_ROW_ID);
        cfg.setEnabled(false);
        cfg.setNodeAlertEnabled(false);
        cfg.setNodeOfflineMinutes(DEFAULT_OFFLINE_MINUTES);
        cfg.setChannelsJson("[]");
        cfg.setUpdatedTime(0L);
        return cfg;
    }

    private static TelegramConfig normalizeDefaults(TelegramConfig cfg) {
        if (cfg.getId() == null) cfg.setId(CONFIG_ROW_ID);
        if (cfg.getEnabled() == null) cfg.setEnabled(false);
        if (cfg.getNodeAlertEnabled() == null) cfg.setNodeAlertEnabled(false);
        if (cfg.getNodeOfflineMinutes() == null || cfg.getNodeOfflineMinutes() < 1) {
            cfg.setNodeOfflineMinutes(DEFAULT_OFFLINE_MINUTES);
        }
        return cfg;
    }

    private static TelegramConfig copyConfig(TelegramConfig src) {
        TelegramConfig copy = new TelegramConfig();
        copy.setId(src.getId());
        copy.setEnabled(src.getEnabled());
        copy.setBotTokenEnc(src.getBotTokenEnc());
        copy.setBotTokenMask(src.getBotTokenMask());
        copy.setBotUsername(src.getBotUsername());
        copy.setBotUrl(src.getBotUrl());
        copy.setAdminChatId(src.getAdminChatId());
        copy.setAlertChatId(src.getAlertChatId());
        copy.setNodeAlertEnabled(src.getNodeAlertEnabled());
        copy.setNodeOfflineMinutes(src.getNodeOfflineMinutes());
        copy.setChannelsJson(src.getChannelsJson());
        copy.setUpdatedTime(src.getUpdatedTime());
        return copy;
    }

    private static boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }
}
