package xyz.apleax.ALogin.Util;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证码两阶段消费（红队 A#6）：validate 只校验不消费，consume 原子消费；
 * checkVerifyCode 的原有"校验即消费"语义保持不变。
 *
 * @author Apleax
 */
class VerifyCodeUtilTest {
    private static final String CODE = "Ab3x";
    private static final VerifyCodeKey KEY = new VerifyCodeKey("code@test.local", VerifyCodeType.LOGIN);

    private LoadingCache<VerifyCodeKey, VerifyCodePOJO> cache;

    private static LoadingCache<VerifyCodeKey, VerifyCodePOJO> newCache() {
        return Caffeine.newBuilder()
                .maximumSize(16)
                .expireAfterWrite(Duration.ofMinutes(30))
                .build(key -> new VerifyCodePOJO(CODE, null));
    }

    @BeforeEach
    void setUp() {
        cache = newCache();
        cache.get(KEY); // 预热：模拟"已发码"
    }

    // ===== 两阶段：validate 不消费 =====

    @Test
    void validatePassesWithoutConsuming() {
        assertFalse(VerifyCodeUtil.validateVerifyCode(cache, KEY, CODE), "第一次 validate 应通过");
        assertNotNull(cache.getIfPresent(KEY), "validate 不得移除缓存项");
        assertFalse(VerifyCodeUtil.validateVerifyCode(cache, KEY, " " + CODE + " "), "trim 后仍应通过（不消费）");
        assertNotNull(cache.getIfPresent(KEY));

        assertTrue(VerifyCodeUtil.consumeVerifyCode(cache, KEY, CODE), "validate 之后 consume 必须成功");
        assertNull(cache.getIfPresent(KEY), "consume 成功应移除缓存项");
        assertFalse(VerifyCodeUtil.consumeVerifyCode(cache, KEY, CODE), "二次 consume 必须失败");
    }

    @Test
    void consumeFailsForWrongCodeAndKeepsEntry() {
        assertFalse(VerifyCodeUtil.consumeVerifyCode(cache, KEY, "Wr0ng"));
        assertNotNull(cache.getIfPresent(KEY), "码不匹配时不得移除");
        assertTrue(VerifyCodeUtil.consumeVerifyCode(cache, KEY, CODE));
    }

    // ===== 失败计数/作废语义不变 =====

    @Test
    void fiveWrongValidationsInvalidateTheCode() {
        for (int i = 0; i < 4; i++) {
            assertTrue(VerifyCodeUtil.validateVerifyCode(cache, KEY, "Wr0ng"));
            assertNotNull(cache.getIfPresent(KEY), "前 4 次失败只计数不作废");
        }
        assertTrue(VerifyCodeUtil.validateVerifyCode(cache, KEY, "Wr0ng"));
        assertNull(cache.getIfPresent(KEY), "第 5 次失败后码作废");
        assertTrue(VerifyCodeUtil.validateVerifyCode(cache, KEY, CODE), "作废后正确码也验不过");
        assertFalse(VerifyCodeUtil.consumeVerifyCode(cache, KEY, CODE));
    }

    @Test
    void validateFailsWhenKeyMissing() {
        cache.invalidate(KEY);
        assertTrue(VerifyCodeUtil.validateVerifyCode(cache, KEY, CODE));
        assertFalse(VerifyCodeUtil.consumeVerifyCode(cache, KEY, CODE));
    }

    // ===== checkVerifyCode 兼容语义（校验 + 消费） =====

    @Test
    void checkVerifyCodeStillConsumesOnSuccess() {
        assertFalse(VerifyCodeUtil.checkVerifyCode(cache, KEY, CODE), "正确码：check 返回 false（通过）");
        assertNull(cache.getIfPresent(KEY), "check 通过后必须消费");
        assertTrue(VerifyCodeUtil.checkVerifyCode(cache, KEY, CODE), "已消费：再 check 必须失败");
    }

    @Test
    void checkVerifyCodeCountsFailures() {
        assertTrue(VerifyCodeUtil.checkVerifyCode(cache, KEY, "Wr0ng"));
        assertNotNull(cache.getIfPresent(KEY));
        assertFalse(VerifyCodeUtil.checkVerifyCode(cache, KEY, CODE));
    }
}
