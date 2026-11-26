package xyz.apleax.ALogin.Service.User;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.SQL.Service.ISkinService;
import xyz.apleax.ALogin.TypeHandler.UuidTypeHandler;
import xyz.apleax.ALogin.Util.AvatarCacheKeys;
import xyz.apleax.ALogin.Util.AvatarRenderer;

import java.util.UUID;

/**
 * 玩家头像：按 mcUuid 取皮肤并渲染头部正面。
 * <p>
 * 优先用 {@code skin.avatar} 里缓存的 16×8 规范化贴图；存量行为空、或贴图损坏时，现场由 {@code skin.skin_img}
 * 生成（不回写，避免读路径写库）。两者都不可用时回落到服务端配置的默认头像，**永不返回 null**。
 * <p>
 * 渲染结果按 {@code mcUuid|size|overlay} 缓存（{@code AvatarRenderCache}）：128 一档渲染约 1.4ms，
 * 而同一玩家的头像会被前端和 Plan 插件反复请求。仅缓存"有皮肤的玩家"，默认头像走 {@code AvatarDefaultCache}，
 * 不在这里重复占位；换皮肤后由 {@link #invalidate(UUID)} 按 mcUuid 前缀整组失效。
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("user")
public class AvatarServiceImpl {
    private final ISkinService skinService;
    private final AvatarDefaultProvider defaultProvider;
    private final Cache<@NotNull String, byte[]> renderCache;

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
            String cacheKey = AvatarCacheKeys.of(mcUuid, side, overlay);
            byte[] cached = renderCache.getIfPresent(cacheKey);
            if (cached != null) return cached;

            SkinPO skin = skinService.getOne(new LambdaQueryWrapper<SkinPO>()
                    .eq(SkinPO::getMcUuid, mcUuid));
            if (skin != null) {
                byte[] sheet = skin.getAvatar();
                if (sheet == null) sheet = AvatarRenderer.buildSheet(skin.getSkinImg());
                byte[] png = AvatarRenderer.render(sheet, side, overlay);
                if (png != null) {
                    renderCache.put(cacheKey, png);
                    return png;
                }
            }
        }
        return defaultProvider.load(side);
    }

    /**
     * 换皮肤后失效该玩家所有尺寸/帽子层组合的头像缓存
     */
    public void invalidate(UUID mcUuid) {
        AvatarCacheKeys.invalidate(renderCache, mcUuid);
    }
}
