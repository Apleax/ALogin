package xyz.apleax.ALogin.Geyser;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 双因素第二步纯状态判定: 锁定 401016/429005/503030/其它失败/空动态码在本地过期前后的分流
 *
 * @author Apleax
 */
class TwoFactorGateTest {
    private static final long EXPIRES_AT = 1_000_000L;
    private static final TwoFactorGate.Pending PENDING =
            new TwoFactorGate.Pending("player@example.com", "challenge-token", EXPIRES_AT);

    @Test
    void successCompletesEvenAfterLocalExpiry() {
        assertEquals(TwoFactorGate.Next.SUCCEED, decide(success(), EXPIRES_AT + 10_000L));
    }

    @Test
    void invalidCodeKeepsSecondStepWhileNotExpired() {
        assertEquals(TwoFactorGate.Next.RETRY_TWO_FACTOR, decide(failure(401016), 0L));
        assertEquals(TwoFactorGate.Next.RETRY_TWO_FACTOR, decide(failure(401016), EXPIRES_AT - 1L));
    }

    @Test
    void invalidCodeAtOrAfterLocalExpiryRestartsLogin() {
        assertEquals(TwoFactorGate.Next.RESTART_LOGIN_EXPIRED, decide(failure(401016), EXPIRES_AT));
        assertEquals(TwoFactorGate.Next.RESTART_LOGIN_EXPIRED, decide(failure(401016), EXPIRES_AT + 1L));
    }

    @Test
    void throttledAlwaysRestartsLogin() {
        for (long now : new long[]{0L, EXPIRES_AT - 1L, EXPIRES_AT, EXPIRES_AT + 60_000L}) {
            assertEquals(TwoFactorGate.Next.RESTART_LOGIN, decide(failure(429005), now));
        }
    }

    @Test
    void unavailableKeepsSecondStepWhileNotExpired() {
        assertEquals(TwoFactorGate.Next.RETRY_TWO_FACTOR, decide(failure(503030), 0L));
        assertEquals(TwoFactorGate.Next.RETRY_TWO_FACTOR, decide(failure(503030), EXPIRES_AT - 1L));
    }

    @Test
    void unavailableAtOrAfterLocalExpiryRestartsLogin() {
        assertEquals(TwoFactorGate.Next.RESTART_LOGIN_EXPIRED, decide(failure(503030), EXPIRES_AT));
        assertEquals(TwoFactorGate.Next.RESTART_LOGIN_EXPIRED, decide(failure(503030), EXPIRES_AT + 1L));
    }

    @Test
    void otherFailuresAlwaysRestartLoginRegardlessOfExpiry() {
        int[] codes = {0, 400, 401005, 401015, 500000, 200};
        for (int code : codes) {
            for (long now : new long[]{0L, EXPIRES_AT - 1L, EXPIRES_AT + 10_000L}) {
                assertEquals(TwoFactorGate.Next.RESTART_LOGIN, decide(failure(code), now), "code=" + code);
            }
        }
    }

    @Test
    void blankCodeDoesNotConsumeServerAttemptWhileNotExpired() {
        assertEquals(TwoFactorGate.Next.RETRY_TWO_FACTOR, TwoFactorGate.onBlankCode(PENDING, 0L));
        assertEquals(TwoFactorGate.Next.RETRY_TWO_FACTOR, TwoFactorGate.onBlankCode(PENDING, EXPIRES_AT - 1L));
    }

    @Test
    void blankCodeAtOrAfterExpiryRestartsLogin() {
        assertEquals(TwoFactorGate.Next.RESTART_LOGIN_EXPIRED, TwoFactorGate.onBlankCode(PENDING, EXPIRES_AT));
        assertEquals(TwoFactorGate.Next.RESTART_LOGIN_EXPIRED, TwoFactorGate.onBlankCode(PENDING, EXPIRES_AT + 1L));
    }

    @Test
    void pendingExpiryBoundaryIsInclusive() {
        assertFalse(PENDING.isExpired(EXPIRES_AT - 1L));
        assertTrue(PENDING.isExpired(EXPIRES_AT));
        assertTrue(PENDING.isExpired(EXPIRES_AT + 1L));
    }

    @Test
    void playerVisibleCopyMatchesContract() {
        assertEquals("双因素验证", LoginFlow.TWO_FACTOR_FORM_TITLE);
        assertEquals("动态码", LoginFlow.TWO_FACTOR_CODE_LABEL);
        assertEquals("输入验证器中的 6 位数字", LoginFlow.TWO_FACTOR_CODE_PLACEHOLDER);
        assertEquals("验证已过期，请重新输入邮箱和密码登录", LoginFlow.TWO_FACTOR_EXPIRED_MESSAGE);
        assertEquals("关闭登录窗口将退出服务器", LoginFlow.FORM_CLOSE_WARNING);
    }

    private static ALoginClient.Result success() {
        return new ALoginClient.Result("web-token", null, 200, null, 0L);
    }

    private static ALoginClient.Result failure(int code) {
        return new ALoginClient.Result(null, "server-description", code, null, 0L);
    }

    private static TwoFactorGate.Next decide(ALoginClient.Result result, long nowMillis) {
        return TwoFactorGate.onVerifyResult(result, PENDING, nowMillis);
    }
}
