package xyz.apleax.ALogin.testsupport;

import org.noear.solon.Solon;

/**
 * 单测用最小 Solon 环境：只提供 {@link xyz.apleax.ALogin.Command.LoginCommand} 构造期读取的两项配置，
 * 扫描包内没有任何业务 Bean，也不启动 HTTP 端口。
 */
public final class SolonTestSupport {
    private static boolean started;

    private SolonTestSupport() {
    }

    public static synchronized void start() {
        if (started) return;
        Solon.start(Bootstrap.class, app -> {
            app.cfg().put("minestom.transfer", "127.0.0.1:25565");
            app.cfg().put("minestom.cookie-key", "test-cookie-key");
        });
        started = true;
    }

    public static synchronized void stop() {
        if (!started) return;
        started = false;
        Solon.stopBlock(false, 0);
    }

    private static final class Bootstrap {
    }
}
