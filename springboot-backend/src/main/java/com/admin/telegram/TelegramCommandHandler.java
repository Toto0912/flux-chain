package com.admin.telegram;

import com.admin.common.dto.UserPackageDto;
import com.admin.common.utils.ForwardChainTargets;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.ForwardChain;
import com.admin.entity.Node;
import com.admin.entity.TelegramConfig;
import com.admin.entity.User;
import com.admin.mapper.ForwardChainMapper;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.UserMapper;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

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
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class TelegramCommandHandler {

    private static final int ADMIN_NODES_PAGE_SIZE = 8;
    private static final int ADMIN_CHAINS_PAGE_SIZE = 6;
    private static final int ADMIN_USERS_PAGE_SIZE = 8;
    private static final int ADMIN_USER_TUNNELS_PAGE_SIZE = 6;
    private static final int USER_TUNNELS_PAGE_SIZE = 8;
    private static final int USER_FORWARDS_PAGE_SIZE = 6;
    private static final int MAX_MESSAGE_CHARS = 3800;
    private static final long GROUP_ADMIN_CACHE_TTL_MS = 60_000L;
    private static final long BYTES_PER_GB = 1024L * 1024L * 1024L;

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final ConcurrentHashMap<String, CachedGroupAdmin> groupAdminCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> lastUserSearchByChat = new ConcurrentHashMap<>();

    @Autowired
    private TelegramConfigService configService;

    @Autowired
    private TelegramBindService bindService;

    @Autowired
    private TelegramApiClient telegramApiClient;

    @Autowired
    private TelegramNodeMonitorService nodeMonitorService;

    @Autowired
    private NodeMapper nodeMapper;

    @Autowired
    private ForwardChainMapper forwardChainMapper;

    @Autowired
    private UserMapper userMapper;

    private Clock clock = Clock.systemUTC();

    public TelegramCommandHandler() {
    }

    TelegramCommandHandler(TelegramConfigService configService,
                           TelegramBindService bindService,
                           TelegramApiClient telegramApiClient,
                           TelegramNodeMonitorService nodeMonitorService,
                           NodeMapper nodeMapper,
                           ForwardChainMapper forwardChainMapper,
                           UserMapper userMapper,
                           Clock clock) {
        this.configService = configService;
        this.bindService = bindService;
        this.telegramApiClient = telegramApiClient;
        this.nodeMonitorService = nodeMonitorService;
        this.nodeMapper = nodeMapper;
        this.forwardChainMapper = forwardChainMapper;
        this.userMapper = userMapper;
        this.clock = clock;
    }

    private record CachedGroupAdmin(boolean admin, long expiresAtMillis) {
    }

    private record RenderedMessage(String text, JSONObject replyMarkup) {
    }

    public void handleUpdate(String botToken, JSONObject update) {
        if (update == null || botToken == null || botToken.isBlank()) {
            return;
        }
        TelegramConfig cfg = configService.getConfigEntity();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return;
        }

        JSONObject callbackQuery = update.getJSONObject("callback_query");
        if (callbackQuery != null) {
            handleCallback(botToken, cfg, callbackQuery);
            return;
        }

        JSONObject message = update.getJSONObject("message");
        if (message != null) {
            handleMessage(botToken, cfg, message);
        }
    }

    private void handleMessage(String botToken, TelegramConfig cfg, JSONObject message) {
        JSONObject chat = message.getJSONObject("chat");
        if (chat == null || chat.getLong("id") == null) {
            return;
        }
        String chatId = String.valueOf(chat.getLong("id"));
        String chatType = trimToEmpty(chat.getString("type"));
        JSONObject from = message.getJSONObject("from");
        Long fromUserId = from != null ? from.getLong("id") : null;
        String text = trimToEmpty(message.getString("text"));
        if (text.isEmpty()) {
            return;
        }

        String adminChatId = trimToEmpty(cfg.getAdminChatId());
        if (!adminChatId.isEmpty() && chatId.equals(adminChatId)) {
            if ("private".equals(chatType)) {
                dispatchAdminCommand(botToken, cfg, chatId, null, null, text);
            } else if ("group".equals(chatType) || "supergroup".equals(chatType)) {
                if (fromUserId != null && isGroupAdmin(botToken, chatId, fromUserId)) {
                    dispatchAdminCommand(botToken, cfg, chatId, null, null, text);
                }
            }
            return;
        }

        if (!"private".equals(chatType)) {
            return;
        }

        String normalizedCmd = normalizeCommandToken(text, cfg.getBotUsername());
        if (normalizedCmd == null) {
            return;
        }

        if ("/start".equals(normalizedCmd)) {
            String arg = extractCommandArg(text);
            if (arg.startsWith("bind_")) {
                Optional<User> boundUser = bindService.consumeBindCode(arg, chatId);
                if (boundUser.isPresent()) {
                    RenderedMessage welcome = renderUserMenu(boundUser.get(), true);
                    telegramApiClient.sendMessage(botToken, chatId, welcome.text(), welcome.replyMarkup());
                }
                return;
            }
        }

        User user = findActiveNormalUserByChatId(chatId);
        if (user == null) {
            return;
        }
        dispatchUserCommand(botToken, chatId, null, null, user, normalizedCmd);
    }

    private void handleCallback(String botToken, TelegramConfig cfg, JSONObject callbackQuery) {
        String callbackId = callbackQuery.getString("id");
        String data = trimToEmpty(callbackQuery.getString("data"));
        JSONObject message = callbackQuery.getJSONObject("message");
        JSONObject from = callbackQuery.getJSONObject("from");
        Long fromUserId = from != null ? from.getLong("id") : null;
        if (message == null || data.isEmpty()) {
            return;
        }
        JSONObject chat = message.getJSONObject("chat");
        Long messageId = message.getLong("message_id");
        if (chat == null || chat.getLong("id") == null || messageId == null) {
            return;
        }
        String chatId = String.valueOf(chat.getLong("id"));
        String chatType = trimToEmpty(chat.getString("type"));

        String adminChatId = trimToEmpty(cfg.getAdminChatId());
        if (!adminChatId.isEmpty() && chatId.equals(adminChatId)) {
            if ("private".equals(chatType)
                    || (("group".equals(chatType) || "supergroup".equals(chatType))
                    && fromUserId != null && isGroupAdmin(botToken, chatId, fromUserId))) {
                dispatchAdminCallback(botToken, chatId, messageId, callbackId, data);
            }
            return;
        }

        if (!"private".equals(chatType)) {
            return;
        }
        User user = findActiveNormalUserByChatId(chatId);
        if (user == null) {
            return;
        }
        dispatchUserCallback(botToken, chatId, messageId, callbackId, user, data);
    }

    private void dispatchAdminCommand(String botToken, TelegramConfig cfg, String chatId,
                                      Long messageId, String callbackId, String rawText) {
        String cmd = normalizeCommandToken(rawText, cfg.getBotUsername());
        if (cmd == null) {
            return;
        }
        String arg = extractCommandArg(rawText);
        RenderedMessage rendered = switch (cmd) {
            case "/start", "/menu" -> renderAdminMenu();
            case "/nodes" -> renderAdminNodes(1);
            case "/chains" -> renderAdminChains(1);
            case "/users" -> arg.isEmpty() ? renderAdminUsers(1) : renderAdminUserSearch(chatId, arg, 1);
            case "/find", "/search", "/user" -> renderAdminUserSearch(chatId, arg, 1);
            default -> renderAdminMenu();
        };
        deliverResponse(botToken, chatId, messageId, callbackId, rendered);
    }

    private void dispatchAdminCallback(String botToken, String chatId, long messageId,
                                       String callbackId, String data) {
        RenderedMessage rendered;
        if ("cb:adm:menu".equals(data)) {
            rendered = renderAdminMenu();
        } else if (data.startsWith("cb:adm:nodes:")) {
            rendered = renderAdminNodes(parsePage(data.substring("cb:adm:nodes:".length())));
        } else if (data.startsWith("cb:adm:chains:")) {
            rendered = renderAdminChains(parsePage(data.substring("cb:adm:chains:".length())));
        } else if (data.startsWith("cb:adm:users:")) {
            rendered = renderAdminUsers(parsePage(data.substring("cb:adm:users:".length())));
        } else if (data.startsWith("cb:adm:us:")) {
            String keyword = lastUserSearchByChat.get(chatId);
            rendered = hasText(keyword)
                    ? renderAdminUserSearch(chatId, keyword, parsePage(data.substring("cb:adm:us:".length())))
                    : renderAdminUsers(1);
        } else if (data.startsWith("cb:adm:u:")) {
            rendered = handleAdminUserDetailCallback(data.substring("cb:adm:u:".length()));
            if (rendered == null) return;
        } else {
            return;
        }
        deliverResponse(botToken, chatId, messageId, callbackId, rendered);
    }

    private void dispatchUserCommand(String botToken, String chatId, Long messageId,
                                     String callbackId, User user, String cmd) {
        RenderedMessage rendered = switch (cmd) {
            case "/start", "/menu" -> renderUserMenu(user, false);
            case "/account" -> renderUserAccount(user, 1);
            case "/forwards" -> renderUserForwards(user, 1);
            default -> renderUserMenu(user, false);
        };
        deliverResponse(botToken, chatId, messageId, callbackId, rendered);
    }

    private void dispatchUserCallback(String botToken, String chatId, long messageId,
                                      String callbackId, User user, String data) {
        RenderedMessage rendered;
        if ("cb:usr:menu".equals(data)) {
            rendered = renderUserMenu(user, false);
        } else if ("cb:usr:account".equals(data)) {
            rendered = renderUserAccount(user, 1);
        } else if (data.startsWith("cb:usr:account:")) {
            rendered = renderUserAccount(user, parsePage(data.substring("cb:usr:account:".length())));
        } else if (data.startsWith("cb:usr:forwards:")) {
            rendered = renderUserForwards(user, parsePage(data.substring("cb:usr:forwards:".length())));
        } else {
            return;
        }
        deliverResponse(botToken, chatId, messageId, callbackId, rendered);
    }

    private void deliverResponse(String botToken, String chatId, Long messageId,
                                 String callbackId, RenderedMessage rendered) {
        if (messageId != null) {
            telegramApiClient.editMessageText(botToken, chatId, messageId, rendered.text(), rendered.replyMarkup());
            if (callbackId != null) {
                telegramApiClient.answerCallbackQuery(botToken, callbackId, null);
            }
        } else {
            telegramApiClient.sendMessage(botToken, chatId, rendered.text(), rendered.replyMarkup());
        }
    }

    private RenderedMessage renderAdminMenu() {
        String text = "🛠 <b>FluxChain 管理员只读控制台</b>\n"
                + "━━━━━━━━━━━━━━\n"
                + "请选择要查看的系统状态（仅提供只读查询）：\n"
                + "💡 发送 <code>/find 关键词</code> 可按用户名模糊查询用户与权限";
        JSONObject markup = inlineKeyboard(List.of(
                List.of(
                        btn("📡 节点状态", "cb:adm:nodes:1"),
                        btn("⛓ 转发链信息", "cb:adm:chains:1")
                ),
                List.of(
                        btn("👥 用户信息", "cb:adm:users:1")
                )
        ));
        return new RenderedMessage(text, markup);
    }

    private RenderedMessage renderAdminNodes(int requestedPage) {
        List<Node> nodes = nodeMapper.selectList(new QueryWrapper<Node>().orderByAsc("id"));
        if (nodes == null) {
            nodes = Collections.emptyList();
        }
        int total = nodes.size();
        long onlineCount = 0;
        for (Node n : nodes) {
            if (n.getId() != null && isNodeOnline(n.getId())) {
                onlineCount++;
            }
        }
        long offlineCount = total - onlineCount;
        int totalPages = Math.max(1, (int) Math.ceil((double) total / ADMIN_NODES_PAGE_SIZE));
        int page = clampPage(requestedPage, totalPages);
        int fromIdx = (page - 1) * ADMIN_NODES_PAGE_SIZE;
        int toIdx = Math.min(total, fromIdx + ADMIN_NODES_PAGE_SIZE);

        List<String> lines = new ArrayList<>();
        lines.add("📡 <b>节点状态</b>（第 " + page + "/" + totalPages + " 页）");
        lines.add("汇总：共 " + total + " 个 | 🟢 在线 " + onlineCount + " | 🔴 离线 " + offlineCount);
        lines.add("━━━━━━━━━━━━━━");
        if (total == 0) {
            lines.add("暂无节点数据。");
        } else {
            long now = clock.millis();
            for (int i = fromIdx; i < toIdx; i++) {
                Node n = nodes.get(i);
                boolean online = n.getId() != null && isNodeOnline(n.getId());
                String statusIcon = online ? "🟢 在线" : "🔴 离线";
                String name = TelegramConfigService.escapeHtml(Objects.toString(n.getName(), "-"));
                String version = TelegramConfigService.escapeHtml(Objects.toString(n.getVersion(), "-"));
                String ip = TelegramConfigService.escapeHtml(TelegramConfigService.maskIp(n.getServerIp()));
                String ports = (n.getPortSta() != null ? n.getPortSta() : "-") + "-" + (n.getPortEnd() != null ? n.getPortEnd() : "-");
                StringBuilder entry = new StringBuilder();
                entry.append("<b>").append(name).append("</b> · ").append(statusIcon)
                        .append("\nIP: <code>").append(ip).append("</code> | 端口: ").append(ports)
                        .append(" | 版本: ").append(version);
                if (!online && n.getId() != null) {
                    long since = nodeMonitorService != null ? nodeMonitorService.getOfflineSince(n.getId()) : 0L;
                    if (since <= 0L && n.getLastOfflineTime() != null) {
                        since = n.getLastOfflineTime();
                    }
                    if (since > 0L && now >= since) {
                        entry.append("\n离线时长：").append(TelegramNodeMonitorService.formatDuration(now - since));
                    }
                }
                lines.add(entry.toString());
            }
        }
        return new RenderedMessage(joinWithinLimit(lines), paginationMarkup("cb:adm:nodes:", page, totalPages, "cb:adm:menu"));
    }

    private RenderedMessage renderAdminChains(int requestedPage) {
        List<ForwardChain> chains = forwardChainMapper.selectDisplayList();
        if (chains == null) {
            chains = Collections.emptyList();
        }
        List<Node> allNodes = nodeMapper.selectList(new QueryWrapper<Node>().select("id", "name"));
        Map<Long, String> nodeNames = new HashMap<>();
        if (allNodes != null) {
            for (Node n : allNodes) {
                if (n.getId() != null) {
                    nodeNames.put(n.getId(), n.getName());
                }
            }
        }

        int total = chains.size();
        long running = chains.stream().filter(c -> Objects.equals(c.getStatus(), 1)).count();
        long paused = total - running;
        int totalPages = Math.max(1, (int) Math.ceil((double) total / ADMIN_CHAINS_PAGE_SIZE));
        int page = clampPage(requestedPage, totalPages);
        int fromIdx = (page - 1) * ADMIN_CHAINS_PAGE_SIZE;
        int toIdx = Math.min(total, fromIdx + ADMIN_CHAINS_PAGE_SIZE);

        List<String> lines = new ArrayList<>();
        lines.add("⛓ <b>转发链信息</b>（第 " + page + "/" + totalPages + " 页）");
        lines.add("汇总：共 " + total + " 条 | 🟢 运行中 " + running + " | ⏸ 已暂停 " + paused);
        lines.add("━━━━━━━━━━━━━━");
        if (total == 0) {
            lines.add("暂无转发链配置。");
        } else {
            for (int i = fromIdx; i < toIdx; i++) {
                ForwardChain c = chains.get(i);
                boolean isRunning = Objects.equals(c.getStatus(), 1);
                String statusIcon = isRunning ? "🟢 运行中" : "⏸ 已暂停";
                String name = TelegramConfigService.escapeHtml(Objects.toString(c.getName(), "-"));
                String entryNode = TelegramConfigService.escapeHtml(
                        Objects.toString(nodeNames.get(c.getInNodeId()), "未知节点"));
                String targetSummary = summarizeChainTargets(c);
                String pathSummary = summarizeChainPath(c);
                String entry = "<b>" + name + "</b> · " + statusIcon
                        + "\n入口：" + entryNode + ":" + Objects.toString(c.getInPort(), "-")
                        + " → 目标：<code>" + TelegramConfigService.escapeHtml(targetSummary) + "</code>"
                        + "\n策略：" + TelegramConfigService.escapeHtml(Objects.toString(c.getStrategy(), "fifo"))
                        + " | 协议/探测：" + TelegramConfigService.escapeHtml(Objects.toString(c.getProtocol(), "tls"))
                        + "/" + TelegramConfigService.escapeHtml(Objects.toString(c.getProbeMode(), "tcp"))
                        + "\n当前选路：" + pathSummary;
                lines.add(entry);
            }
        }
        return new RenderedMessage(joinWithinLimit(lines), paginationMarkup("cb:adm:chains:", page, totalPages, "cb:adm:menu"));
    }

    private RenderedMessage renderAdminUsers(int requestedPage) {
        List<User> users = userMapper.selectList(new QueryWrapper<User>()
                .ne("role_id", 0)
                .orderByAsc("id"));
        if (users == null) {
            users = Collections.emptyList();
        }
        return renderAdminUserList(users, requestedPage, "👥 <b>用户信息</b>", "cb:adm:users:", "p", null);
    }

    private RenderedMessage renderAdminUserSearch(String chatId, String rawKeyword, int requestedPage) {
        String keyword = trimToEmpty(rawKeyword);
        if (keyword.isEmpty()) {
            String text = "🔍 <b>快速查询用户</b>\n"
                    + "━━━━━━━━━━━━━━\n"
                    + "请发送：<code>/find 用户名关键词</code>（支持模糊匹配）\n"
                    + "示例：<code>/find alice</code>";
            JSONObject markup = inlineKeyboard(List.of(
                    List.of(btn("👥 全部用户", "cb:adm:users:1"), btn("🏠 返回菜单", "cb:adm:menu"))
            ));
            return new RenderedMessage(text, markup);
        }

        List<User> matches = userMapper.selectList(new QueryWrapper<User>()
                .ne("role_id", 0)
                .like("user", keyword)
                .orderByAsc("id"));
        if (matches == null) {
            matches = Collections.emptyList();
        }
        lastUserSearchByChat.put(chatId, keyword);

        if (matches.isEmpty()) {
            String text = "🔍 <b>用户查询结果</b>\n"
                    + "━━━━━━━━━━━━━━\n"
                    + "未找到用户名包含 <code>" + TelegramConfigService.escapeHtml(keyword) + "</code> 的普通用户。";
            JSONObject markup = inlineKeyboard(List.of(
                    List.of(btn("👥 全部用户", "cb:adm:users:1"), btn("🏠 返回菜单", "cb:adm:menu"))
            ));
            return new RenderedMessage(text, markup);
        }

        if (matches.size() == 1 && matches.get(0).getId() != null) {
            return renderAdminUserDetail(matches.get(0).getId(), "p", 1, 1);
        }

        String header = "🔍 <b>用户查询：</b><code>" + TelegramConfigService.escapeHtml(keyword) + "</code>";
        return renderAdminUserList(matches, requestedPage, header, "cb:adm:us:", "s",
                btn("👥 全部用户", "cb:adm:users:1"));
    }

    private RenderedMessage renderAdminUserList(List<User> users, int requestedPage, String titlePrefix,
                                                String pagePrefix, String sourceTag, Map<String, String> extraNavBtn) {
        long now = clock.millis();
        int total = users.size();
        long active = 0;
        long disabled = 0;
        long expired = 0;
        for (User u : users) {
            if (!Objects.equals(u.getStatus(), 1)) {
                disabled++;
            } else if (u.getExpTime() != null && u.getExpTime() > 0 && u.getExpTime() < now) {
                expired++;
            } else {
                active++;
            }
        }
        int totalPages = Math.max(1, (int) Math.ceil((double) total / ADMIN_USERS_PAGE_SIZE));
        int page = clampPage(requestedPage, totalPages);
        int fromIdx = (page - 1) * ADMIN_USERS_PAGE_SIZE;
        int toIdx = Math.min(total, fromIdx + ADMIN_USERS_PAGE_SIZE);

        List<String> lines = new ArrayList<>();
        lines.add(titlePrefix + "（第 " + page + "/" + totalPages + " 页）");
        lines.add("汇总：共 " + total + " 人 | 🟢 正常 " + active + " | 🔴 停用 " + disabled + " | ⌛ 已到期 " + expired);
        lines.add("━━━━━━━━━━━━━━");

        List<List<Map<String, String>>> rows = new ArrayList<>();
        if (total == 0) {
            lines.add("暂无普通用户。");
        } else {
            List<Map<String, String>> currentRow = new ArrayList<>();
            for (int i = fromIdx; i < toIdx; i++) {
                User u = users.get(i);
                String statusText = formatUserStatus(u, now);
                long usedBytes = safeLong(u.getInFlow()) + safeLong(u.getOutFlow());
                String totalFlow = u.getFlow() != null ? u.getFlow() + " GB" : "-";
                String tgBound = hasText(u.getTelegramChatId()) ? "✅" : "➖";
                String expStr = formatExpiry(u.getExpTime());
                String entry = "<b>" + TelegramConfigService.escapeHtml(u.getUser()) + "</b> · " + statusText
                        + " | TG: " + tgBound
                        + "\n流量：" + formatBytes(usedBytes) + " / " + totalFlow
                        + " | 配额：" + Objects.toString(u.getNum(), "0")
                        + " | 到期：" + expStr;
                lines.add(entry);

                if (u.getId() != null) {
                    String label = "👤 " + abbreviateButtonLabel(u.getUser(), 24);
                    currentRow.add(btn(label, "cb:adm:u:" + u.getId() + ":" + sourceTag + ":" + page + ":1"));
                    if (currentRow.size() == 2) {
                        rows.add(currentRow);
                        currentRow = new ArrayList<>();
                    }
                }
            }
            if (!currentRow.isEmpty()) {
                rows.add(currentRow);
            }
            lines.add("💡 点击下方用户名按钮可查看分配的隧道权限详情");
        }

        List<Map<String, String>> navRow = new ArrayList<>();
        if (page > 1) {
            navRow.add(btn("⬅ 上一页", pagePrefix + (page - 1)));
        }
        navRow.add(btn("🔄 刷新", pagePrefix + page));
        if (page < totalPages) {
            navRow.add(btn("下一页 ➡", pagePrefix + (page + 1)));
        }
        rows.add(navRow);

        List<Map<String, String>> bottomRow = new ArrayList<>();
        if (extraNavBtn != null) {
            bottomRow.add(extraNavBtn);
        }
        bottomRow.add(btn("🏠 返回菜单", "cb:adm:menu"));
        rows.add(bottomRow);

        return new RenderedMessage(joinWithinLimit(lines), inlineKeyboard(rows));
    }

    private RenderedMessage handleAdminUserDetailCallback(String suffix) {
        String[] parts = suffix.split(":");
        if (parts.length < 4) {
            return null;
        }
        long userId;
        try {
            userId = Long.parseLong(parts[0]);
        } catch (NumberFormatException e) {
            return null;
        }
        String source = "s".equals(parts[1]) ? "s" : "p";
        int returnPage = parsePage(parts[2]);
        int tunnelPage = parsePage(parts[3]);
        return renderAdminUserDetail(userId, source, returnPage, tunnelPage);
    }

    private RenderedMessage renderAdminUserDetail(long userId, String source, int returnPage, int requestedTunnelPage) {
        User u = userMapper.selectById(userId);
        String backCallback = ("s".equals(source) ? "cb:adm:us:" : "cb:adm:users:") + returnPage;
        if (u == null || Objects.equals(u.getRoleId(), 0)) {
            String text = "👤 <b>用户详情</b>\n━━━━━━━━━━━━━━\n未找到该用户或账号已被删除。";
            JSONObject markup = inlineKeyboard(List.of(
                    List.of(btn("⬅ 返回列表", backCallback), btn("🏠 返回菜单", "cb:adm:menu"))
            ));
            return new RenderedMessage(text, markup);
        }

        long now = clock.millis();
        String statusText = formatUserStatus(u, now);
        long usedBytes = safeLong(u.getInFlow()) + safeLong(u.getOutFlow());
        String totalFlow = u.getFlow() != null ? u.getFlow() + " GB" : "-";
        String resetDay = u.getFlowResetTime() != null && u.getFlowResetTime() > 0
                ? "每月 " + u.getFlowResetTime() + " 日"
                : "不自动重置";
        String tgBound = hasText(u.getTelegramChatId()) ? "✅ 已绑定" : "➖ 未绑定";

        List<UserPackageDto.UserTunnelDetailDto> tunnels = userMapper.getUserTunnelDetails(u.getId().intValue());
        if (tunnels == null) {
            tunnels = Collections.emptyList();
        }
        List<UserPackageDto.UserForwardDetailDto> forwards = userMapper.getUserForwardDetails(u.getId().intValue());
        if (forwards == null) {
            forwards = Collections.emptyList();
        }
        int fwdTotal = forwards.size();
        long fwdRunning = forwards.stream().filter(f -> Objects.equals(f.getStatus(), 1)).count();

        int totalTunnels = tunnels.size();
        int totalPages = Math.max(1, (int) Math.ceil((double) totalTunnels / ADMIN_USER_TUNNELS_PAGE_SIZE));
        int page = clampPage(requestedTunnelPage, totalPages);
        int fromIdx = (page - 1) * ADMIN_USER_TUNNELS_PAGE_SIZE;
        int toIdx = Math.min(totalTunnels, fromIdx + ADMIN_USER_TUNNELS_PAGE_SIZE);

        List<String> lines = new ArrayList<>();
        lines.add("👤 <b>用户与权限详情</b>");
        lines.add("━━━━━━━━━━━━━━");
        lines.add("用户名：<b>" + TelegramConfigService.escapeHtml(u.getUser()) + "</b> · " + statusText);
        lines.add("Telegram：" + tgBound + " | 转发数：" + fwdTotal + "（🟢 " + fwdRunning + " / ⏸ " + (fwdTotal - fwdRunning) + "）");
        lines.add("总流量：" + formatBytes(usedBytes) + " / " + totalFlow + "（重置日：" + resetDay + "）");
        lines.add("转发配额：" + Objects.toString(u.getNum(), "0") + " 条 | 到期：" + formatExpiry(u.getExpTime()));
        lines.add("━━━━━━━━━━━━━━");
        lines.add("🛣 <b>已分配隧道权限（" + totalTunnels + "）</b>" + (totalPages > 1 ? " 第 " + page + "/" + totalPages + " 页" : ""));

        if (totalTunnels == 0) {
            lines.add("暂未分配任何隧道权限。");
        } else {
            for (int i = fromIdx; i < toIdx; i++) {
                UserPackageDto.UserTunnelDetailDto t = tunnels.get(i);
                long tUsed = safeLong(t.getInFlow()) + safeLong(t.getOutFlow());
                String tQuota = t.getFlow() != null ? t.getFlow() + " GB" : "-";
                String billingMode = Integer.valueOf(2).equals(t.getTunnelFlow()) ? "双向" : "单向";
                String speedText;
                if (t.getSpeed() != null && t.getSpeed() > 0) {
                    speedText = hasText(t.getSpeedLimitName())
                            ? TelegramConfigService.escapeHtml(t.getSpeedLimitName()) + " (" + t.getSpeed() + " Mbps)"
                            : t.getSpeed() + " Mbps";
                } else {
                    speedText = "不限速";
                }
                String tReset = t.getFlowResetTime() != null && t.getFlowResetTime() > 0
                        ? "每月 " + t.getFlowResetTime() + " 日"
                        : "不重置";
                lines.add("• <b>" + TelegramConfigService.escapeHtml(Objects.toString(t.getTunnelName(), "未命名隧道")) + "</b>（" + billingMode + "）"
                        + "\n  流量：" + formatBytes(tUsed) + " / " + tQuota
                        + " | 配额：" + Objects.toString(t.getNum(), "0") + " 条"
                        + "\n  限速：" + speedText
                        + " | 重置：" + tReset
                        + " | 到期：" + formatExpiry(t.getExpTime()));
            }
        }

        List<List<Map<String, String>>> rows = new ArrayList<>();
        String detailPrefix = "cb:adm:u:" + userId + ":" + source + ":" + returnPage + ":";
        if (totalPages > 1) {
            List<Map<String, String>> pageRow = new ArrayList<>();
            if (page > 1) {
                pageRow.add(btn("⬅ 上一页", detailPrefix + (page - 1)));
            }
            pageRow.add(btn("🔄 刷新", detailPrefix + page));
            if (page < totalPages) {
                pageRow.add(btn("下一页 ➡", detailPrefix + (page + 1)));
            }
            rows.add(pageRow);
        } else {
            rows.add(List.of(btn("🔄 刷新", detailPrefix + page)));
        }
        rows.add(List.of(btn("⬅ 返回列表", backCallback), btn("🏠 返回菜单", "cb:adm:menu")));

        return new RenderedMessage(joinWithinLimit(lines), inlineKeyboard(rows));
    }

    private static String formatUserStatus(User u, long now) {
        if (!Objects.equals(u.getStatus(), 1)) {
            return "🔴 停用";
        }
        if (u.getExpTime() != null && u.getExpTime() > 0 && u.getExpTime() < now) {
            return "⌛ 已到期";
        }
        return "🟢 正常";
    }

    private static String abbreviateButtonLabel(String raw, int maxChars) {
        String s = Objects.toString(raw, "-");
        return s.length() <= maxChars ? s : s.substring(0, maxChars - 1) + "…";
    }

    private RenderedMessage renderUserMenu(User user, boolean justBound) {
        String prefix = justBound ? "✅ <b>Telegram 账号绑定成功！</b>\n\n" : "";
        String text = prefix
                + "👋 你好，<b>" + TelegramConfigService.escapeHtml(user.getUser()) + "</b>\n"
                + "━━━━━━━━━━━━━━\n"
                + "请选择只读查询功能（仅查看您的个人数据）：";
        JSONObject markup = inlineKeyboard(List.of(
                List.of(
                        btn("👤 我的账号", "cb:usr:account:1"),
                        btn("🔀 我的转发", "cb:usr:forwards:1")
                )
        ));
        return new RenderedMessage(text, markup);
    }

    private RenderedMessage renderUserAccount(User user, int requestedPage) {
        long usedBytes = safeLong(user.getInFlow()) + safeLong(user.getOutFlow());
        String totalFlow = user.getFlow() != null ? user.getFlow() + " GB" : "-";
        String resetDay = user.getFlowResetTime() != null && user.getFlowResetTime() > 0
                ? "每月 " + user.getFlowResetTime() + " 日"
                : "不自动重置";
        String statusText = Objects.equals(user.getStatus(), 1) ? "🟢 正常" : "🔴 停用";

        List<UserPackageDto.UserTunnelDetailDto> tunnels = userMapper.getUserTunnelDetails(user.getId().intValue());
        if (tunnels == null) {
            tunnels = Collections.emptyList();
        }
        int total = tunnels.size();
        int totalPages = Math.max(1, (int) Math.ceil((double) total / USER_TUNNELS_PAGE_SIZE));
        int page = clampPage(requestedPage, totalPages);
        int fromIdx = (page - 1) * USER_TUNNELS_PAGE_SIZE;
        int toIdx = Math.min(total, fromIdx + USER_TUNNELS_PAGE_SIZE);

        List<String> lines = new ArrayList<>();
        lines.add("👤 <b>我的账号信息</b>");
        lines.add("━━━━━━━━━━━━━━");
        lines.add("用户名：<b>" + TelegramConfigService.escapeHtml(user.getUser()) + "</b> (" + statusText + ")");
        lines.add("总流量：" + formatBytes(usedBytes) + " / " + totalFlow + "（重置日：" + resetDay + "）");
        lines.add("转发配额：" + Objects.toString(user.getNum(), "0") + " 条 | 到期：" + formatExpiry(user.getExpTime()));
        lines.add("━━━━━━━━━━━━━━");
        lines.add("🛣 <b>已授权隧道（" + total + "）</b>" + (totalPages > 1 ? " 第 " + page + "/" + totalPages + " 页" : ""));

        if (total == 0) {
            lines.add("暂无已授权隧道。");
        } else {
            for (int i = fromIdx; i < toIdx; i++) {
                UserPackageDto.UserTunnelDetailDto t = tunnels.get(i);
                long tunnelUsed = safeLong(t.getInFlow()) + safeLong(t.getOutFlow());
                String tunnelQuota = t.getFlow() != null ? t.getFlow() + " GB" : "-";
                String speed = t.getSpeed() != null && t.getSpeed() > 0
                        ? t.getSpeed() + " Mbps"
                        : "不限速";
                lines.add("• <b>" + TelegramConfigService.escapeHtml(Objects.toString(t.getTunnelName(), "未命名隧道")) + "</b>"
                        + "\n  流量：" + formatBytes(tunnelUsed) + " / " + tunnelQuota
                        + " | 限速：" + speed
                        + " | 到期：" + formatExpiry(t.getExpTime()));
            }
        }

        JSONObject markup;
        if (totalPages > 1) {
            markup = paginationMarkup("cb:usr:account:", page, totalPages, "cb:usr:menu");
        } else {
            markup = inlineKeyboard(List.of(
                    List.of(
                            btn("🔄 刷新", "cb:usr:account:1"),
                            btn("⬅ 返回菜单", "cb:usr:menu")
                    )
            ));
        }
        return new RenderedMessage(joinWithinLimit(lines), markup);
    }

    private RenderedMessage renderUserForwards(User user, int requestedPage) {
        List<UserPackageDto.UserForwardDetailDto> forwards = userMapper.getUserForwardDetails(user.getId().intValue());
        if (forwards == null) {
            forwards = Collections.emptyList();
        }
        int total = forwards.size();
        long running = forwards.stream().filter(f -> Objects.equals(f.getStatus(), 1)).count();
        long paused = total - running;
        int totalPages = Math.max(1, (int) Math.ceil((double) total / USER_FORWARDS_PAGE_SIZE));
        int page = clampPage(requestedPage, totalPages);
        int fromIdx = (page - 1) * USER_FORWARDS_PAGE_SIZE;
        int toIdx = Math.min(total, fromIdx + USER_FORWARDS_PAGE_SIZE);

        List<String> lines = new ArrayList<>();
        lines.add("🔀 <b>我的转发规则</b>（第 " + page + "/" + totalPages + " 页）");
        lines.add("汇总：共 " + total + " 条 | 🟢 运行中 " + running + " | ⏸ 已暂停 " + paused);
        lines.add("━━━━━━━━━━━━━━");
        if (total == 0) {
            lines.add("您尚未创建任何转发规则。");
        } else {
            for (int i = fromIdx; i < toIdx; i++) {
                UserPackageDto.UserForwardDetailDto f = forwards.get(i);
                String statusIcon = Objects.equals(f.getStatus(), 1) ? "🟢" : "⏸";
                long used = safeLong(f.getInFlow()) + safeLong(f.getOutFlow());
                String targetSummary = summarizeCommaTargets(f.getRemoteAddr());
                lines.add(statusIcon + " <b>" + TelegramConfigService.escapeHtml(Objects.toString(f.getName(), "-")) + "</b>"
                        + "（" + TelegramConfigService.escapeHtml(Objects.toString(f.getTunnelName(), "-")) + "）"
                        + "\n  入口：<code>" + TelegramConfigService.escapeHtml(TelegramConfigService.maskIp(f.getInIp()))
                        + ":" + Objects.toString(f.getInPort(), "-") + "</code>"
                        + " → <code>" + TelegramConfigService.escapeHtml(targetSummary) + "</code>"
                        + "\n  已用流量：" + formatBytes(used));
            }
        }
        return new RenderedMessage(joinWithinLimit(lines), paginationMarkup("cb:usr:forwards:", page, totalPages, "cb:usr:menu"));
    }

    protected boolean isNodeOnline(long nodeId) {
        return WebSocketServer.online(nodeId);
    }

    private boolean isGroupAdmin(String botToken, String chatId, long fromUserId) {
        long now = clock.millis();
        String cacheKey = chatId + ":" + fromUserId;
        CachedGroupAdmin cached = groupAdminCache.get(cacheKey);
        if (cached != null && now < cached.expiresAtMillis()) {
            return cached.admin();
        }
        TelegramApiClient.TelegramApiResult<String> res = telegramApiClient.getChatMember(botToken, chatId, fromUserId);
        if (!res.isOk()) {
            return false;
        }
        String status = trimToEmpty(res.getData());
        boolean isAdmin = "creator".equals(status) || "administrator".equals(status);
        groupAdminCache.put(cacheKey, new CachedGroupAdmin(isAdmin, now + GROUP_ADMIN_CACHE_TTL_MS));
        return isAdmin;
    }

    private User findActiveNormalUserByChatId(String chatId) {
        User user = userMapper.selectOne(new QueryWrapper<User>()
                .eq("telegram_chat_id", chatId)
                .last("LIMIT 1"));
        if (user == null || Objects.equals(user.getRoleId(), 0) || !Objects.equals(user.getStatus(), 1)) {
            return null;
        }
        return user;
    }

    static String normalizeCommandToken(String text, String botUsername) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String firstToken = text.trim().split("\\s+", 2)[0];
        if (!firstToken.startsWith("/")) {
            return firstToken;
        }
        int atIdx = firstToken.indexOf('@');
        if (atIdx < 0) {
            return firstToken.toLowerCase(Locale.ROOT);
        }
        String cmd = firstToken.substring(0, atIdx).toLowerCase(Locale.ROOT);
        String targetBot = firstToken.substring(atIdx + 1);
        if (hasText(botUsername) && !botUsername.trim().equalsIgnoreCase(targetBot)) {
            return null;
        }
        return cmd;
    }

    private static String extractCommandArg(String text) {
        if (text == null) return "";
        String[] parts = text.trim().split("\\s+", 2);
        return parts.length > 1 ? parts[1].trim() : "";
    }

    private static String summarizeChainTargets(ForwardChain chain) {
        try {
            List<String> targets = ForwardChainTargets.effectiveTargets(chain);
            if (targets == null || targets.isEmpty()) {
                return "-";
            }
            if (targets.size() == 1) {
                return TelegramConfigService.maskHostPort(targets.get(0));
            }
            return TelegramConfigService.maskHostPort(targets.get(0)) + " (+" + (targets.size() - 1) + ")";
        } catch (Exception e) {
            return TelegramConfigService.maskIp(chain.getTargetHost()) + ":" + Objects.toString(chain.getTargetPort(), "-");
        }
    }

    private static String summarizeChainPath(ForwardChain chain) {
        try {
            JSONArray paths = JSON.parseArray(chain.getPathsJson());
            if (paths == null || paths.isEmpty()) {
                return "未生成路径";
            }
            int idx = chain.getSelectedPathIndex() != null ? chain.getSelectedPathIndex() : 0;
            if (idx < 0 || idx >= paths.size()) {
                return "路径 #" + (idx + 1);
            }
            JSONObject path = paths.getJSONObject(idx);
            if (path == null) {
                return "路径 #" + (idx + 1);
            }
            boolean avail = Boolean.TRUE.equals(path.getBoolean("available"));
            Double latency = path.getDouble("latencyMs");
            String latencyText = latency != null ? String.format(Locale.ROOT, "%.1f ms", latency) : "未测得";
            return "#" + (idx + 1) + " (" + (avail ? "可用" : "待探测/不可用") + ", " + latencyText + ")";
        } catch (Exception e) {
            return "-";
        }
    }

    private static String summarizeCommaTargets(String remoteAddr) {
        if (!hasText(remoteAddr)) {
            return "-";
        }
        String[] parts = remoteAddr.split("[,\\r\\n]+");
        List<String> nonEmpty = new ArrayList<>();
        for (String p : parts) {
            if (hasText(p)) nonEmpty.add(p.trim());
        }
        if (nonEmpty.isEmpty()) return "-";
        if (nonEmpty.size() == 1) return TelegramConfigService.maskHostPort(nonEmpty.get(0));
        return TelegramConfigService.maskHostPort(nonEmpty.get(0)) + " (+" + (nonEmpty.size() - 1) + ")";
    }

    static String joinWithinLimit(List<String> blocks) {
        StringBuilder sb = new StringBuilder();
        boolean truncated = false;
        for (String block : blocks) {
            if (block == null) continue;
            String sep = sb.isEmpty() ? "" : "\n";
            if (sb.length() + sep.length() + block.length() > MAX_MESSAGE_CHARS - 32) {
                truncated = true;
                break;
            }
            sb.append(sep).append(block);
        }
        if (truncated) {
            sb.append("\n…（内容过长，已安全截断）");
        }
        return sb.toString();
    }

    private static JSONObject paginationMarkup(String prefix, int page, int totalPages, String backCallback) {
        List<List<Map<String, String>>> rows = new ArrayList<>();
        List<Map<String, String>> navRow = new ArrayList<>();
        if (page > 1) {
            navRow.add(btn("⬅ 上一页", prefix + (page - 1)));
        }
        navRow.add(btn("🔄 刷新", prefix + page));
        if (page < totalPages) {
            navRow.add(btn("下一页 ➡", prefix + (page + 1)));
        }
        rows.add(navRow);
        rows.add(List.of(btn("🏠 返回菜单", backCallback)));
        return inlineKeyboard(rows);
    }

    private static JSONObject inlineKeyboard(List<List<Map<String, String>>> rows) {
        JSONObject markup = new JSONObject();
        markup.put("inline_keyboard", rows);
        return markup;
    }

    private static Map<String, String> btn(String text, String callbackData) {
        return Map.of("text", text, "callback_data", callbackData);
    }

    private static int parsePage(String raw) {
        try {
            int p = Integer.parseInt(raw.trim());
            return Math.max(1, p);
        } catch (Exception e) {
            return 1;
        }
    }

    private static int clampPage(int page, int totalPages) {
        return Math.max(1, Math.min(page, totalPages));
    }

    private static String formatExpiry(Long expTime) {
        if (expTime == null || expTime <= 0) {
            return "永久";
        }
        return DATE_FMT.format(Instant.ofEpochMilli(expTime));
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < BYTES_PER_GB) return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (double) BYTES_PER_GB);
    }

    private static long safeLong(Long val) {
        return val == null ? 0L : Math.max(0L, val);
    }

    private static boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }
}
