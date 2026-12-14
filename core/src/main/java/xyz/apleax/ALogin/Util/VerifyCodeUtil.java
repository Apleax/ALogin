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
        return !cache.asMap().remove(key, code);
    }
}
