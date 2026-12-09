package com.admin.telegram;

import com.admin.entity.TelegramConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelegramBotRunnerTest {

    private static final String TOKEN = "123456789" + ":" + "TEST_" + "c".repeat(26);

    private TelegramConfigService configService;
    private TelegramApiClient apiClient;
    private TelegramCommandHandler commandHandler;
    private TelegramBotRunner runner;

    @BeforeEach
    void setUp() {
        configService = mock(TelegramConfigService.class);
        apiClient = mock(TelegramApiClient.class);
        commandHandler = mock(TelegramCommandHandler.class);
        runner = new TelegramBotRunner(configService, apiClient, commandHandler);
    }

    @Test
    void registersUserCommandsSeparatelyFromPrivateAdminChat() {
        TelegramConfig cfg = new TelegramConfig();
        cfg.setAdminChatId("123456789");

        runner.syncBotCommands(TOKEN, cfg);

        verify(apiClient).deleteMyCommands(TOKEN, Map.of("type", "default"));
        verify(apiClient).deleteMyCommands(TOKEN, Map.of("type", "all_group_chats"));
        verify(apiClient).setMyCommands(TOKEN, TelegramBotRunner.USER_COMMANDS, Map.of("type", "all_private_chats"));
        verify(apiClient).setMyCommands(TOKEN, TelegramBotRunner.ADMIN_COMMANDS, Map.of("type", "chat", "chat_id", 123456789L));

        List<String> userCmdNames = TelegramBotRunner.USER_COMMANDS.stream().map(m -> m.get("command")).toList();
        assertEquals(List.of("menu", "account", "forwards"), userCmdNames);
        assertFalse(userCmdNames.contains("nodes"));
        assertFalse(userCmdNames.contains("chains"));
        assertFalse(userCmdNames.contains("users"));
        assertFalse(userCmdNames.contains("find"));

        List<String> adminCmdNames = TelegramBotRunner.ADMIN_COMMANDS.stream().map(m -> m.get("command")).toList();
        assertEquals(List.of("menu", "nodes", "chains", "users", "find"), adminCmdNames);
    }

    @Test
    void registersGroupAdminScopeAndDeletesOldAdminScopeOnChange() {
        TelegramConfig privateAdminCfg = new TelegramConfig();
        privateAdminCfg.setAdminChatId("111222333");
        runner.syncBotCommands(TOKEN, privateAdminCfg);

        reset(apiClient);

        TelegramConfig groupAdminCfg = new TelegramConfig();
        groupAdminCfg.setAdminChatId("-100987654321");
        runner.syncBotCommands(TOKEN, groupAdminCfg);

        InOrder inOrder = inOrder(apiClient);
        inOrder.verify(apiClient).deleteMyCommands(TOKEN, Map.of("type", "chat", "chat_id", 111222333L));
        inOrder.verify(apiClient).deleteMyCommands(TOKEN, Map.of("type", "default"));
        inOrder.verify(apiClient).deleteMyCommands(TOKEN, Map.of("type", "all_group_chats"));
        inOrder.verify(apiClient).setMyCommands(TOKEN, TelegramBotRunner.USER_COMMANDS, Map.of("type", "all_private_chats"));
        inOrder.verify(apiClient).setMyCommands(TOKEN, TelegramBotRunner.ADMIN_COMMANDS,
                Map.of("type", "chat_administrators", "chat_id", -100987654321L));
    }
}
