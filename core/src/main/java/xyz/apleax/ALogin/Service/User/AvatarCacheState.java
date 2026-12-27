package xyz.apleax.ALogin.Service.User;

import com.github.benmanes.caffeine.cache.Cache;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Config.CaffeineConfig;
import xyz.apleax.ALogin.Util.AvatarCacheKeys;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 玩家头像缓存的共享状态：版本号与“暂无皮肤行”的负缓存。
 * <p>
 * {@link AvatarServiceImpl} 是 Dami LPC provider，运行时可能存在 provider 与注入实例两份；
 * 版本号和负缓存必须放在独立共享的单例状态中，否则 {@code SkinLibrary/Use}、首次上传调用
 * {@code invalidate} 只会更新另一份实例，已缓存的匿名占位头像要等负缓存 TTL(1 分钟) 过期才刷新。
 *
 * @author Apleax
 */
@Managed
public class AvatarCacheState {
    /**
     * 版本号分段数：按 mcUuid 散列到固定槽位，槽位共享只会多失效、不会串图
     */
    private static final int VERSION_STRIPES = 1024;

    private final AtomicLongArray versions = new AtomicLongArray(VERSION_STRIPES);

    /**
     * 已知“没有皮肤行”的玩家：短 TTL，避免每次请求都查库
     */
    private final Cache<@NotNull String, Boolean> missCache = CaffeineConfig.avatarMissCache();

    /**
     * 某玩家当前的头像缓存版本号
     */
    public long currentVersion(UUID mcUuid) {
        return versions.get(stripeOf(mcUuid));
    }

    /**
     * 当前版本是否已标记“该玩家没有皮肤行”
     */
    public boolean isKnownMissing(UUID mcUuid, long version) {
        return missCache.getIfPresent(AvatarCacheKeys.ofMiss(mcUuid, version)) != null;
    }

    /**
     * 标记某版本下该玩家没有皮肤行
     */
    public void markMissing(UUID mcUuid, long version) {
        missCache.put(AvatarCacheKeys.ofMiss(mcUuid, version), Boolean.TRUE);
    }

    /**
     * 皮肤写入后递增版本并清掉该玩家的负缓存条目；旧版本键不会再次被查到
     */
    public void invalidate(UUID mcUuid) {
        if (mcUuid == null) return;
        versions.incrementAndGet(stripeOf(mcUuid));
        String prefix = mcUuid + "|";
        missCache.asMap().keySet().removeIf(key -> key.startsWith(prefix));
    }

    private static int stripeOf(UUID mcUuid) {
        return Math.floorMod(mcUuid.hashCode(), VERSION_STRIPES);
    }
}
