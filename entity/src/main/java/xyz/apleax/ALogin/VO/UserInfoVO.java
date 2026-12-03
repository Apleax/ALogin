package xyz.apleax.ALogin.VO;

/**
 * 用户信息（premiumUuid 非空表示已绑定正版，bedrockXuid 非空表示已绑定基岩版）
 * <p>
 * {@code uuid} 是玩家在服务器内的 mcUuid；{@code avatar} 是可直接引用的皮肤头像地址。
 *
 * @author Apleax
 */
public record UserInfoVO(String account, String nickname, String uuid, String avatar,
                         String premiumUuid, String premiumName,
                         String bedrockXuid, String bedrockName) {
}
