package xyz.apleax.ALogin;


import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.noear.solon.Solon;
import org.noear.solon.annotation.SolonMain;
import org.noear.solon.core.util.ResourceUtil;

import java.io.*;
import java.net.URL;
import java.security.Security;

@Slf4j
@SolonMain
public class App {

    private static final File BASE_DIR = new File(".");

    /**
     * 启动入口；CORS 通配来源时不带凭证（fetch 规范不允许 allow-origin=* 与凭证同用）
     */
    static void main(String[] args) {
        Solon.start(App.class, args, app -> {
            // 服务器代理走 WebSocket, 与 HTTP 共用端口
            app.enableWebSocket(true);

            Security.addProvider(new BouncyCastleProvider());

            String appName = Solon.cfg().appName();
            String env = Solon.cfg().env();
            boolean isDev = env != null && !env.isEmpty();

            String[] requiredResources = ResourceUtil
                    .scanResources("classpath:" + appName + "/**/*")
                    .toArray(new String[0]);
            log.debug("Scanned {} classpath resources under {}/: {}", requiredResources.length, appName, requiredResources);

            if (!handleFileInitialization(appName, requiredResources, isDev)) return;

            String configFileName = isDev ? "config-dev.yml" : "config.yml";
            URL configPath = ResourceUtil.getResourceByFile("./" + appName + "/" + configFileName);
            if (configPath == null && isDev) configPath = ResourceUtil.getResource(appName + "/" + configFileName);
            if (configPath == null) {
                log.error("Config file not found after initialization: ./{}/{}", appName, configFileName);
                Solon.stop();
                return;
            }

            String permissionFileName = isDev ? "permission-dev.yml" : "permission.yml";
            URL permissionPath = ResourceUtil.getResourceByFile("./" + appName + "/" + permissionFileName);
            if (permissionPath == null && isDev)
                permissionPath = ResourceUtil.getResource(appName + "/" + permissionFileName);
            if (permissionPath == null) {
                log.warn("Permission config not found: ./{}/{}", appName, permissionFileName);
                Solon.stop();
                return;
            }
            Solon.cfg().loadAdd(configPath);
            Solon.cfg().loadAdd(permissionPath);

            // OPS-01：MineSkin API key 未配置（null/空串/纯空白）时在启动阶段安全停止：
            // 不监听、不匿名外呼、不落库；只打印固定文案，不打印 key 值。
            String mineskinApiKey = Solon.cfg().get("minestom.mineskin-api-key");
            if (mineskinApiKey == null || mineskinApiKey.trim().isEmpty()) {
                log.error("minestom.mineskin-api-key 未配置，服务停止");
                Solon.stop();
                return;
            }

            String cross = Solon.cfg().get("cross.allow-origin", "*");
            boolean hstsEnabled = Solon.cfg().getBool("Security.headers.hsts-enabled", false);
            // 安全头过滤器放最外层（index -1000，低于 AppFitter 默认的 0），保证所有响应（含 4xx/5xx 信封与 OPTIONS）都带头
            app.router().filter(-1000, new SecurityHeadersFilter(hstsEnabled));
            // CORS 精确白名单：index -1，OPTIONS 预检在此直接结束，不进入 Sa-Token 鉴权
            app.router().filter(-1, new CorsFilter(cross));
            log.info("CORS allow-origin={}；Security.headers.hsts-enabled={}", cross, hstsEnabled);
            log.info("ALogin Version: {}", Solon.cfg().get("solon.app.version"));
        });
    }

    /**
     * 首次运行 / 缺失文件时的资源初始化流程。
     * <p>
     * 非 dev 环境下首次初始化完成后会 {@link Solon#stop()} 退出，等待用户编辑配置后手动重启；
     * dev 环境直接返回继续启动，便于 IDE 调试。
     * <p>
     * 补齐缺失文件不会停止应用（模板类文件无需用户编辑）。
     *
     * @param appName           应用名（同时是外部资源根目录名）
     * @param requiredResources 需要初始化的 classpath 资源路径列表
     * @param isDev             是否 dev 环境
     * @return {@code true} 表示可继续启动；{@code false} 表示已请求停止
     */
    private static boolean handleFileInitialization(String appName, String[] requiredResources, boolean isDev) {
        if (requiredResources.length == 0) {
            log.warn("No resource files found for initialization");
            return true;
        }
        File appDir = new File(BASE_DIR, appName);
        if (!appDir.exists()) {
            log.info("ConfigFile Initialization...");
            if (!copyAllResources(requiredResources)) {
                log.error("Initialization failed");
                Solon.stop();
                return false;
            }
            if (!isDev) {
                log.info("ConfigFile Initialization completed, Please restart after configuration");
                Solon.stop();
                return false;
            }
        } else recoverMissingFiles(requiredResources);
        return true;
    }

    /**
     * 复制所有 classpath 资源到外部运行目录（首次初始化）。
     *
     * @return 全部成功返回 {@code true}；任何一个失败立即返回 {@code false}
     */
    private static boolean copyAllResources(String[] resourcePaths) {
        for (String resourcePath : resourcePaths) if (!copySingleResource(resourcePath)) return false;
        return true;
    }

    /**
     * 检查外部目录，补齐缺失的资源文件。
     */
    private static void recoverMissingFiles(String[] resourcePaths) {
        for (String resourcePath : resourcePaths) {
            File target = new File(BASE_DIR, normalize(resourcePath));
            if (target.exists()) continue;
            log.info("Found missing file: {}", resourcePath);
            if (copySingleResource(resourcePath)) log.debug("Recovered file: {}", resourcePath);
            else log.error("Failed to recover file: {}", resourcePath);
        }
    }

    /**
     * 从 classpath 复制单个资源到外部运行目录：自动创建父目录，覆盖已存在文件。
     *
     * @return 成功返回 {@code true}；失败返回 {@code false}
     */
    private static boolean copySingleResource(String resourcePath) {
        String normalized = normalize(resourcePath);
        File target = new File(BASE_DIR, normalized);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            log.error("Failed to create directory: {}", parent.getAbsolutePath());
            return false;
        }
        try {
            InputStream in = ResourceUtil.getResourceAsStream(normalized);
            if (in == null) {
                // classpath 中不存在此资源（可能是 scanResources 返回了目录项，或 jar 内资源缺失）
                log.error("Resource not found in classpath: {}", normalized);
                return false;
            }
            try (in; OutputStream out = new FileOutputStream(target)) {
                in.transferTo(out);
                return true;
            }
        } catch (IOException e) {
            log.error("Failed to copy resource: {}", normalized, e);
            return false;
        }
    }

    /**
     * 去掉资源路径可能的前导斜杠，避免 {@link File#File(File, String)} 把 child 当绝对路径处理。
     */
    private static String normalize(String resourcePath) {
        return resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
    }
}
