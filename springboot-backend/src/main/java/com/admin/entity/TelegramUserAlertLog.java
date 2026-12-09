package com.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("telegram_user_alert_log")
public class TelegramUserAlertLog implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "alert_key", type = IdType.INPUT)
    private String alertKey;

    private Long lastSentTime;
}
