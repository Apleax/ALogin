package xyz.apleax.ALogin.Service.Account;

import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Enum.LoginDevice;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B5 DES-01：登录入口设备归类矩阵（Account.resolveDevice 的纯函数内核）。
 * <p>
 * 覆盖：有效进服临时 Token → game；X-ALogin-Key 校验通过 → game + 独立内部标记；
 * 原优先级（有效 Token 立即返回，不再检查内部密钥头）；其余网页端 Sec-CH-UA-Mobile: ?1 优先、
 * 其次移动 UA、未知/空 UA 默认 web_pc；伪造 token / 未通过校验的密钥头不会误判成 game。
 */
class LoginDeviceResolverTest {
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String IPHONE_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1";
    private static final String ANDROID_UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final Predicate<String> VALID_TOKEN = t -> "valid-temp-token".equals(t);
    private static final Predicate<String> VALID_KEY = k -> "shared-secret".equals(k);
    private static final Predicate<String> NEVER = v -> {
        throw new AssertionError("空白值不应触发校验谓词: " + v);
    };

    // ────────────────────────────── 进服临时 Token → game ──────────────────────────────

    @Test
    void validTempTokenBecomesGameWithoutInternalProxy() {
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                "valid-temp-token", VALID_TOKEN, null, VALID_KEY, null, DESKTOP_UA);
        assertEquals(LoginDevice.GAME, r.device());
        assertFalse(r.internalProxy(), "临时 Token 路径不得置内部代发标记（仍写 last_login_ip）");
        assertFalse(r.gameTokenRejected());
        assertFalse(r.internalKeyRejected());
    }

    @Test
    void validTempTokenWinsImmediatelyEvenWithValidInternalKey() {
        // 原优先级：有效 Token 直接返回 GAME，不再检查内部密钥头 → 不置 internalProxy
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                "valid-temp-token", VALID_TOKEN, "shared-secret", VALID_KEY, "?1", IPHONE_UA);
        assertEquals(LoginDevice.GAME, r.device());
        assertFalse(r.internalProxy(), "有效临时 Token 命中后不得再因 X-ALogin-Key 置 internalProxy");
        assertFalse(r.gameTokenRejected());
        assertFalse(r.internalKeyRejected());
    }

    @Test
    void validTempTokenWithInvalidInternalKeyDoesNotWarnOrSetInternalProxy() {
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                "valid-temp-token", VALID_TOKEN, "wrong-key", VALID_KEY, null, DESKTOP_UA);
        assertEquals(LoginDevice.GAME, r.device());
        assertFalse(r.internalProxy());
        assertFalse(r.internalKeyRejected(), "有效 Token 已早返回，不应再对密钥头告警");
    }

    @Test
    void forgedTempTokenFallsBackToWebAndIsFlaggedRejected() {
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                "forged-token", VALID_TOKEN, null, VALID_KEY, null, DESKTOP_UA);
        assertEquals(LoginDevice.WEB_PC, r.device(), "任意伪造 token 不得被判成 game");
        assertFalse(r.internalProxy());
        assertTrue(r.gameTokenRejected(), "无法解析的 token 需要保留告警日志");
        assertFalse(r.internalKeyRejected());
    }

    @Test
    void fakeTempTokenOnMobileDeviceClassifiesAsWebMobileNotGame() {
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                "arbitrary", t -> false, null, VALID_KEY, null, IPHONE_UA);
        assertEquals(LoginDevice.WEB_MOBILE, r.device());
        assertFalse(r.internalProxy());
        assertTrue(r.gameTokenRejected());
    }

    // ────────────────────────────── X-ALogin-Key → game + internalProxy ──────────────────────────────

    @Test
    void validInternalKeyBecomesGameAndMarksInternalProxy() {
        // 基岩表单密码登录：无进服临时 Token，只带 X-ALogin-Key（请求体 type=Email/Account）
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                null, VALID_TOKEN, "shared-secret", VALID_KEY, null, "Java-http-client/25");
        assertEquals(LoginDevice.GAME, r.device(), "内部密钥校验通过 → 合并后的 game 键");
        assertTrue(r.internalProxy(), "必须置独立内部标记，供 LoginServiceImpl 跳过 last_login_ip 写入");
        assertFalse(r.gameTokenRejected());
        assertFalse(r.internalKeyRejected());
    }

    @Test
    void invalidTempTokenWithValidInternalKeyStillBecomesGameInternalProxy() {
        // 同时带无效 token + 有效 key：保留 token 告警，按内部密钥判为 game/internalProxy（旧行为 key→BEDROCK）
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                "expired-or-forged", VALID_TOKEN, "shared-secret", VALID_KEY, null, DESKTOP_UA);
        assertEquals(LoginDevice.GAME, r.device());
        assertTrue(r.internalProxy());
        assertTrue(r.gameTokenRejected());
        assertFalse(r.internalKeyRejected());
    }

    @Test
    void invalidInternalKeyFallsBackToWebAndIsFlaggedRejected() {
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                null, VALID_TOKEN, "wrong-key", VALID_KEY, null, IPHONE_UA);
        assertEquals(LoginDevice.WEB_MOBILE, r.device(), "密钥未通过校验不得判成 game，按网页端规则归类");
        assertFalse(r.internalProxy());
        assertFalse(r.gameTokenRejected());
        assertTrue(r.internalKeyRejected(), "密钥校验失败需要保留告警日志");

        LoginDeviceResolver.Resolution r2 = LoginDeviceResolver.resolve(
                null, VALID_TOKEN, "wrong-key", VALID_KEY, null, DESKTOP_UA);
        assertEquals(LoginDevice.WEB_PC, r2.device());
        assertFalse(r2.internalProxy());
        assertTrue(r2.internalKeyRejected());
    }

    @Test
    void blankTokenAndBlankInternalKeyAreIgnoredWithoutCallingValidators() {
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                "   ", NEVER, "  ", NEVER, null, null);
        assertEquals(LoginDevice.WEB_PC, r.device());
        assertFalse(r.internalProxy());
        assertFalse(r.gameTokenRejected());
        assertFalse(r.internalKeyRejected());
    }

    @Test
    void nullValidatorsFailClosedToWeb() {
        LoginDeviceResolver.Resolution r = LoginDeviceResolver.resolve(
                "some-token", null, "some-key", null, null, IPHONE_UA);
        assertEquals(LoginDevice.WEB_MOBILE, r.device());
        assertFalse(r.internalProxy());
        assertTrue(r.gameTokenRejected());
        assertTrue(r.internalKeyRejected());
    }

    // ────────────────────────────── 网页端：Sec-CH-UA-Mobile 优先，其次 UA，默认 web_pc ──────────────────────────────

    @Test
    void mobileClientHintWinsOverDesktopUserAgent() {
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice("?1", DESKTOP_UA),
                "Sec-CH-UA-Mobile: ?1 必须优先于桌面 UA");
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(" ?1 ", DESKTOP_UA),
                "首尾空白应被 trim");
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice("?1", null));
    }

    @Test
    void clientHintZeroOrGarbageFallsBackToUserAgent() {
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice("?0", DESKTOP_UA));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice("?0", null));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice("?0", ANDROID_UA),
                "?0 不声明移动端时继续按 UA 移动标记判定");
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice("1", DESKTOP_UA));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice("true", DESKTOP_UA));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice("", DESKTOP_UA));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice("garbage", IPHONE_UA));
    }

    @Test
    void mobileUserAgentMarkersAreRecognizedCaseInsensitively() {
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(null, IPHONE_UA));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(null, "Mozilla/5.0 (iPad; CPU OS 17_5 like Mac OS X)"));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(null, ANDROID_UA));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(
                null, "Mozilla/5.0 (Windows Phone 10.0; Android 6.0.1; Microsoft; Lumia 950) Mobile Safari/537.36"));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(
                null, "Mozilla/5.0 (compatible; MSIE 9.0; Windows NT 6.1; Trident/5.0; IEMobile/9.0)"));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(null, "MOZILLA/5.0 (ANDROID 14)"));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(null, "Opera/9.80 (J2ME/MIDP; Opera Mini/9.80)"));
        assertEquals(LoginDevice.WEB_MOBILE, LoginDeviceResolver.resolveWebDevice(null, "BlackBerry9700/5.0.0.351"));
    }

    @Test
    void desktopAndUnknownOrEmptyUaDefaultToWebPc() {
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice(null, DESKTOP_UA));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice("?0", DESKTOP_UA));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice(null, null));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice(null, ""));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice(null, "   "));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice("", ""));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice(null, "curl/8.10.1"));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice(null, "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Safari/605.1.15"));
        assertEquals(LoginDevice.WEB_PC, LoginDeviceResolver.resolveWebDevice(null, "Mozilla/5.0 (X11; Linux x86_64; rv:131.0) Gecko/20100101 Firefox/131.0"));
    }

    @Test
    void isMobileUserAgentChecksOnlyUaAndNeverThrowsOnNull() {
        assertFalse(LoginDeviceResolver.isMobileUserAgent(null));
        assertFalse(LoginDeviceResolver.isMobileUserAgent(""));
        assertTrue(LoginDeviceResolver.isMobileUserAgent("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)"));
        assertTrue(LoginDeviceResolver.isMobileClientHint("?1"));
        assertFalse(LoginDeviceResolver.isMobileClientHint(null));
        assertFalse(LoginDeviceResolver.isMobileClientHint("?0"));
    }

    @Test
    void resolveCallsValidatorsOnlyForNonBlankInputs() {
        AtomicInteger tokenCalls = new AtomicInteger();
        AtomicInteger keyCalls = new AtomicInteger();
        LoginDeviceResolver.resolve("t", t -> {
            tokenCalls.incrementAndGet();
            return false;
        }, "k", k -> {
            keyCalls.incrementAndGet();
            return false;
        }, null, null);
        assertEquals(1, tokenCalls.get());
        assertEquals(1, keyCalls.get());

        // 有效 token 早返回：内部密钥谓词一次都不应被调用
        AtomicInteger keyCallsAfterValidToken = new AtomicInteger();
        LoginDeviceResolver.resolve("t", t -> true, "k", k -> {
            keyCallsAfterValidToken.incrementAndGet();
            return true;
        }, null, null);
        assertEquals(0, keyCallsAfterValidToken.get(), "有效 Token 命中后不得再校验内部密钥头");
    }
}
