package xyz.apleax.ALogin.Util.Encrypt;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.bouncycastle.util.encoders.Hex;
import org.noear.solon.annotation.Managed;

import java.nio.charset.StandardCharsets;

/**
 * Argon2加密
 *
 * @author Apleax
 */
@Managed
public class Argon2Encryptor implements PasswordEncryptor {
    private static final int ITERATIONS = 10;
    private static final int MEMORY = 65536;
    private static final int PARALLELISM = 1;
    private static final int HASH_LENGTH = 64;

    @Override
    public String encrypt(String password, String salt) {
        return encrypt(password, salt, null);
    }

    /**
     * Argon2i 哈希；{@code secret} 非空时作为 pepper 附加到参数上（BouncyCastle withSecret）。
     * <p>
     * 硬约束：Argon2 成本参数与 1.7.0 完全一致（ARGON2_i、VERSION_13、10 次迭代、64MB、并行度 1、
     * 64 字节输出、salt 用 {@code salt.getBytes()}）；{@code secret=null} 时结果与旧两参调用逐字节相同。
     */
    @Override
    public String encrypt(String password, String salt, byte[] secret) {
        Argon2Parameters.Builder builder = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_i)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withIterations(ITERATIONS)
                .withMemoryAsKB(MEMORY)
                .withParallelism(PARALLELISM)
                .withSalt(salt.getBytes());
        if (secret != null && secret.length > 0) builder.withSecret(secret);
        Argon2Parameters params = builder.build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);
        byte[] result = new byte[HASH_LENGTH];
        generator.generateBytes(password.getBytes(StandardCharsets.UTF_8), result);
        return Hex.toHexString(result);
    }
}
