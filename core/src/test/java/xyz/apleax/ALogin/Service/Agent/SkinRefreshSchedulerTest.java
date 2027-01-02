package xyz.apleax.ALogin.Service.Agent;

import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.Service.User.SkinPropertiesService;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 换肤刷新调度：按玩家防抖、广播最小间隔、广播时重读当前皮肤、取消后旧任务不生效。
 */
class SkinRefreshSchedulerTest {
    private static final UUID PLAYER = UUID.fromString("7026783d-c75e-3b2f-aa1b-30a8ba84c250");
    private static final GameProfile.Property A = texture("value-a", "signature-a");
    private static final GameProfile.Property B = texture("value-b", "signature-b");
    private static final GameProfile.Property C = texture("value-c", "signature-c");

    @Test
    void debouncesRapidSwitchesAndBroadcastsLatestOnly() {
        Fixture f = new Fixture(true);
        f.clock.set(1_000);
        f.properties.set(List.of(A));
        f.scheduler.schedule(PLAYER);
        ManualTimer.Task first = f.timer.last();
        assertEquals(300L, first.delayMillis, "首次切换后等待防抖静默期");

        f.clock.set(1_150);
        f.properties.set(List.of(B));
        f.scheduler.schedule(PLAYER);
        ManualTimer.Task second = f.timer.last();
        assertTrue(first.cancelled, "新的切换应取消尚未触发的旧任务");
        assertFalse(second.cancelled);
        assertEquals(300L, second.delayMillis, "防抖时间从最后一次切换重新计算");

        // 即使旧任务已经开始执行，代次校验也必须阻止它广播旧皮肤
        f.clock.set(1_450);
        first.run();
        assertTrue(f.calls.isEmpty(), "已取消的旧任务不能广播");

        second.run();
        assertEquals(List.of(B), f.calls, "只广播最后一次切换对应的当前皮肤");
    }

    @Test
    void enforcesMinimumIntervalThenCatchesUpToLatest() {
        Fixture f = new Fixture(true);
        f.clock.set(1_000);
        f.properties.set(List.of(A));
        f.scheduler.schedule(PLAYER);
        ManualTimer.Task first = f.timer.last();

        f.clock.set(1_300);
        first.run();
        assertEquals(List.of(A), f.calls);

        // 广播 A 后 200ms 又切 B；仍需等到 A 广播后满 1000ms 才允许再次广播
        f.clock.set(1_500);
        f.properties.set(List.of(B));
        f.scheduler.schedule(PLAYER);
        ManualTimer.Task second = f.timer.last();
        assertEquals(800L, second.delayMillis, "900ms 应大于静默期，按最短广播间隔 1000ms 顺延");

        f.clock.set(2_300);
        second.run();
        assertEquals(List.of(A, B), f.calls, "静默窗结束后补发当前最新的 B");
    }

    @Test
    void broadcastReadsOnlyCurrentTexturesAndIgnoresUnusable() {
        Fixture f = new Fixture(true);
        f.clock.set(1_000);
        f.properties.set(List.of(
                new GameProfile.Property("other", "value-x", "signature-x"),
                new GameProfile.Property("textures", "x".repeat(SkinRefreshScheduler.MAX_VALUE_CHARS + 1), "sig")));
        f.scheduler.schedule(PLAYER);
        f.clock.set(1_300);
        f.timer.last().run();
        assertTrue(f.calls.isEmpty(), "非 textures 或超长纹理字段不广播");

        // 前一次没有真正广播，不应占用最小广播间隔
        f.clock.set(1_300);
        f.properties.set(List.of(
                new GameProfile.Property("other", "value-x", "signature-x"),
                new GameProfile.Property("textures", "value-ok",
                        "s".repeat(SkinRefreshScheduler.MAX_SIGNATURE_CHARS + 1)),
                C));
        f.scheduler.schedule(PLAYER);
        assertEquals(300L, f.timer.last().delayMillis);
        f.clock.set(1_600);
        f.timer.last().run();
        assertEquals(List.of(C), f.calls);
    }

    @Test
    void disabledOrNullScheduleDoesNothing() {
        Fixture disabled = new Fixture(false);
        disabled.scheduler.schedule(PLAYER);
        disabled.scheduler.schedule(null);
        assertTrue(disabled.timer.tasks.isEmpty());
        assertTrue(disabled.calls.isEmpty());

        Fixture enabled = new Fixture(true);
        enabled.scheduler.schedule(null);
        assertTrue(enabled.timer.tasks.isEmpty());
    }

    @Test
    void timerRejectionDoesNotEscapeSchedule() {
        Fixture f = new Fixture(true, (task, delayMillis) -> {
            throw new IllegalStateException("executor stopped");
        });
        f.properties.set(List.of(A));
        f.scheduler.schedule(PLAYER);
        assertTrue(f.calls.isEmpty());
    }

    private static GameProfile.Property texture(String value, String signature) {
        return new GameProfile.Property("textures", value, signature);
    }

    private static final class Fixture {
        final MutableClock clock = new MutableClock(0);
        final AtomicReference<List<GameProfile.Property>> properties = new AtomicReference<>(List.of());
        final ManualTimer timer = new ManualTimer();
        final List<GameProfile.Property> calls = new ArrayList<>();
        final SkinRefreshScheduler scheduler;

        Fixture(boolean enabled) {
            this(enabled, null);
        }

        Fixture(boolean enabled, SkinRefreshScheduler.Timer timerOverride) {
            this.scheduler = new SkinRefreshScheduler(propertiesService(properties), this::record,
                    enabled, 300L, 1_000L, clock, timerOverride == null ? timer : timerOverride);
        }

        private static SkinPropertiesService propertiesService(
                AtomicReference<List<GameProfile.Property>> properties) {
            return new SkinPropertiesService(null) {
                @Override
                public List<GameProfile.Property> get(UUID mcUuid) {
                    return properties.get();
                }
            };
        }

        private void record(UUID playerUuid, String value, String signature) {
            assertSame(PLAYER, playerUuid);
            calls.add(new GameProfile.Property("textures", value, signature));
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis = new AtomicLong();

        MutableClock(long millis) {
            this.millis.set(millis);
        }

        void set(long value) {
            millis.set(value);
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
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }

    private static final class ManualTimer implements SkinRefreshScheduler.Timer {
        final List<Task> tasks = new ArrayList<>();

        @Override
        public SkinRefreshScheduler.Cancellable schedule(Runnable task, long delayMillis) {
            Task scheduled = new Task(task, delayMillis);
            tasks.add(scheduled);
            return () -> scheduled.cancelled = true;
        }

        Task last() {
            return tasks.getLast();
        }

        private static final class Task implements Runnable {
            private final Runnable delegate;
            private final long delayMillis;
            private boolean cancelled;

            private Task(Runnable delegate, long delayMillis) {
                this.delegate = delegate;
                this.delayMillis = delayMillis;
            }

            @Override
            public void run() {
                delegate.run();
            }
        }
    }
}
