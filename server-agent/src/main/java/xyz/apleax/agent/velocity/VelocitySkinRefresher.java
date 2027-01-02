package xyz.apleax.agent.velocity;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.util.GameProfile;
import xyz.apleax.agent.SkinRefresh;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Velocity 侧皮肤刷新：复制玩家 GameProfile 属性，只替换 textures 后写回。必须在代理事件循环调用。
 *
 * @author Apleax
 */
public final class VelocitySkinRefresher {
    private VelocitySkinRefresher() {
    }

    /**
     * 玩家不在线时静默返回；失败只把技术异常交给 {@code onError}，玩家无提示、无回执
     *
     * @return 是否调用了 {@link Player#setGameProfileProperties(List)}
     */
    public static boolean refresh(ProxyServer proxy, SkinRefresh refresh, Consumer<RuntimeException> onError) {
        Objects.requireNonNull(proxy, "proxy");
        Objects.requireNonNull(refresh, "refresh");
        Objects.requireNonNull(onError, "onError");
        try {
            Player player = proxy.getPlayer(refresh.playerUuid()).orElse(null);
            if (player == null) return false;
            player.setGameProfileProperties(replaceTextures(player.getGameProfileProperties(), refresh));
            return true;
        } catch (RuntimeException e) {
            onError.accept(e);
            return false;
        }
    }

    /**
     * 只替换名称为 {@code textures} 的属性，其余属性原样保留；输入集合不会被修改
     */
    public static List<GameProfile.Property> replaceTextures(Collection<GameProfile.Property> existing,
                                                             SkinRefresh refresh) {
        Objects.requireNonNull(refresh, "refresh");
        List<GameProfile.Property> properties = new ArrayList<>();
        boolean replaced = false;
        if (existing != null) {
            for (GameProfile.Property property : existing) {
                if (SkinRefresh.TEXTURES_PROPERTY.equals(property.getName())) {
                    if (!replaced) {
                        properties.add(textureProperty(refresh));
                        replaced = true;
                    }
                } else {
                    properties.add(property);
                }
            }
        }
        if (!replaced) properties.add(textureProperty(refresh));
        return properties;
    }

    private static GameProfile.Property textureProperty(SkinRefresh refresh) {
        return new GameProfile.Property(SkinRefresh.TEXTURES_PROPERTY, refresh.value(), refresh.signature());
    }
}
