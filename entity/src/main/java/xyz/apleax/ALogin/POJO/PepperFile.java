package xyz.apleax.ALogin.POJO;

import java.util.Map;

/**
 * {@code ALogin/peppers.json} 的文件结构（pepper/key-version，见登录限流与邮箱验证码规格 §3.5）
 *
 * @param current  当前生效的 pepper 版本号
 * @param versions 版本号 → 版本内容；键为 JSON 对象键，Jackson 会转成 {@link Integer}
 * @author Apleax
 */
public record PepperFile(int current, Map<Integer, PepperVersion> versions) {
    /**
     * 单个 pepper 版本
     *
     * @param secret    64 位 hex（32 字节）随机密钥，绝不入库、绝不写日志
     * @param createdAt 版本创建时间（epoch 毫秒），用于 30 天轮换与 180 天保留
     */
    public record PepperVersion(String secret, long createdAt) {
    }
}
