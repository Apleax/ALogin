package xyz.apleax.ALogin.Service.User;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Config.CaffeineConfig;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.SQL.Service.ISkinService;
import xyz.apleax.ALogin.TypeHandler.UuidTypeHandler;
import xyz.apleax.ALogin.Util.AvatarCacheKeys;
import xyz.apleax.ALogin.Util.AvatarRenderer;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 玩家头像：按 mcUuid 取皮肤并渲染头部正面。
 * <p>
 * 优先用 {@code skin.avatar} 里缓存的 16×8 规范化贴图；存量行为空、或贴图损坏时，现场由 {@code skin.skin_img}
 * 生成（不回写，避免读路径写库）。两者都不可用时回落到服务端配置的默认头像，**永不返回 null**。
 * <p>
 * 只有取到皮肤时才写缓存；默认头像由 {@code AvatarDefaultCache} 负责。缓存键带版本号，
 * 换肤后 {@link #invalidate(UUID)} 递增版本，换肤前读到旧皮肤再写回的条目天然不再命中。
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("user")
public class AvatarServiceImpl {
    /**
     * 版本号分段数：按 mcUuid 散列到固定槽位，槽位共享只会多失效、不会串图
     */
    private static final int VERSION_STRIPES = 1024;

    private final ISkinService skinService;
    private final AvatarDefaultProvider defaultProvider;
    private final Cache<@NotNull String, byte[]> renderCache;
    /**
     * 各玩家当前的缓存版本号
     */
    private final AtomicLongArray versions = new AtomicLongArray(VERSION_STRIPES);
    /**
     * 已知"没有皮肤行"的玩家：短 TTL，避免每次请求都查库
     */
    private final Cache<@NotNull String, Boolean> missCache = CaffeineConfig.avatarMissCache();

    public AvatarServiceImpl(@Ds("DataBase") ISkinService skinService,
                             AvatarDefaultProvider defaultProvider,
                             @Inject("AvatarRenderCache") Cache<@NotNull String, byte[]> renderCache) {
        this.skinService = skinService;
        this.defaultProvider = defaultProvider;
        this.renderCache = renderCache;
    }

    /**
     * 渲染玩家头像 PNG
     *
     * @param uuid    服务器内 mcUuid（36 位带横线或 32 位无横线）
     * @param size    输出边长，越界裁剪到 1-512
     * @param overlay 是否叠加帽子层
     */
    public byte[] avatar(String uuid, int size, boolean overlay) {
        int side = AvatarRenderer.clampSize(size);
        UUID mcUuid = UuidTypeHandler.parse(uuid);
        if (mcUuid != null) {
            long version = versions.get(stripeOf(mcUuid));
            String cacheKey = AvatarCacheKeys.of(mcUuid, version, side, overlay);
            byte[] cached = renderCache.getIfPresent(cacheKey);
            if (cached != null) return cached;

            String missKey = AvatarCacheKeys.ofMiss(mcUuid, version);
            if (missCache.getIfPresent(missKey) != null) return defaultProvider.load(side);

            SkinPO skin = skinService.getOne(new LambdaQueryWrapper<SkinPO>()
                    .select(SkinPO::getId, SkinPO::getAvatar)
                    .eq(SkinPO::getMcUuid, mcUuid));
            if (skin == null) {
                missCache.put(missKey, Boolean.TRUE);
                return defaultProvider.load(side);
            }
            byte[] sheet = skin.getAvatar();
            if (sheet == null) sheet = buildLegacySheet(mcUuid);
            byte[] png = AvatarRenderer.render(sheet, side, overlay);
            if (png != null) {
                renderCache.put(cacheKey, png);
                return png;
            }
        }
        return defaultProvider.load(side);
    }

    /**
     * 存量行没有贴图列时，按 mcUuid 取原始皮肤现生成
     */
    private byte[] buildLegacySheet(UUID mcUuid) {
        SkinPO legacy = skinService.getOne(new LambdaQueryWrapper<SkinPO>()
                .select(SkinPO::getSkinImg)
                .eq(SkinPO::getMcUuid, mcUuid));
        return legacy == null ? null : AvatarRenderer.buildSheet(legacy.getSkinImg());
    }

    /**
     * 换皮肤后递增该玩家的缓存版本，并清掉已不再命中的旧条目
     */
    public void invalidate(UUID mcUuid) {
        if (mcUuid == null) return;
        versions.incrementAndGet(stripeOf(mcUuid));
        AvatarCacheKeys.invalidate(renderCache, mcUuid);
    }

    /**
     * 取该玩家版本号所在的固定槽位
     */
    private static int stripeOf(UUID mcUuid) {
        return Math.floorMod(mcUuid.hashCode(), VERSION_STRIPES);
    }
}
