package xyz.apleax.ALogin.Config;

import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;

/**
 * 双因素密钥文件配置（{@code Security.two-factor.key-file}）。
 * 外置旧版 config.yml 没有该键时回退默认文件名，不让升级阻断启动。
 *
 * @author Apleax
 */
@Managed
public class TwoFactorKeyProperties {
    public static final String DEFAULT_FILE = "two-factor-keys.json";

    @Inject("${Security.two-factor.key-file:two-factor-keys.json}")
    private static String file;

    @Inject("${ServerName:ALogin}")
    private static String issuer;

    public String file() {
        return file == null || file.isBlank() ? DEFAULT_FILE : file.trim();
    }

    /**
     * 验证器里显示的签发者名称，取站点 ServerName；缺失时回退 ALogin。
     */
    public String issuer() {
        return issuer == null || issuer.isBlank() ? "ALogin" : issuer.trim();
    }
}
