package xyz.apleax.ALogin.Service.User;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.SQL.Service.ISkinService;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 按 mcUuid 缓存当前生效皮肤的 textures 属性。
 * <p>
 * 缓存键带版本号：换肤后 {@link #invalidate(UUID)} 递增版本，旧版本的重载结果不会再被读到。
 *
 * @author Apleax
 */
@Slf4j
@Managed
public class SkinPropertiesService {
    private static final int VERSION_STRIPES = 1024;

    private final ISkinService skinService;
    private final LoadingCache<String, List<GameProfile.Property>> cache;
    private final AtomicLongArray versions = new AtomicLongArray(VERSION_STRIPES);

    public SkinPropertiesService(@Ds("DataBase") ISkinService skinService) {
        this.skinService = skinService;
        this.cache = Caffeine.newBuilder()
                .maximumSize(3_000)
                .initialCapacity(2_000)
                .expireAfterAccess(Duration.ofHours(12))
                .refreshAfterWrite(Duration.ofHours(1))
                .recordStats()
                .build(this::load);
    }

    /**
     * 取玩家当前生效皮肤的 textures 属性；无皮肤行或属性为空时返回空列表
     */
    public List<GameProfile.Property> get(UUID mcUuid) {
        if (mcUuid == null) return List.of();
        return cache.get(cacheKey(mcUuid));
    }

    /**
     * 换肤后递增该玩家的缓存版本
     */
    public void invalidate(UUID mcUuid) {
        if (mcUuid == null) return;
        versions.incrementAndGet(stripeOf(mcUuid));
    }

    private List<GameProfile.Property> load(String key) {
        int split = key.lastIndexOf('#');
        UUID mcUuid = UUID.fromString(split < 0 ? key : key.substring(0, split));
        SkinPO skin = skinService.getOne(new LambdaQueryWrapper<SkinPO>()
                .select(SkinPO::getProperties)
                .eq(SkinPO::getMcUuid, mcUuid));
        if (skin == null || skin.getProperties() == null) return List.of();
        return List.copyOf(skin.getProperties());
    }

    private String cacheKey(UUID mcUuid) {
        return mcUuid + "#" + versions.get(stripeOf(mcUuid));
    }

    private static int stripeOf(UUID mcUuid) {
        return Math.floorMod(mcUuid.hashCode(), VERSION_STRIPES);
    }
}
