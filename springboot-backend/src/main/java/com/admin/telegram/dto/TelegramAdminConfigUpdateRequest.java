package com.admin.telegram.dto;

import lombok.Data;

import java.util.List;

@Data
public class TelegramAdminConfigUpdateRequest {
    private Boolean enabled;
    private String botToken;
    private String botUrl;
    private String adminChatId;
    private String alertChatId;
    private Boolean nodeAlertEnabled;
    private Integer nodeOfflineMinutes;
    private List<TelegramChannelDto> channels;
}
