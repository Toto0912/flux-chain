package com.admin.telegram.dto;

import lombok.Data;

@Data
public class TelegramUserNotifyUpdateRequest {
    private Boolean notifyEnabled;
    private Integer notifyExpireDays;
    private Integer notifyRemainFlowGb;
}
