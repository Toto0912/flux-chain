package com.admin.telegram.dto;

import lombok.Data;

import java.util.List;

@Data
public class TelegramAdminConfigView {
    private boolean enabled;
    private boolean tokenConfigured;
    private String botTokenMask;
    private String botUsername;
    private String botUrl;
    private String adminChatId;
    private String alertChatId;
    private boolean nodeAlertEnabled;
    private int nodeOfflineMinutes;
    private List<TelegramChannelDto> channels;
}
