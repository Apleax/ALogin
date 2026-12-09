package xyz.apleax.ALogin.Util;

import com.github.benmanes.caffeine.cache.Cache;

import java.util.UUID;

/**
 * 头像渲染缓存的键与失效规则。
 * <p>
 * 玩家头像键形如 {@code 7026783d-c75e-3b2f-aa1b-30a8ba84c250|v3|128|false}，以 mcUuid 开头，
 * {@code v3} 是换肤时递增的版本号；衣柜预览键形如 {@code lib:9001|128|false}，以条目 id 区分。
 *
 * @author Apleax
 */
public final class AvatarCacheKeys {
    private static final String LIBRARY_PREFIX = "lib:";

    private AvatarCacheKeys() {
    }

    /**
     * 拼一个玩家头像缓存键；{@code version} 必须是当前皮肤版本，否则会命中旧图。{@code mcUuid} 为空返回 {@code null}
     */
    public static String of(UUID mcUuid, long version, int size, boolean overlay) {
        return mcUuid == null ? null : mcUuid + "|v" + version + "|" + size + "|" + overlay;
    }

    /**
     * 拼一个"该玩家没有皮肤"负缓存的键；换肤后版本递增，旧键不再命中
     */
    public static String ofMiss(UUID mcUuid, long version) {
        return mcUuid == null ? null : mcUuid + "|v" + version + "|miss";
    }

    /**
     * 拼一个衣柜预览缓存键；键里带账号，避免不同账号拿到同一条目的缓存
     */
    public static String ofLibrary(String account, long itemId, int size, boolean overlay) {
        return LIBRARY_PREFIX + itemId + "|" + size + "|" + overlay + "|" + account;
    }

    /**
     * 失效某个玩家的全部头像缓存条目
     */
    public static void invalidate(Cache<String, byte[]> cache, UUID mcUuid) {
        if (cache == null || mcUuid == null) return;
        String prefix = mcUuid + "|";
        cache.asMap().keySet().removeIf(key -> key.startsWith(prefix));
    }

    /**
     * 失效某个衣柜条目的全部预览缓存
     */
    public static void invalidateLibrary(Cache<String, byte[]> cache, long itemId) {
        if (cache == null) return;
        String prefix = LIBRARY_PREFIX + itemId + "|";
        cache.asMap().keySet().removeIf(key -> key.startsWith(prefix));
    }
}
