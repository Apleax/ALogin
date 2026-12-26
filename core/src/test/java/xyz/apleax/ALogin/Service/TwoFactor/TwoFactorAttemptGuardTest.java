package xyz.apleax.ALogin.Service.TwoFactor;

import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * TOTP 失败计数与冷却、成功清零、不串账号。
 */
class TwoFactorAttemptGuardTest {
    @Test
    void tenFailuresTriggerCooldownWithRetrySecondsThenRecovers() {
        TwoFactorChallengeServiceTest.MutableClock clock = new TwoFactorChallengeServiceTest.MutableClock(1_700_000_000_000L);
        TwoFactorAttemptGuard guard = TwoFactorAttemptGuard.forTest(clock);
        for (int i = 0; i < 9; i++) {
            guard.recordFailure("acct0001");
            assertDoesNotThrow(() -> guard.assertAllowed("acct0001"));
        }
        guard.recordFailure("acct0001");
        ApiException locked = assertThrows(ApiException.class, () -> guard.assertAllowed("acct0001"));
        assertEquals(ErrorCode.TWO_FACTOR_THROTTLED, locked.errorCode());
        assertEquals("动态令牌尝试过多，请 10 分钟后重试", locked.description());
        assertEquals(600L, ((Map<?, ?>) locked.data()).get("retryAfterSeconds"));
        assertDoesNotThrow(() -> guard.assertAllowed("acct0002"), "失败计数按账号隔离");

        clock.set(clock.millis() + 60_000L);
        ApiException still = assertThrows(ApiException.class, () -> guard.assertAllowed("acct0001"));
        assertEquals(540L, ((Map<?, ?>) still.data()).get("retryAfterSeconds"));
        clock.set(clock.millis() + 540_000L);
        assertDoesNotThrow(() -> guard.assertAllowed("acct0001"));
    }

    @Test
    void successClearsFailuresAndWindowDropsOldFailures() {
        TwoFactorChallengeServiceTest.MutableClock clock = new TwoFactorChallengeServiceTest.MutableClock(1_700_000_000_000L);
        TwoFactorAttemptGuard guard = TwoFactorAttemptGuard.forTest(clock);
        for (int i = 0; i < 9; i++) guard.recordFailure("acct0001");
        guard.recordSuccess("acct0001");
        guard.recordFailure("acct0001");
        assertDoesNotThrow(() -> guard.assertAllowed("acct0001"));

        for (int i = 0; i < 8; i++) guard.recordFailure("acct0002");
        clock.set(clock.millis() + 10 * 60 * 1000L);
        guard.recordFailure("acct0002");
        guard.recordFailure("acct0002");
        assertDoesNotThrow(() -> guard.assertAllowed("acct0002"), "超过 10 分钟窗口的旧失败应过期");
    }
}
