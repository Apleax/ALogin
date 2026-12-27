package xyz.apleax.ALogin.Util.Encrypt;

/**
 * PasswordEncryptor
 *
 * @author Apleax
 */
public interface PasswordEncryptor {
    String encrypt(String password, String salt);

    /**
     * 带 pepper secret 的哈希；不支持 pepper 的算法保持旧行为（忽略 secret）
     *
     * @param secret pepper 密钥（32 字节）；null 表示旧哈希（无 pepper）
     */
    default String encrypt(String password, String salt, byte[] secret) {
        return encrypt(password, salt);
    }

    default String algorithmName() {
        return this.getClass().getSimpleName().replace("Encryptor", "").toUpperCase();
    }
}
