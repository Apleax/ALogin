package xyz.apleax.ALogin.Config;

import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;

/**
 * Pepper/key-version 配置（对应 {@code ALogin/config.yml} 的 {@code Security.pepper} 节点）
 * <p>
 * 外置 config.yml 不会自动补新键（升级用户的文件是旧的），因此用带默认值的静态注入：
 * 缺节点时按「未配置」处理，而不是让启动失败。
 *
 * @author Apleax
 */
@Managed
public class PepperProperties {
    /**
     * 默认 pepper 文件名（相对运行目录 {@code ./ALogin/}）
     */
    public static final String DEFAULT_FILE = "peppers.json";
    /**
     * 总开关：默认 false。关闭时不生成/不轮换、新哈希不写 pepper，
     * 但已有 {@code pepper_version} 的账号仍用文件中的 secret 验证（避免回滚把已升级用户锁死）
     */
    @Inject("${Security.pepper.enabled:false}")
    private static boolean enabled;
    /**
     * pepper 文件名；相对 {@code ./ALogin/} 运行目录，也接受绝对路径
     */
    @Inject("${Security.pepper.file:peppers.json}")
    private static String file;

    /**
     * pepper 是否启用
     */
    public boolean enabled() {
        return enabled;
    }

    /**
     * pepper 文件名（去空白；空值回退默认文件名）
     */
    public String file() {
        return file == null || file.isBlank() ? DEFAULT_FILE : file.trim();
    }
}
