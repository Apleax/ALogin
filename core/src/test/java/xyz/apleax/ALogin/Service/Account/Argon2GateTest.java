package xyz.apleax.ALogin.Service.Account;

import org.junit.jupiter.api.Test;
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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T5：Argon2Gate 的并发上限、排队超时（429004）、释放与中断语义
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
    }

    @Test
    void releasesPermitWhenTaskThrows() {
        Argon2Gate gate = new Argon2Gate(1, 500);
        assertThrows(IllegalStateException.class, () -> gate.call(() -> {
            throw new IllegalStateException("boom");
        }));
        // 许可必须已释放：下一次调用能立即拿到
        assertEquals("ok", gate.call(() -> "ok"));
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
    }

    @Test
    void nullTaskRejectedAndPermitReleased() {
        Argon2Gate gate = new Argon2Gate(1, 500);
        assertThrows(NullPointerException.class, () -> gate.call(null));
        assertEquals("ok", gate.call(() -> "ok"));
        assertNull(gate.call(() -> null));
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
