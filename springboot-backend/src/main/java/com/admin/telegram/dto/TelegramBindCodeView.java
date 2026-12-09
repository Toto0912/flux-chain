package com.admin.telegram.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class TelegramBindCodeView {
    private String code;
    private String deepLink;
    private int expiresInSeconds;
}
