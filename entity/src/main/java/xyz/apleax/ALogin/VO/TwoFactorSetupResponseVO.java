package xyz.apleax.ALogin.VO;

/**
 * 待确认 TOTP 密钥的一次性绑定材料；仅成功响应出现，不缓存不落日志。
 *
 * @param manualKey       Base32 手输密钥
 * @param qrImageDataUrl  二维码 PNG 的 data URL（内部编码 otpauth URI）
 * @param expiresAt       待确认过期时间（epoch 毫秒）
 * @author Apleax
 */
public record TwoFactorSetupResponseVO(String manualKey, String qrImageDataUrl, long expiresAt) {
}
