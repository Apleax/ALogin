package xyz.apleax.ALogin.Config;

import com.github.benmanes.caffeine.cache.Cache;
import org.junit.jupiter.api.Test;

import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 头像渲染缓存的容量行为：按字节限额时权重累加、超限淘汰。
 * <p>
 * 直接用 {@link CaffeineConfig#AvatarRenderCache()} 构造的实例，测的就是运行时那份配置。
 *
 * @author Apleax
 */
class AvatarRenderCacheTest {
    /**
     * 与 {@link CaffeineConfig} 里的 32MB 对齐：这里不从私有常量读，避免测试跟着实现改成恒真
     */
    private static final long CAP_BYTES = 32L * 1024 * 1024;

    private static Cache<String, byte[]> cache() {
        return new CaffeineConfig(null, null, null).AvatarRenderCache();
    }

    @Test
    void weigherCountsActualBytes() {
        Cache<String, byte[]> cache = cache();
        cache.put("a", new byte[100]);
        cache.put("b", new byte[1_000]);
        cache.put("c", new byte[10_000]);
        cache.cleanUp();
        OptionalLong weighted = cache.policy().eviction().orElseThrow().weightedSize();
        assertTrue(weighted.isPresent(), "配了 weigher 之后 weightedSize 必须可用");
        assertEquals(11_100, weighted.getAsLong(), "权重应当就是 PNG 字节数之和");
    }

    @Test
    void totalBytesStayUnderCapWhenOverfilled() {
        Cache<String, byte[]> cache = cache();
        int entryBytes = 24 * 1024;
        int capacity = (int) (CAP_BYTES / entryBytes);
        int inserts = capacity + 300;
        byte[] payload = new byte[entryBytes];
        for (int i = 0; i < inserts; i++) cache.put("k" + i, payload);
        cache.cleanUp();

        long weighted = cache.policy().eviction().orElseThrow().weightedSize().orElse(-1);
        assertTrue(weighted <= CAP_BYTES, "总字节必须压在 32MB 以内，实际 " + weighted);
        assertTrue(cache.estimatedSize() < inserts, "超限必须发生淘汰，实际保留 " + cache.estimatedSize());
        assertTrue(cache.estimatedSize() >= capacity - 100, "不应过度淘汰，实际保留 " + cache.estimatedSize());
        // 最近写入的条目应当还在
        assertNotNull(cache.getIfPresent("k" + (inserts - 1)), "最近写入的条目不应被淘汰");
        assertNull(cache.getIfPresent("k0"), "最早写入的条目应当已被淘汰");
    }

    @Test
    void mixedSizesShareOneByteBudget() {
        Cache<String, byte[]> cache = cache();
        // 大量小条目 + 少量大条目，总计超限
        for (int i = 0; i < 2_000; i++) cache.put("small" + i, new byte[300]);
        byte[] big = new byte[23 * 1024];
        for (int i = 0; i < 1_500; i++) cache.put("big" + i, big);
        cache.cleanUp();

        long weighted = cache.policy().eviction().orElseThrow().weightedSize().orElse(-1);
        assertTrue(weighted <= CAP_BYTES, "混合尺寸下总字节仍需受限，实际 " + weighted);
        assertTrue(cache.estimatedSize() < 3_500, "应淘汰掉一部分，实际 " + cache.estimatedSize());
    }

    @Test
    void oversizedSingleEntryDoesNotBlowTheBudget() {
        Cache<String, byte[]> cache = cache();
        cache.put("normal", new byte[1_000]);
        cache.put("huge", new byte[(int) CAP_BYTES + 1024]);
        cache.cleanUp();
        long weighted = cache.policy().eviction().orElseThrow().weightedSize().orElse(-1);
        assertTrue(weighted <= CAP_BYTES, "单条超过上限也不应让总字节突破，实际 " + weighted);
    }
}
