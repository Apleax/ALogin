package xyz.apleax.ALogin.Enum;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B5 DES-01：LoginDevice 三键定义（web_pc / web_mobile / game）与网页端判定辅助。
 */
class LoginDeviceTest {

    @Test
    void exactlyThreeKeysWithExpectedStrings() {
        assertEquals(List.of(LoginDevice.WEB_PC, LoginDevice.WEB_MOBILE, LoginDevice.GAME),
                List.of(LoginDevice.values()));
        assertEquals("web_pc", LoginDevice.WEB_PC.getKey());
        assertEquals("web_mobile", LoginDevice.WEB_MOBILE.getKey());
        assertEquals("game", LoginDevice.GAME.getKey());
        assertSame(LoginDevice.WEB_PC, LoginDevice.getValueByKey("web_pc"));
        assertSame(LoginDevice.WEB_MOBILE, LoginDevice.getValueByKey("web_mobile"));
        assertSame(LoginDevice.GAME, LoginDevice.getValueByKey("game"));
        assertEquals("game", LoginDevice.getKeyByValue(LoginDevice.GAME));
    }

    @Test
    void legacyWebAndBedrockKeysAreNoLongerEmittedOrMapped() {
        assertNull(LoginDevice.getValueByKey("web"), "旧 web 键不再签发/兼容映射");
        assertNull(LoginDevice.getValueByKey("bedrock"), "原 bedrock 键已合并到 game");
        assertNull(LoginDevice.getValueByKey(null));
        assertNull(LoginDevice.getValueByKey(""));
    }

    @Test
    void isWebCoversBothWebKeysOnly() {
        assertTrue(LoginDevice.WEB_PC.isWeb());
        assertTrue(LoginDevice.WEB_MOBILE.isWeb());
        assertFalse(LoginDevice.GAME.isWeb());
    }

    @Test
    void isWebKeyFailsClosedForUnknownNullOrLegacyKeys() {
        assertTrue(LoginDevice.isWebKey("web_pc"));
        assertTrue(LoginDevice.isWebKey("web_mobile"));
        assertFalse(LoginDevice.isWebKey("game"));
        assertFalse(LoginDevice.isWebKey("web"), "旧 web 键不放行（生产重启清空内存 AToken，不迁移旧键）");
        assertFalse(LoginDevice.isWebKey("bedrock"));
        assertFalse(LoginDevice.isWebKey(null));
        assertFalse(LoginDevice.isWebKey(""));
        assertFalse(LoginDevice.isWebKey("WEB_PC"), "键比较大小写敏感");
    }
}
