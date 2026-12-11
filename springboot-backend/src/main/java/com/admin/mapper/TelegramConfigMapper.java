package com.admin.mapper;

import com.admin.entity.TelegramConfig;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

public interface TelegramConfigMapper extends BaseMapper<TelegramConfig> {
    @org.apache.ibatis.annotations.Update("""
            UPDATE telegram_config SET notify_auth_failed=CASE WHEN enabled<>#{enabled} OR COALESCE(bot_token_enc,'')<>COALESCE(#{botTokenEnc},'') THEN 0 ELSE notify_auth_failed END,
            notify_epoch=notify_epoch+CASE WHEN enabled<>#{enabled} THEN 1 ELSE 0 END,
            enabled=#{enabled},bot_token_enc=#{botTokenEnc},bot_token_mask=#{botTokenMask},bot_username=#{botUsername},
            bot_url=#{botUrl},admin_chat_id=#{adminChatId},alert_chat_id=#{alertChatId},node_alert_enabled=#{nodeAlertEnabled},
            node_offline_minutes=#{nodeOfflineMinutes},channels_json=#{channelsJson},updated_time=#{updatedTime} WHERE id=#{id}
            """)
    int saveAdminSettings(TelegramConfig config);

    @org.apache.ibatis.annotations.Update("""
            UPDATE telegram_config SET bot_username=#{botUsername},bot_url=IF(COALESCE(bot_url,'')='',#{botUrl},bot_url),
            updated_time=#{updatedTime} WHERE id=#{id} AND COALESCE(bot_token_enc,'')=COALESCE(#{botTokenEnc},'')
            """)
    int saveBotIdentity(TelegramConfig config);
}
