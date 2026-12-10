package xyz.apleax.ALogin.Util;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentIds} 的规则校验与随机生成
 */
class AgentIdsTest {
    private static final Pattern SERVER_ID = Pattern.compile("srv-[0-9a-f]{8}");

    @Test
    void newServerIdMatchesFormat() {
        for (int i = 0; i < 1_000; i++)
            assertTrue(SERVER_ID.matcher(AgentIds.newServerId(id -> false)).matches(),
                    "serverId 必须是 srv- + 8 位小写 hex");
    }

    @Test
    void newServerIdSkipsTakenIds() {
        Set<String> used = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            String serverId = AgentIds.newServerId(used::contains);
            assertTrue(used.add(serverId), "不得生成已被占用的 id");
        }
        assertEquals(1_000, used.size());
    }

    @Test
    void isValidAcceptsNormalId() {
        assertTrue(AgentIds.isValid("srv-0123abcd"));
        assertTrue(AgentIds.isValid("x".repeat(AgentIds.MAX_LENGTH)));
    }

    @Test
    void isValidRejectsBadId() {
        assertFalse(AgentIds.isValid(null));
        assertFalse(AgentIds.isValid(""));
        assertFalse(AgentIds.isValid("   "));
        assertFalse(AgentIds.isValid("a.b"));
        assertFalse(AgentIds.isValid("x".repeat(AgentIds.MAX_LENGTH + 1)));
    }
}
