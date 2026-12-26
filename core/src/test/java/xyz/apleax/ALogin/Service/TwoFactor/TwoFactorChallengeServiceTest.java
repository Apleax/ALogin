package xyz.apleax.ALogin.Service.TwoFactor;

import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.LoginDevice;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 登录挑战：5 分钟、最多 5 次、单次消费、按账号失效。
 */
class TwoFactorChallengeServiceTest {
    private static final LoginChallengeData DATA = new LoginChallengeData(
            "acct0001", "cred-1", "fingerprint", LoginDevice.WEB_PC, false,
            "203.0.113.10", AccountType.EMAIL, null);

    @Test
    void issuedTokenIsRandomOpaqueAndResolvesContext() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        TwoFactorChallengeService service = TwoFactorChallengeService.forTest(clock);
        TwoFactorChallengeService.Issued first = service.issue(DATA);
        TwoFactorChallengeService.Issued second = service.issue(DATA);
        assertFalse(first.challengeToken().equals(second.challengeToken()));
        assertTrue(first.challengeToken().length() >= 40);
        assertFalse(first.challengeToken().contains(DATA.account()));
        assertEquals(first.expiresAt(), clock.millis() + 300_000L);
        assertEquals(DATA, service.find(first.challengeToken()));
        assertNull(service.find("not-a-token"));
    }

    @Test
    void expiresAtFiveMinutesAndCannotBeUsedAfterExpiry() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        TwoFactorChallengeService service = TwoFactorChallengeService.forTest(clock);
        TwoFactorChallengeService.Issued issued = service.issue(DATA);
        clock.set(issued.expiresAt() - 1);
        assertNotNull(service.find(issued.challengeToken()));
        clock.set(issued.expiresAt());
        assertNull(service.find(issued.challengeToken()));
        assertFalse(service.consume(issued.challengeToken()));
        assertEquals(0, service.size());
    }

    @Test
    void fiveFailuresInvalidateAndConsumeIsSingleUse() {
        TwoFactorChallengeService service = TwoFactorChallengeService.forTest(
                new MutableClock(1_700_000_000_000L));
        TwoFactorChallengeService.Issued failed = service.issue(DATA);
        for (int i = 0; i < TwoFactorChallengeService.MAX_ATTEMPTS - 1; i++) {
            service.recordFailure(failed.challengeToken());
            assertNotNull(service.find(failed.challengeToken()), "未到上限仍可重试");
        }
        service.recordFailure(failed.challengeToken());
        assertNull(service.find(failed.challengeToken()));
        assertFalse(service.consume(failed.challengeToken()));

        TwoFactorChallengeService.Issued once = service.issue(DATA);
        assertTrue(service.consume(once.challengeToken()));
        assertFalse(service.consume(once.challengeToken()));
        assertNull(service.find(once.challengeToken()));
    }

    @Test
    void invalidationOnlyDropsMatchingAccount() {
        TwoFactorChallengeService service = TwoFactorChallengeService.forTest(
                new MutableClock(1_700_000_000_000L));
        TwoFactorChallengeService.Issued mine = service.issue(DATA);
        LoginChallengeData other = new LoginChallengeData("acct0002", "cred-2", "fp", LoginDevice.GAME,
                true, "203.0.113.11", AccountType.EMAIL, null);
        TwoFactorChallengeService.Issued theirs = service.issue(other);
        service.invalidateAccount("acct0001");
        assertNull(service.find(mine.challengeToken()));
        assertNotNull(service.find(theirs.challengeToken()));
    }

    @Test
    void concurrentConsumeHasExactlyOneWinner() throws Exception {
        TwoFactorChallengeService service = TwoFactorChallengeService.forTest(
                new MutableClock(1_700_000_000_000L));
        TwoFactorChallengeService.Issued issued = service.issue(DATA);
        int workers = 16;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            java.util.List<Future<Boolean>> results = new java.util.ArrayList<>();
            for (int i = 0; i < workers; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return service.consume(issued.challengeToken());
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            int winners = 0;
            for (Future<Boolean> result : results) if (result.get(5, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners, "同一挑战并发提交只能成功消费一次");
            assertNull(service.find(issued.challengeToken()));
        } finally {
            pool.shutdownNow();
        }
    }

    static final class MutableClock extends Clock {
        private long millis;

        MutableClock(long millis) {
            this.millis = millis;
        }

        void set(long millis) {
            this.millis = millis;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }
}
