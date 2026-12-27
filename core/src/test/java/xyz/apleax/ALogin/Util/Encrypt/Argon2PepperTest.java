package xyz.apleax.ALogin.Util.Encrypt;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.util.encoders.Hex;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.Security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * T1：Argon2 带 pepper secret 的哈希语义
 * <p>
 * 验收依据（规格 §8.2#13）：同 password + 同 salt、不同 secret → 哈希不同（拖库但无 peppers.json 无法离线验证）；
 * 两参调用与 {@code secret=null} 完全一致（与 1.7.0 行为相同）。
 *
 * @author Apleax
 */
class Argon2PepperTest {
    private static final String PASSWORD = "password123";
    private static final String SALT = "abcdefghijklmnopqrstuvwxyz012345";
    private static final byte[] SECRET_A = Hex.decode(
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff");
    private static final byte[] SECRET_B = Hex.decode(
            "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100");

    private final Argon2Encryptor encryptor = new Argon2Encryptor();

    /**
     * SHA256Encryptor 依赖 "BC" provider（生产环境由 App.main 注册），单测里自行注册
     */
    @BeforeAll
    static void registerBouncyCastle() {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    /**
     * 1.7.0 的两参实现（原样复制：ARGON2_i/VERSION_13/10/65536/1/64、salt.getBytes()），
     * 用来证明新实现对旧两参调用的结果没有任何改变
     */
    private static String legacyEncrypt(String password, String salt) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_i)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withIterations(10)
                .withMemoryAsKB(65536)
                .withParallelism(1)
                .withSalt(salt.getBytes())
                .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);
        byte[] result = new byte[64];
        generator.generateBytes(password.getBytes(StandardCharsets.UTF_8), result);
        return Hex.toHexString(result);
    }

    @Test
    void twoArgHashIsByteIdenticalToLegacyImplementation() {
        assertEquals(legacyEncrypt(PASSWORD, SALT), encryptor.encrypt(PASSWORD, SALT),
                "两参哈希必须与 1.7.0 的实现完全一致");
    }

    @Test
    void twoArgEqualsThreeArgWithNullSecret() {
        assertEquals(encryptor.encrypt(PASSWORD, SALT), encryptor.encrypt(PASSWORD, SALT, null),
                "secret=null 时三参调用必须回落到旧两参行为");
    }

    @Test
    void differentSecretProducesDifferentHash() {
        String withA = encryptor.encrypt(PASSWORD, SALT, SECRET_A);
        String withB = encryptor.encrypt(PASSWORD, SALT, SECRET_B);
        assertNotEquals(withA, withB, "同 password+salt、不同 secret 的哈希必须不同");
        assertNotEquals(encryptor.encrypt(PASSWORD, SALT), withA, "带 secret 的哈希必须与无 pepper 的哈希不同");
        assertEquals(128, withA.length(), "Argon2 输出必须是 64 字节（128 位 hex 字符）");
    }

    @Test
    void sameSecretIsDeterministic() {
        assertEquals(encryptor.encrypt(PASSWORD, SALT, SECRET_A), encryptor.encrypt(PASSWORD, SALT, SECRET_A));
    }

    @Test
    void otherAlgorithmsIgnoreSecretThroughDefaultMethod() {
        SHA256Encryptor sha256 = new SHA256Encryptor();
        assertEquals(sha256.encrypt(PASSWORD, SALT), sha256.encrypt(PASSWORD, SALT, SECRET_A),
                "不支持 pepper 的算法必须通过默认方法忽略 secret，保持旧哈希可验证");
    }
}
