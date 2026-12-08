package xyz.apleax.ALogin.Command;

import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Util.BedrockPlayerRegistry;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 登录服新增指令的名称与别名
 */
class LoginServerCommandsTest {

    @Test
    void closeCommandNames() {
        CloseCommand command = new CloseCommand();

        assertEquals("aloginclose", command.getName());
        assertArrayEquals(new String[0], command.getAliases());
    }

    @Test
    void bedrockMarkCommandNames() {
        BedrockMarkCommand command = new BedrockMarkCommand(new BedrockPlayerRegistry());

        assertEquals("aloginbedrock", command.getName());
        assertArrayEquals(new String[0], command.getAliases());
    }
}
