package com.admin.telegram.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.List;

@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TelegramUserStatusView {
    private boolean enabled;
    private Boolean visibleToUser;
    private String botUrl;
    private String botUsername;
    private Boolean bound;
    private String chatId;
    private Long boundTime;
    private Boolean notifyEnabled;
    private Integer notifyExpireDays;
    private Integer notifyRemainFlowGb;
    private List<TelegramChannelDto> channels;
}
