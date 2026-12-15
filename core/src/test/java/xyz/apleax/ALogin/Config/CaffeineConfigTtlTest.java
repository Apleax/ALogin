package xyz.apleax.ALogin.Config;

import com.github.benmanes.caffeine.cache.Cache;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Service.Account.IpThrottleState;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * IP 冷却缓存 TTL 必须随配置变化（红队 A#8：原实现写死 10 分钟，cooldown 配大后冷却会被缓存提前淘汰）。
 *
 * @author Apleax
 */
class CaffeineConfigTtlTest {

    private static LoginThrottleProperties properties(int ipWindowMinutes, int ipCooldownMinutes) {
        return new LoginThrottleProperties() {
            @Override
            public int ipWindowMinutes() {
                return ipWindowMinutes;
            }

            @Override
            public int ipCooldownMinutes() {
                return ipCooldownMinutes;
            }
        };
    }

    private static Duration ttlOf(LoginThrottleProperties properties) {
        Cache<String, IpThrottleState> cache = new CaffeineConfig(null, null, properties).IpThrottleCache();
        return cache.policy().expireAfterWrite().orElseThrow().getExpiresAfter();
    }

    @Test
    void ttlIsMaxOfWindowAndCooldown() {
        assertEquals(Duration.ofMinutes(7), ttlOf(properties(3, 7)), "取 max(window, cooldown)");
        assertEquals(Duration.ofMinutes(8), ttlOf(properties(8, 2)), "window 更大时取 window");
        assertEquals(Duration.ofMinutes(5), ttlOf(properties(5, 5)));
    }

    @Test
    void ttlFallsBackToTenMinutesWithoutProperties() {
        Cache<String, IpThrottleState> cache = new CaffeineConfig(null, null, null).IpThrottleCache();
        assertEquals(Duration.ofMinutes(10), cache.policy().expireAfterWrite().orElseThrow().getExpiresAfter());
    }

    @Test
    void ttlUsesDefaultsWhenPropertiesAreNotInjected() {
        // 生产未注入（静态字段为 0）时 getter 回退规格默认：ip-window=10、ip-cooldown=5 → TTL=10
        assertEquals(Duration.ofMinutes(10), ttlOf(new LoginThrottleProperties()));
    }

    @Test
    void ipSendQuotaCacheStaysTwentyFourHours() {
        Cache<String, ?> cache = new CaffeineConfig(null, null, properties(3, 7)).IpSendQuotaCache();
        assertEquals(Duration.ofHours(24), cache.policy().expireAfterWrite().orElseThrow().getExpiresAfter());
    }
}
