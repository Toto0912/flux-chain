

-- 管理员多跳转发链
CREATE TABLE IF NOT EXISTS `forward_chain` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` bigint DEFAULT NULL,
  `sort_order` int DEFAULT NULL,
  `name` varchar(100) NOT NULL,
  `in_node_id` bigint NOT NULL,
  `in_port` int NOT NULL,
  `target_host` varchar(255) NOT NULL,
  `target_port` int NOT NULL,
  `remote_addr` longtext NULL,
  `strategy` varchar(32) NOT NULL DEFAULT 'fifo',
  `protocol` varchar(20) NOT NULL DEFAULT 'tls',
  `hops_json` longtext NOT NULL,
  `paths_json` longtext NOT NULL,
  `endpoint_ports_json` longtext NOT NULL,
  `probe_mode` varchar(12) NOT NULL DEFAULT 'tcp',
  `udp_echo_port` int NOT NULL DEFAULT 19302,
  `probe_interval_ms` int NOT NULL DEFAULT 300000,
  `probe_timeout_ms` int NOT NULL DEFAULT 3000,
  `switch_threshold_ms` int NOT NULL DEFAULT 1000,
  `selected_path_index` int NOT NULL DEFAULT 0,
  `last_probe_time` bigint NOT NULL DEFAULT 0,
  `in_flow` bigint NOT NULL DEFAULT 0,
  `out_flow` bigint NOT NULL DEFAULT 0,
  `created_time` bigint NOT NULL,
  `updated_time` bigint NOT NULL,
  `status` int NOT NULL DEFAULT 1,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_forward_chain_entry_port` (`in_node_id`, `in_port`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 同时兼容已有转发链的数据库及 MySQL 5.7。
SET @chain_probe_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward_chain' AND column_name = 'probe_mode'),
  'SELECT 1',
  'ALTER TABLE `forward_chain` ADD COLUMN `probe_mode` varchar(12) NOT NULL DEFAULT ''tcp'''
);
PREPARE chain_probe_stmt FROM @chain_probe_migration;
EXECUTE chain_probe_stmt;
DEALLOCATE PREPARE chain_probe_stmt;

SET @chain_user_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward_chain' AND column_name = 'user_id'),
  'SELECT 1',
  'ALTER TABLE `forward_chain` ADD COLUMN `user_id` bigint DEFAULT NULL'
);
PREPARE chain_user_stmt FROM @chain_user_migration;
EXECUTE chain_user_stmt;
DEALLOCATE PREPARE chain_user_stmt;

SET @chain_order_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward_chain' AND column_name = 'sort_order'),
  'SELECT 1',
  'ALTER TABLE `forward_chain` ADD COLUMN `sort_order` int DEFAULT NULL'
);
PREPARE chain_order_stmt FROM @chain_order_migration;
EXECUTE chain_order_stmt;
DEALLOCATE PREPARE chain_order_stmt;

-- 旧转发沿用 TCP 建连诊断。
SET @forward_probe_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward' AND column_name = 'probe_mode'),
  'SELECT 1',
  'ALTER TABLE `forward` ADD COLUMN `probe_mode` varchar(12) NOT NULL DEFAULT ''tcp'''
);
PREPARE forward_probe_stmt FROM @forward_probe_migration;
EXECUTE forward_probe_stmt;
DEALLOCATE PREPARE forward_probe_stmt;

SET @forward_health_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward' AND column_name = 'target_health_config'),
  'SELECT 1',
  'ALTER TABLE `forward` ADD COLUMN `target_health_config` longtext NULL'
);
PREPARE forward_health_stmt FROM @forward_health_migration;
EXECUTE forward_health_stmt;
DEALLOCATE PREPARE forward_health_stmt;

SET @chain_echo_port_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward_chain' AND column_name = 'udp_echo_port'),
  'SELECT 1',
  'ALTER TABLE `forward_chain` ADD COLUMN `udp_echo_port` int NOT NULL DEFAULT 19302'
);
PREPARE chain_echo_port_stmt FROM @chain_echo_port_migration;
EXECUTE chain_echo_port_stmt;
DEALLOCATE PREPARE chain_echo_port_stmt;

SET @forward_echo_port_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward' AND column_name = 'udp_echo_port'),
  'SELECT 1',
  'ALTER TABLE `forward` ADD COLUMN `udp_echo_port` int(10) NOT NULL DEFAULT ''19302'''
);
PREPARE forward_echo_port_stmt FROM @forward_echo_port_migration;
EXECUTE forward_echo_port_stmt;
DEALLOCATE PREPARE forward_echo_port_stmt;

-- FluxChain：仅替换旧项目默认名称，保留自定义的网站名称。
UPDATE `vite_config` SET `value` = 'FluxChain'
WHERE `name` = 'app_name' AND BINARY `value` IN ('flux', 'flux-panel');

CREATE TABLE IF NOT EXISTS forward_operation (
  forward_id bigint NOT NULL PRIMARY KEY,
  token char(36) NOT NULL,
  target_tunnel int NOT NULL,
  old_entry bigint NOT NULL, old_exit bigint NULL, old_name varchar(120) NOT NULL,
  new_entry bigint NOT NULL, new_exit bigint NULL, new_name varchar(120) NOT NULL,
  remaining int NOT NULL DEFAULT -1,
  operation_type varchar(16) NOT NULL DEFAULT 'deploy',
  new_targets longtext, new_health longtext
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Earlier intents cannot distinguish a removal from an interrupted deployment.
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='forward_operation' AND column_name='operation_type'),
 'SELECT 1','ALTER TABLE forward_operation ADD COLUMN operation_type VARCHAR(16) NOT NULL DEFAULT ''deploy''');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Existing 1.1.7 development installations may already have the intent table.
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='forward_operation' AND column_name='remaining'),
 'SELECT 1','ALTER TABLE forward_operation ADD COLUMN remaining INT NOT NULL DEFAULT -1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='forward_operation' AND column_name IN ('new_targets','new_health') AND data_type='text'),
 'ALTER TABLE forward_operation MODIFY new_targets LONGTEXT, MODIFY new_health LONGTEXT','SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;


SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='subscription_hash'), 'SELECT 1','ALTER TABLE `user` ADD subscription_hash varchar(64) NULL');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='settled_period'), 'SELECT 1','ALTER TABLE `user` ADD settled_period int NULL');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user_tunnel' AND column_name='settled_period'), 'SELECT 1','ALTER TABLE `user_tunnel` ADD settled_period int NULL');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- Show conflicting owners before the unique-index operation. MySQL stops the migration if manual reconciliation is necessary.
SELECT GROUP_CONCAT(id ORDER BY id) AS conflicting_account_ids FROM `user` GROUP BY `user` HAVING COUNT(*) > 1;
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='user' AND index_name='ux_user_login' AND non_unique=0),'SELECT 1','ALTER TABLE `user` ADD UNIQUE INDEX ux_user_login (`user`)');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
CREATE TABLE IF NOT EXISTS tunnel_sync (
 tunnel_id BIGINT NOT NULL, forward_id BIGINT NOT NULL, generation CHAR(36) NOT NULL, last_attempt BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(tunnel_id,forward_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS chain_cleanup (
 chain_id BIGINT NOT NULL PRIMARY KEY, kind VARCHAR(16) NOT NULL, resources LONGTEXT NOT NULL,
 previous_config LONGTEXT NULL
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS limiter_cleanup (
 node_id BIGINT NOT NULL, limiter_id BIGINT NOT NULL, version CHAR(36) NOT NULL,
 PRIMARY KEY(node_id,limiter_id)
) ENGINE=InnoDB;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='tunnel_sync' AND column_name='last_attempt'),'SELECT 1','ALTER TABLE tunnel_sync ADD last_attempt BIGINT NOT NULL DEFAULT 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 转发链多目标地址与负载策略（兼容 MySQL 5.7，不在 LONGTEXT 上设置 DEFAULT）。
SET @chain_remote_addr_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward_chain' AND column_name = 'remote_addr'),
  'SELECT 1',
  'ALTER TABLE `forward_chain` ADD COLUMN `remote_addr` longtext NULL AFTER `target_port`'
);
PREPARE chain_remote_addr_stmt FROM @chain_remote_addr_migration;
EXECUTE chain_remote_addr_stmt;
DEALLOCATE PREPARE chain_remote_addr_stmt;

UPDATE `forward_chain`
SET `remote_addr` = CASE
  WHEN `target_host` LIKE '%:%' AND `target_host` NOT LIKE '[%]'
    THEN CONCAT('[', `target_host`, ']:', `target_port`)
  ELSE CONCAT(`target_host`, ':', `target_port`)
END
WHERE (`remote_addr` IS NULL OR `remote_addr` = '')
  AND `target_host` IS NOT NULL AND `target_host` != '' AND `target_port` IS NOT NULL;

SET @chain_strategy_migration = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE table_schema = DATABASE() AND table_name = 'forward_chain' AND column_name = 'strategy'),
  'SELECT 1',
  'ALTER TABLE `forward_chain` ADD COLUMN `strategy` varchar(32) NOT NULL DEFAULT ''fifo'' AFTER `remote_addr`'
);
PREPARE chain_strategy_stmt FROM @chain_strategy_migration;
EXECUTE chain_strategy_stmt;
DEALLOCATE PREPARE chain_strategy_stmt;

-- Telegram Bot 配置与绑定支持（兼容 MySQL 5.7，幂等执行）
CREATE TABLE IF NOT EXISTS `telegram_config` (
  `id` int NOT NULL,
  `enabled` tinyint(1) NOT NULL DEFAULT 0,
  `bot_token_enc` varchar(512) NULL,
  `bot_token_mask` varchar(64) NULL,
  `bot_username` varchar(100) NULL,
  `bot_url` varchar(255) NULL,
  `admin_chat_id` varchar(64) NULL,
  `alert_chat_id` varchar(64) NULL,
  `node_alert_enabled` tinyint(1) NOT NULL DEFAULT 0,
  `node_offline_minutes` int NOT NULL DEFAULT 5,
  `channels_json` longtext NULL,
  `updated_time` bigint NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='telegram_chat_id'),
  'SELECT 1', 'ALTER TABLE `user` ADD COLUMN `telegram_chat_id` varchar(64) NULL');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='telegram_bound_time'),
  'SELECT 1', 'ALTER TABLE `user` ADD COLUMN `telegram_bound_time` bigint NULL');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='user' AND index_name='uk_user_telegram_chat_id' AND non_unique=0),
  'SELECT 1', 'ALTER TABLE `user` ADD UNIQUE INDEX uk_user_telegram_chat_id (`telegram_chat_id`)');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='node' AND column_name='last_online_time'),
  'SELECT 1', 'ALTER TABLE `node` ADD COLUMN `last_online_time` bigint NULL');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='node' AND column_name='last_offline_time'),
  'SELECT 1', 'ALTER TABLE `node` ADD COLUMN `last_offline_time` bigint NULL');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 用户到期与剩余流量 Telegram 提醒配置及去重日志
SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='telegram_notify_enabled'),
  'SELECT 1', 'ALTER TABLE `user` ADD COLUMN `telegram_notify_enabled` tinyint(1) NOT NULL DEFAULT 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='telegram_notify_expire_days'),
  'SELECT 1', 'ALTER TABLE `user` ADD COLUMN `telegram_notify_expire_days` int(10) NOT NULL DEFAULT 3');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='telegram_notify_remain_flow_gb'),
  'SELECT 1', 'ALTER TABLE `user` ADD COLUMN `telegram_notify_remain_flow_gb` int(10) NOT NULL DEFAULT 5');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS `telegram_user_alert_log` (
  `alert_key` varchar(128) NOT NULL,
  `last_sent_time` bigint NOT NULL,
  PRIMARY KEY (`alert_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='telegram_config' AND column_name='notify_epoch'),
  'SELECT 1', 'ALTER TABLE telegram_config ADD COLUMN notify_epoch BIGINT NOT NULL DEFAULT 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS telegram_reminder_state (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  subject_type VARCHAR(8) NOT NULL,
  subject_id BIGINT NOT NULL,
  metric VARCHAR(8) NOT NULL,
  cycle_no BIGINT NOT NULL DEFAULT 1,
  threshold_value INT NOT NULL,
  chat_id VARCHAR(32) NOT NULL,
  epoch BIGINT NOT NULL,
  expiry BIGINT NOT NULL DEFAULT 0,
  natural_expiry BIGINT NULL,
  next_due_at BIGINT NULL,
  skipped INT NOT NULL DEFAULT 0,
  UNIQUE KEY uq_reminder_subject (user_id,subject_type,subject_id,metric),
  KEY idx_reminder_due (metric,next_due_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS telegram_reminder_event (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  state_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  cycle_no BIGINT NOT NULL,
  stage INT NOT NULL,
  epoch BIGINT NOT NULL,
  chat_id VARCHAR(32) NOT NULL,
  body TEXT NOT NULL,
  triggered_at BIGINT NOT NULL,
  status VARCHAR(12) NOT NULL DEFAULT 'PENDING',
  next_attempt_at BIGINT NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  lease_token CHAR(36) NULL,
  lease_until BIGINT NULL,
  message_id BIGINT NULL,
  error_code INT NULL,
  UNIQUE KEY uq_reminder_event (state_id,cycle_no,stage),
  KEY idx_reminder_ready (status,next_attempt_at,id),
  KEY idx_reminder_lease (status,lease_until,id),
  KEY idx_reminder_user (user_id,status),
  CONSTRAINT fk_reminder_state FOREIGN KEY (state_id) REFERENCES telegram_reminder_state(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='telegram_next_send_at'),
  'SELECT 1', 'ALTER TABLE user ADD COLUMN telegram_next_send_at BIGINT NOT NULL DEFAULT 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='telegram_config' AND column_name='notify_auth_failed'),
  'SELECT 1', 'ALTER TABLE telegram_config ADD COLUMN notify_auth_failed TINYINT NOT NULL DEFAULT 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
