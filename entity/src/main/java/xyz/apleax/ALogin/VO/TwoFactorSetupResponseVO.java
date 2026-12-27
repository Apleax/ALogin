package xyz.apleax.ALogin.VO;

/**
 * 待确认 TOTP 密钥的一次性绑定材料；仅成功响应出现，不缓存不落日志。
 *
 * @param manualKey  Base32 手输密钥
 * @param otpauthUri 标准 TOTP 配置 URI，由前端在本地渲染二维码
 * @param expiresAt  待确认过期时间（epoch 毫秒）
 * @author Apleax
 */
public record TwoFactorSetupResponseVO(String manualKey, String otpauthUri, long expiresAt) {
}
