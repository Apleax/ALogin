package xyz.apleax.ALogin.Command;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 游戏内 /l 第二步的玩家级待验证状态：过期、替换、清理，按 UUID 隔离。
 */
class GameTwoFactorPendingServiceTest {
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Test
    void pendingExpiresAtDeadlineAndDoesNotLeakAcrossPlayers() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        GameTwoFactorPendingService service = new GameTwoFactorPendingService(clock);
        service.put(PLAYER, "challenge-a", clock.millis() + 300_000L, "acct0001");
        service.put(OTHER, "challenge-b", clock.millis() + 600_000L, "acct0002");
        assertEquals("challenge-a", service.get(PLAYER).challengeToken());
        assertEquals("acct0002", service.get(OTHER).account());
        clock.set(clock.millis() + 299_999L);
        assertNotNull(service.get(PLAYER));
        clock.set(clock.millis() + 1L);
        assertNull(service.get(PLAYER), "到截止时刻即过期");
        assertNotNull(service.get(OTHER));
        assertEquals(1, service.size());
    }

    @Test
    void newPasswordLoginReplacesOldPendingAndRemoveClearsOnlyOnePlayer() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        GameTwoFactorPendingService service = new GameTwoFactorPendingService(clock);
        service.put(PLAYER, "old", clock.millis() + 300_000L, "acct0001");
        service.put(PLAYER, "new", clock.millis() + 300_000L, "acct0001");
        service.put(OTHER, "other", clock.millis() + 300_000L, "acct0002");
        assertEquals("new", service.get(PLAYER).challengeToken());
        service.remove(PLAYER);
        assertNull(service.get(PLAYER));
        assertNotNull(service.get(OTHER));
    }

    @Test
    void staleCallbackCannotRemoveNewerPendingLogin() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        GameTwoFactorPendingService service = new GameTwoFactorPendingService(clock);
        service.put(PLAYER, "old", clock.millis() + 300_000L, "acct0001");
        GameTwoFactorPendingService.Pending old = service.get(PLAYER);
        service.put(PLAYER, "new", clock.millis() + 300_000L, "acct0002");
        assertFalse(service.remove(PLAYER, old), "旧回调携带旧值条件删除必须失败");
        assertEquals("new", service.get(PLAYER).challengeToken());
        assertTrue(service.remove(PLAYER, service.get(PLAYER)), "当前状态可条件清理");
        assertNull(service.get(PLAYER));
    }

    private static final class MutableClock extends Clock {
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
