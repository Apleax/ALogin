package xyz.apleax.ALogin.Util;

import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;

/**
 * 验证码工具：只负责验证码的缓存/校验；邮件发送委托给 {@link MailUtil#sendVerifyCodeAsync}。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public final class VerifyCodeUtil {
    private static final int MAX_ATTEMPTS = 5;

    @Inject("VerifyCode")
    private static LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> verifyCodeCache;

    public VerifyCodeUtil() {
    }

    /**
     * 异步发送验证码邮件
     *
     * @param email      收件人邮箱
     * @param verifyCode 验证码
     * @return 是否成功提交发送
     */
    public static boolean sendAsync(String email, String verifyCode) {
        return MailUtil.sendVerifyCodeAsync(email, verifyCode);
    }

    /**
     * 校验验证码；通过后原子消费（防止同一验证码被并发双花），连续失败达到阈值则锁定
     *
     * @param key        验证码缓存键
     * @param verifyCode 验证码
     * @return 是否校验失败（true = 失败，false = 通过）
     */
    public static boolean checkVerifyCode(VerifyCodeKey key, String verifyCode) {
        return checkVerifyCode(verifyCodeCache, key, verifyCode);
    }

    /**
     * 同 {@link #checkVerifyCode(VerifyCodeKey, String)}，但显式传入缓存。
     * <p>
     * 抽这个重载是为了让新调用方（登录限流的挑战态校验）能注入自己的缓存实例做单测：
     * 静态注入的 {@link #verifyCodeCache} 在非容器测试里不可用。语义与上面完全一致。
     *
     * @param cache      验证码缓存
     * @param key        验证码缓存键
     * @param verifyCode 验证码
     * @return 是否校验失败（true = 失败，false = 通过）
     */
    public static boolean checkVerifyCode(LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> cache,
                                          VerifyCodeKey key, String verifyCode) {
        if (validateVerifyCode(cache, key, verifyCode)) return true;
        // 校验通过后再原子消费：并发双花时 remove 失败 → 仍按失败返回（与原实现一致）
        return !consumeVerifyCode(cache, key, verifyCode);
    }

    /**
     * <b>只校验、不消费</b>验证码（两阶段消费的第一阶段）：语义与 {@link #checkVerifyCode} 的失败计数
     * 完全一致（trim、连续失败 {@value #MAX_ATTEMPTS} 次作废），但通过时<b>不会</b>移除缓存项，
     * 供"校验之后还有可能失败的高成本步骤（Argon2 闸门/限流准入）"使用。
     * <p>
     * 注意返回值沿用既有风格：<b>true = 校验失败</b>，false = 通过。通过后必须再调用
     * {@link #consumeVerifyCode} 才算真正消费。
     *
     * @param cache      验证码缓存
     * @param key        验证码缓存键
     * @param verifyCode 验证码
     * @return true = 失败（不存在/不匹配/已作废）；false = 通过（未消费）
     */
    public static boolean validateVerifyCode(LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> cache,
                                             VerifyCodeKey key, String verifyCode) {
        VerifyCodePOJO code = cache.getIfPresent(key);
        if (code == null) {
            log.debug("验证码校验失败：缓存无对应记录（可能已过期、服务重启或从未发送），key={}", key);
            return true;
        }
        if (verifyCode == null || !code.getVerifyCode().equals(verifyCode.trim())) {
            if (code.recordFailure(MAX_ATTEMPTS)) {
                cache.invalidate(key);
                log.warn("验证码错误次数过多已锁定，key={}", key);
            }
            log.debug("验证码校验失败：验证码不匹配，key={}", key);
            return true;
        }
        return false;
    }

    /**
     * 只校验不消费的便捷重载（使用静态注入的生产缓存）
     *
     * @return true = 失败；false = 通过（未消费）
     */
    public static boolean validateVerifyCode(VerifyCodeKey key, String verifyCode) {
        return validateVerifyCode(verifyCodeCache, key, verifyCode);
    }

    /**
     * <b>原子消费</b>验证码（两阶段消费的第二阶段）：当且仅当缓存中该 key 的验证码仍等于传入值时才移除。
     * <p>
     * 不做失败计数（那是 {@link #validateVerifyCode} 的职责），调用方应先 validate 再 consume。
     *
     * @param cache      验证码缓存
     * @param key        验证码缓存键
     * @param verifyCode 验证码
     * @return true = 消费成功（本次调用移除了缓存项）；false = 已被消费/不存在/不匹配
     */
    public static boolean consumeVerifyCode(LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> cache,
                                            VerifyCodeKey key, String verifyCode) {
        VerifyCodePOJO code = cache.getIfPresent(key);
        if (code == null) return false;
        if (verifyCode == null || !code.getVerifyCode().equals(verifyCode.trim())) return false;
        // ConcurrentMap#remove(key, value)：只有当缓存项仍是本次校验到的那一份时才移除，天然防双花
        return cache.asMap().remove(key, code);
    }

    /**
     * 原子消费的便捷重载（使用静态注入的生产缓存）
     *
     * @return true = 消费成功；false = 已被消费/不存在/不匹配
     */
    public static boolean consumeVerifyCode(VerifyCodeKey key, String verifyCode) {
        return consumeVerifyCode(verifyCodeCache, key, verifyCode);
    }
}
