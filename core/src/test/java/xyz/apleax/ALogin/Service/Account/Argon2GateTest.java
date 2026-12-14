package xyz.apleax.ALogin.Service.Account;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T5：Argon2Gate 的并发上限、排队超时（429004）、释放与中断语义；
 * 以及并发高水位（HWM）探针的直测上限、单调性与 INFO 日志格式。
 *
 * @author Apleax
 */
class Argon2GateTest {

    @Test
    void limitsConcurrencyToConfiguredPermits() throws Exception {
        Argon2Gate gate = new Argon2Gate(1, 5000);
        AtomicInteger inCritical = new AtomicInteger();
        AtomicInteger maxInCritical = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Thread thread = new Thread(() -> gate.call(() -> {
                int now = inCritical.incrementAndGet();
                maxInCritical.accumulateAndGet(now, Math::max);
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    inCritical.decrementAndGet();
                }
                return null;
            }));
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) thread.join(5000);
        assertEquals(1, maxInCritical.get(), "max-concurrent=1 时临界区同时最多 1 个线程");
    }

    @Test
    void allowsExactlyConfiguredNumberOfConcurrentHashes() throws Exception {
        // 前两个任务必须同时进入临界区才能互相放行；若闸门只允许 1 个会退化（超时后仍能继续）并最终 max=1
        Argon2Gate gate = new Argon2Gate(2, 5000);
        AtomicInteger inCritical = new AtomicInteger();
        AtomicInteger maxInCritical = new AtomicInteger();
        CountDownLatch firstTwo = new CountDownLatch(2);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Thread thread = new Thread(() -> gate.call(() -> {
                int now = inCritical.incrementAndGet();
                maxInCritical.accumulateAndGet(now, Math::max);
                firstTwo.countDown();
                try {
                    firstTwo.await(2, TimeUnit.SECONDS);
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    inCritical.decrementAndGet();
                }
                return null;
            }));
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) thread.join(8000);
        assertEquals(2, maxInCritical.get(), "max-concurrent=2 时临界区应恰好能同时进入 2 个线程");
    }

    @Test
    void queueTimeoutThrowsLoginBusy() throws Exception {
        Argon2Gate gate = new Argon2Gate(1, 50);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> gate.call(() -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        holder.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS), "第一个任务应能拿到许可");

        ApiException error = assertThrows(ApiException.class, () -> gate.call(() -> "never"));
        assertEquals(ErrorCode.LOGIN_BUSY, error.errorCode());
        Object data = error.data();
        assertInstanceOf(Map.class, data);
        Object retryAfterSeconds = ((Map<?, ?>) data).get("retryAfterSeconds");
        assertNotNull(retryAfterSeconds, "429004 必须带 retryAfterSeconds");
        // 50ms 超时向上取整为 1 秒
        assertEquals(1L, retryAfterSeconds);

        release.countDown();
        holder.join(5000);
        assertEquals(0, gate.inFlight(), "超时分支不得泄漏在飞计数（finally 不会被执行到，计数也不应增加）");
        assertEquals(1, gate.highWaterMark(), "持有者实际进入过临界区，高水位应为 1");
    }

    @Test
    void releasesPermitWhenTaskThrows() {
        Argon2Gate gate = new Argon2Gate(1, 500);
        assertThrows(IllegalStateException.class, () -> gate.call(() -> {
            throw new IllegalStateException("boom");
        }));
        // 许可与在飞计数都必须已释放：下一次调用能立即拿到
        assertEquals("ok", gate.call(() -> "ok"));
        assertEquals(0, gate.inFlight(), "异常路径的 finally 必须把在飞计数归零");
        assertEquals(1, gate.highWaterMark(), "异常任务实际持有过许可");
    }

    @Test
    void interruptDuringWaitRestoresFlagAndThrowsInterrupted() throws Exception {
        Argon2Gate gate = new Argon2Gate(1, 5000);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> gate.call(() -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        holder.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));

        AtomicReference<Throwable> caught = new AtomicReference<>();
        AtomicBoolean interruptFlag = new AtomicBoolean(false);
        Thread waiter = new Thread(() -> {
            try {
                gate.call(() -> "never");
            } catch (Throwable t) {
                caught.set(t);
                interruptFlag.set(Thread.currentThread().isInterrupted());
            }
        });
        waiter.start();
        // 等到 waiter 真正阻塞在 tryAcquire 上再打断，避免竞态
        waitUntilWaiting(waiter);
        waiter.interrupt();
        waiter.join(3000);

        assertInstanceOf(ApiException.class, caught.get());
        assertEquals(ErrorCode.REQUEST_INTERRUPTED, ((ApiException) caught.get()).errorCode());
        assertTrue(interruptFlag.get(), "中断时必须恢复中断标志");

        release.countDown();
        holder.join(5000);
        assertEquals(0, gate.inFlight(), "中断分支的等待者未获得许可，在飞计数不得残留");
        assertEquals(1, gate.highWaterMark(), "只有持有者实际进入过临界区");
    }

    @Test
    void directlyMeasuresHighWaterMarkAtConfiguredLimit() throws Exception {
        // 直测上限：max-concurrent=2，10 个线程并发，每次在临界区 sleep 50ms
        Argon2Gate gate = new Argon2Gate(2, 5000);
        AtomicInteger maxInFlightSeen = new AtomicInteger();
        AtomicBoolean exceeded = new AtomicBoolean(false);
        CountDownLatch firstTwo = new CountDownLatch(2);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Thread thread = new Thread(() -> gate.call(() -> {
                int now = gate.inFlight();
                if (now > 2) exceeded.set(true);
                maxInFlightSeen.accumulateAndGet(now, Math::max);
                firstTwo.countDown();
                try {
                    firstTwo.await(2, TimeUnit.SECONDS);
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) thread.join(8000);

        assertFalse(exceeded.get(), "临界区内从未观察到 inFlight > 2");
        assertTrue(maxInFlightSeen.get() <= 2, "临界区观测到的最大在飞数不得超过 2，实际 " + maxInFlightSeen.get());
        assertEquals(2, maxInFlightSeen.get(), "10 线程并发时应恰好观测到 2 个在飞许可");
        assertEquals(2, gate.highWaterMark(), "直测高水位必须等于上限 2");
        assertEquals(0, gate.inFlight(), "全部结束后在飞许可数必须归零");
    }

    @Test
    void highWaterMarkIsOneWithSinglePermit() throws Exception {
        Argon2Gate gate = new Argon2Gate(1, 5000);
        AtomicInteger maxInFlightSeen = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Thread thread = new Thread(() -> gate.call(() -> {
                maxInFlightSeen.accumulateAndGet(gate.inFlight(), Math::max);
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) thread.join(5000);

        assertEquals(1, maxInFlightSeen.get(), "max-concurrent=1 时临界区只可能在飞 1 个");
        assertEquals(1, gate.highWaterMark(), "边界：HWM 恒为 1");
        assertEquals(0, gate.inFlight());
    }

    @Test
    void highWaterMarkIsMonotonic() throws Exception {
        Argon2Gate gate = new Argon2Gate(2, 5000);
        assertEquals("ok", gate.call(() -> "ok"));
        assertEquals(1, gate.highWaterMark(), "单次调用后高水位应为 1");

        CountDownLatch firstTwo = new CountDownLatch(2);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread thread = new Thread(() -> gate.call(() -> {
                firstTwo.countDown();
                try {
                    firstTwo.await(2, TimeUnit.SECONDS);
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) thread.join(8000);
        assertEquals(2, gate.highWaterMark(), "第二批并发把高水位抬到上限 2");

        // 再来一批（串行）调用，高水位不得回退
        for (int i = 0; i < 3; i++) gate.call(() -> null);
        assertEquals(2, gate.highWaterMark(), "高水位单调不减");
        assertEquals(0, gate.inFlight());
    }

    @Test
    void logsHighWaterMarkInfoInGrepFriendlyFormat() throws Exception {
        LogCapture capture = attachLogCapture();
        try {
            Argon2Gate gate = new Argon2Gate(2, 5000);
            CountDownLatch bothInside = new CountDownLatch(2);
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Thread thread = new Thread(() -> gate.call(() -> {
                    bothInside.countDown();
                    try {
                        bothInside.await(2, TimeUnit.SECONDS);
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }));
                threads.add(thread);
                thread.start();
            }
            for (Thread thread : threads) thread.join(8000);

            List<String> lines = capture.appender().list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.startsWith("Argon2 并发高水位："))
                    .toList();
            assertTrue(lines.contains("Argon2 并发高水位：2（上限 2，排队超时 5000ms）"),
                    "HWM=2 的 INFO 行必须是可 grep 的固定格式，实际：" + lines);
            assertTrue(lines.size() <= 2, "生命周期内最多 max-concurrent 条（不会刷屏），实际：" + lines);
            assertTrue(lines.stream().allMatch(message ->
                            message.matches("Argon2 并发高水位：\\d+（上限 2，排队超时 5000ms）")),
                    "每行格式必须一致，实际：" + lines);
            assertEquals(2, gate.highWaterMark());
        } finally {
            detachLogCapture(capture);
        }
    }

    /**
     * 临时把 {@link Argon2Gate} 的 logger 挂上内存 appender（测试结束后恢复原级别并摘除）
     */
    private static LogCapture attachLogCapture() {
        Logger logger = (Logger) LoggerFactory.getLogger(Argon2Gate.class);
        Level previous = logger.getLevel();
        logger.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return new LogCapture(appender, previous);
    }

    private static void detachLogCapture(LogCapture capture) {
        Logger logger = (Logger) LoggerFactory.getLogger(Argon2Gate.class);
        logger.detachAppender(capture.appender());
        capture.appender().stop();
        logger.setLevel(capture.previousLevel());
    }

    private record LogCapture(ListAppender<ILoggingEvent> appender, Level previousLevel) {
    }

    @Test
    void nullTaskRejectedAndPermitReleased() {
        Argon2Gate gate = new Argon2Gate(1, 500);
        assertThrows(NullPointerException.class, () -> gate.call(null));
        assertEquals("ok", gate.call(() -> "ok"));
        assertNull(gate.call(() -> null));
        assertEquals(0, gate.inFlight(), "空 task 的 NPE 也必须经 finally 归零在飞计数");
    }

    private static void waitUntilWaiting(Thread thread) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < deadline) {
            Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) return;
            Thread.sleep(5);
        }
        throw new AssertionError("线程没有进入等待状态：" + thread.getState());
    }
}
