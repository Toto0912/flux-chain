package com.admin.controller;

import com.admin.common.annotation.RequireRole;
import com.admin.common.aop.LogAnnotation;
import com.admin.common.lang.R;
import com.admin.telegram.TelegramBindService;
import com.admin.telegram.TelegramConfigService;
import com.admin.telegram.TelegramUserNotifyService;
import com.admin.telegram.dto.TelegramAdminConfigUpdateRequest;
import com.admin.telegram.dto.TelegramBindRequest;
import com.admin.telegram.dto.TelegramTestRequest;
import com.admin.telegram.dto.TelegramUserNotifyUpdateRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;

@RestController
@CrossOrigin
@RequestMapping("/api/v1/telegram")
public class TelegramController {

    @Autowired
    private TelegramConfigService telegramConfigService;

    @Autowired
    private TelegramBindService telegramBindService;

    @Autowired
    private TelegramUserNotifyService telegramUserNotifyService;

    @RequireRole
    @LogAnnotation
    @PostMapping("/admin/config")
    public R getAdminConfig() {
        return R.ok(telegramConfigService.getAdminConfigView());
    }

    @RequireRole
    @LogAnnotation
    @PostMapping("/admin/config/update")
    public R updateAdminConfig(@RequestBody TelegramAdminConfigUpdateRequest req) {
        return telegramConfigService.updateAdminConfig(req);
    }

    @RequireRole
    @LogAnnotation
    @PostMapping("/admin/test")
    public R testNotification(@RequestBody(required = false) TelegramTestRequest req) {
        String target = req != null ? req.getTarget() : "admin";
        return telegramConfigService.sendTestNotification(target);
    }

    @LogAnnotation
    @PostMapping("/status")
    public R getStatus(HttpServletRequest request) {
        Long userId = readUserId(request);
        Integer roleId = readRoleId(request);
        if (userId == null || roleId == null) {
            return R.err(401, "未登录或token已过期");
        }
        return telegramBindService.getUserStatus(userId, roleId);
    }

    @LogAnnotation
    @PostMapping("/bind-code")
    public R createBindCode(HttpServletRequest request) {
        Long userId = readUserId(request);
        Integer roleId = readRoleId(request);
        if (userId == null || roleId == null) {
            return R.err(401, "未登录或token已过期");
        }
        return telegramBindService.createBindCode(userId, roleId);
    }

    @LogAnnotation
    @PostMapping("/bind")
    public R bindChatId(@RequestBody(required = false) TelegramBindRequest req, HttpServletRequest request) {
        Long userId = readUserId(request);
        Integer roleId = readRoleId(request);
        if (userId == null || roleId == null) {
            return R.err(401, "未登录或token已过期");
        }
        String chatId = req != null ? req.getChatId() : null;
        return telegramBindService.manualBind(userId, roleId, chatId);
    }

    @LogAnnotation
    @PostMapping("/unbind")
    public R unbind(HttpServletRequest request) {
        Long userId = readUserId(request);
        Integer roleId = readRoleId(request);
        if (userId == null || roleId == null) {
            return R.err(401, "未登录或token已过期");
        }
        return telegramBindService.unbind(userId, roleId);
    }

    @LogAnnotation
    @PostMapping("/notify/update")
    public R updateUserNotify(@RequestBody(required = false) TelegramUserNotifyUpdateRequest req,
                              HttpServletRequest request) {
        Long userId = readUserId(request);
        Integer roleId = readRoleId(request);
        if (userId == null || roleId == null) {
            return R.err(401, "未登录或token已过期");
        }
        return telegramUserNotifyService.updateNotifySettings(userId, roleId, req);
    }

    @LogAnnotation
    @PostMapping("/notify/test")
    public R testUserNotify(HttpServletRequest request) {
        Long userId = readUserId(request);
        Integer roleId = readRoleId(request);
        if (userId == null || roleId == null) {
            return R.err(401, "未登录或token已过期");
        }
        return telegramUserNotifyService.sendTestNotification(userId, roleId);
    }

    private static Long readUserId(HttpServletRequest request) {
        Object attr = request.getAttribute("authenticatedUserId");
        return attr instanceof Number n ? n.longValue() : null;
    }

    private static Integer readRoleId(HttpServletRequest request) {
        Object attr = request.getAttribute("authenticatedRole");
        return attr instanceof Number n ? n.intValue() : null;
    }
}
