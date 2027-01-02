package xyz.apleax.agent.paper;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.entity.Player;
import xyz.apleax.agent.SkinRefresh;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Paper 侧皮肤刷新：一次性替换玩家档案的 textures 属性后调用 {@link Player#setPlayerProfile(PlayerProfile)}。
 * 必须在 Bukkit 主线程调用。
 *
 * @author Apleax
 */
public final class PaperSkinRefresher {
    /**
     * 刷新失败时发给在线玩家的原文
     */
    public static final String FAILURE_MESSAGE = "皮肤动态刷新失败，重新进入服务器以刷新皮肤";

    private PaperSkinRefresher() {
    }

    /**
     * 在主线程刷新玩家档案；玩家不在线直接静默跳过。
     * 仅档案刷新本身失败且玩家仍在线时发送 {@link #FAILURE_MESSAGE}；{@code sendHealthUpdate} 只是尽力而为。
     *
     * @return 是否完成了档案刷新调用
     */
    public static boolean refresh(Player player, SkinRefresh refresh, Consumer<RuntimeException> onError) {
        Objects.requireNonNull(refresh, "refresh");
        Objects.requireNonNull(onError, "onError");
        if (player == null) return false;
        try {
            if (!player.isOnline()) return false;
            PlayerProfile profile = player.getPlayerProfile();
            if (profile == null) {
                notifyFailure(player);
                return false;
            }
            profile.setProperties(replaceTextures(profile.getProperties(), refresh));
            player.setPlayerProfile(profile);
        } catch (RuntimeException e) {
            onError.accept(e);
            notifyFailure(player);
            return false;
        }
        try {
            player.sendHealthUpdate();
        } catch (RuntimeException e) {
            onError.accept(e);
        }
        return true;
    }

    /**
     * 玩家仍在线时发送失败提示；任何异常都在此吞掉，避免影响连接线程
     */
    public static void notifyFailure(Player player) {
        try {
            if (player != null && player.isOnline()) player.sendMessage(FAILURE_MESSAGE);
        } catch (RuntimeException ignored) {
            // 提示失败静默处理
        }
    }

    /**
     * 只替换名称为 {@code textures} 的属性，其余属性原样保留；输入集合不会被修改
     */
    public static Set<ProfileProperty> replaceTextures(Collection<ProfileProperty> existing, SkinRefresh refresh) {
        Objects.requireNonNull(refresh, "refresh");
        Set<ProfileProperty> properties = new LinkedHashSet<>();
        boolean replaced = false;
        if (existing != null) {
            for (ProfileProperty property : existing) {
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

    private static ProfileProperty textureProperty(SkinRefresh refresh) {
        return new ProfileProperty(SkinRefresh.TEXTURES_PROPERTY, refresh.value(), refresh.signature());
    }
}
