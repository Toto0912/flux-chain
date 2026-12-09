package com.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;

@Data
@TableName("telegram_config")
public class TelegramConfig implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.INPUT)
    private Integer id;

    private Boolean enabled;

    private String botTokenEnc;

    private String botTokenMask;

    private String botUsername;

    private String botUrl;

    private String adminChatId;

    private String alertChatId;

    private Boolean nodeAlertEnabled;

    private Integer nodeOfflineMinutes;

    private String channelsJson;

    private Long updatedTime;
}
