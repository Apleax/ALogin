package xyz.apleax.ALogin.Service.TwoFactor;

import org.noear.solon.annotation.Managed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 密码登录第二步的短期挑战。只存挑战令牌的 SHA-256，不把明文令牌当键；
 * 单次消费、最多错 5 次、5 分钟过期。沿用单实例内存模型，重启即全部作废。
 *
 * @author Apleax
 */
@Managed
public class TwoFactorChallengeService {
    public static final long TTL_SECONDS = 300L;
    public static final int MAX_ATTEMPTS = 5;
    private static final int MAX_ENTRIES = 10_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Clock clock;
    private final LinkedHashMap<String, Entry> challenges = new LinkedHashMap<>();

    public TwoFactorChallengeService() {
        this(Clock.systemUTC());
    }

    private TwoFactorChallengeService(Clock clock) {
        this.clock = clock;
    }

    public static TwoFactorChallengeService forTest(Clock clock) {
        return new TwoFactorChallengeService(clock);
    }

    public synchronized Issued issue(LoginChallengeData data) {
        long now = clock.millis();
        purgeExpired(now);
        while (challenges.size() >= MAX_ENTRIES) {
            Iterator<String> it = challenges.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        long expiresAt = now + TTL_SECONDS * 1000L;
        challenges.put(hash(token), new Entry(data, expiresAt));
        return new Issued(token, expiresAt);
    }

    /**
     * 读取仍有效挑战的上下文，不消费。
     */
    public synchronized LoginChallengeData find(String token) {
        Entry entry = liveEntry(token);
        return entry == null ? null : entry.data;
    }

    /**
     * 记一次错误尝试；达到上限立即移除挑战。
     */
    public synchronized void recordFailure(String token) {
        String key = key(token);
        if (key == null) return;
        Entry entry = liveEntry(token);
        if (entry == null) return;
        entry.attempts++;
        if (entry.attempts >= MAX_ATTEMPTS) challenges.remove(key);
    }

    /**
     * 原子消费一次；并发两个请求只有一个返回 true。
     */
    public synchronized boolean consume(String token) {
        String key = key(token);
        if (key == null) return false;
        Entry entry = liveEntry(token);
        if (entry == null) return false;
        challenges.remove(key);
        return true;
    }

    /**
     * 首次开启、暂停/恢复、解绑或重置密码时作废该账号全部未完成挑战。
     */
    public synchronized void invalidateAccount(String account) {
        challenges.entrySet().removeIf(entry -> entry.getValue().data.account().equals(account));
    }

    public synchronized int size() {
        purgeExpired(clock.millis());
        return challenges.size();
    }

    public synchronized void clear() {
        challenges.clear();
    }

    private Entry liveEntry(String token) {
        String key = key(token);
        if (key == null) return null;
        Entry entry = challenges.get(key);
        if (entry == null) return null;
        if (entry.expiresAt <= clock.millis()) {
            challenges.remove(key);
            return null;
        }
        return entry;
    }

    private void purgeExpired(long now) {
        challenges.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
    }

    private static String key(String token) {
        if (token == null || token.isBlank()) return null;
        return hash(token.trim());
    }

    private static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Entry {
        private final LoginChallengeData data;
        private final long expiresAt;
        private int attempts;

        private Entry(LoginChallengeData data, long expiresAt) {
            this.data = data;
            this.expiresAt = expiresAt;
        }
    }

    public record Issued(String challengeToken, long expiresAt) {
    }
}
