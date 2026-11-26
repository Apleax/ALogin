package xyz.apleax.ALogin.Util;

import com.github.benmanes.caffeine.cache.Cache;

import java.util.UUID;

/**
 * 头像渲染缓存的键与失效规则。
 * <p>
 * 键形如 {@code 7026783d-c75e-3b2f-aa1b-30a8ba84c250|128|false}：同一玩家在不同尺寸/帽子层组合下是不同条目，
 * 换皮肤时必须整组失效，所以键统一以 mcUuid 开头。
 *
 * @author Apleax
 */
public final class AvatarCacheKeys {
    private AvatarCacheKeys() {
    }

    /**
     * 拼一个缓存键；{@code mcUuid} 为空返回 {@code null}
     */
    public static String of(UUID mcUuid, int size, boolean overlay) {
        return mcUuid == null ? null : mcUuid + "|" + size + "|" + overlay;
    }

    /**
     * 失效某个玩家的全部头像缓存条目
     */
    public static void invalidate(Cache<String, byte[]> cache, UUID mcUuid) {
        if (cache == null || mcUuid == null) return;
        String prefix = mcUuid + "|";
        cache.asMap().keySet().removeIf(key -> key.startsWith(prefix));
    }
}
