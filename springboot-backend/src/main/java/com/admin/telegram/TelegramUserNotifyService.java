package com.admin.telegram;

import com.admin.common.lang.R;
import com.admin.entity.TelegramConfig;
import com.admin.entity.User;
import com.admin.entity.ViteConfig;
import com.admin.mapper.UserMapper;
import com.admin.service.ViteConfigService;
import com.admin.telegram.dto.TelegramUserNotifyUpdateRequest;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class TelegramUserNotifyService {

    public static final int DEFAULT_EXPIRE_DAYS = 3;
    public static final int DEFAULT_REMAIN_FLOW_GB = 5;
    public static final int MAX_EXPIRE_DAYS = 365;
    public static final int MAX_REMAIN_FLOW_GB = 10000;
    public static final long TEST_RATE_LIMIT_MS = 15_000L;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private final ConcurrentHashMap<Long, Long> lastTestSentAt = new ConcurrentHashMap<>();
    private final Clock clock;
    private final TelegramConfigService configService;
    private final UserMapper userMapper;
    private final ViteConfigService viteConfigService;
    private final TelegramApiClient telegramApiClient;
    private final TelegramReminderPlans plans;

    public TelegramUserNotifyService(TelegramConfigService configService, UserMapper userMapper,
                                     TelegramReminderPlans plans, ViteConfigService viteConfigService,
                                     TelegramApiClient telegramApiClient, Clock clock) {
        this.configService = configService;
        this.userMapper = userMapper;
        this.plans = plans;
        this.viteConfigService = viteConfigService;
        this.telegramApiClient = telegramApiClient;
        this.clock = clock;
    }

    @org.springframework.transaction.annotation.Transactional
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
        User user = userMapper.selectOne(new QueryWrapper<User>().eq("id",userId).last("FOR UPDATE"));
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
            if (rawDays != null && (rawDays < 1 || rawDays > MAX_EXPIRE_DAYS)) {
                return R.err("到期时间提醒阈值必须为 1 到 " + MAX_EXPIRE_DAYS + " 之间的整数（天）");
            }
            if (rawFlow != null && (rawFlow < 1 || rawFlow > MAX_REMAIN_FLOW_GB)) {
                return R.err("剩余流量提醒阈值必须为 1 到 " + MAX_REMAIN_FLOW_GB + " 之间的整数（GB）");
            }
        }

        int expireDays = rawDays == null
                ? DEFAULT_EXPIRE_DAYS
                : (rawDays >= 1 && rawDays <= MAX_EXPIRE_DAYS ? rawDays : effectiveExpireDays(user));
        int remainFlowGb = rawFlow == null
                ? DEFAULT_REMAIN_FLOW_GB
                : (rawFlow >= 1 && rawFlow <= MAX_REMAIN_FLOW_GB ? rawFlow : effectiveRemainFlowGb(user));

        if (Objects.equals(user.getTelegramNotifyEnabled(), enabled)
                && Objects.equals(user.getTelegramNotifyExpireDays(), expireDays)
                && Objects.equals(user.getTelegramNotifyRemainFlowGb(), remainFlowGb)) {
            return R.ok("通知与提醒设置已保存");
        }
        userMapper.update(null, new UpdateWrapper<User>()
                .eq("id", userId)
                .set("telegram_notify_enabled", enabled)
                .set("telegram_notify_expire_days", expireDays)
                .set("telegram_notify_remain_flow_gb", remainFlowGb));

        if (enabled) {
            boolean enabling = !Boolean.TRUE.equals(user.getTelegramNotifyEnabled());
            plans.reconcileOwner(userId, enabling || remainFlowGb != effectiveRemainFlowGb(user),
                    enabling || expireDays != effectiveExpireDays(user));
        }
        else plans.suspend(userId, null, false);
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

        Long blockedEpoch=plans.blockedCredentialEpoch(cfg.getBotTokenEnc());
        TelegramApiClient.TelegramApiResult<JSONObject> res =
                telegramApiClient.sendMessage(token, user.getTelegramChatId().trim(), html, null);
        if (res.isOk()) {
            if(blockedEpoch!=null) plans.restoreCredential(blockedEpoch,cfg.getBotTokenEnc());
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

    private static boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
