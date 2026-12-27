package xyz.apleax.ALogin.Service.TwoFactor;

import org.noear.solon.annotation.Managed;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 账号级安全状态变更互斥。按固定条带加锁，避免为每个曾登录账号常驻一个锁对象。
 * 同一线程可重入；登录验密、TOTP 校验等慢操作不应包在里面。
 *
 * @author Apleax
 */
@Managed
public class AccountLockGuard {
    private static final int STRIPES = 128;
    private final ReentrantLock[] locks = new ReentrantLock[STRIPES];

    public AccountLockGuard() {
        for (int i = 0; i < STRIPES; i++) locks[i] = new ReentrantLock();
    }

    public <T> T withLock(String account, Supplier<T> action) {
        ReentrantLock lock = locks[Math.floorMod(account == null ? 0 : account.hashCode(), STRIPES)];
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public void runLocked(String account, Runnable action) {
        withLock(account, () -> {
            action.run();
            return null;
        });
    }
}
