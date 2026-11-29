package xyz.apleax.ALogin.Util;

import com.github.benmanes.caffeine.cache.Cache;

import java.util.UUID;

/**
 * 头像渲染缓存的键与失效规则。
 * <p>
 * 键形如 {@code 7026783d-c75e-3b2f-aa1b-30a8ba84c250|128|false}，以 mcUuid 开头以便整组失效。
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
