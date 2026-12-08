package xyz.apleax.ALogin.Geyser;

import org.geysermc.cumulus.form.CustomForm;
import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.api.event.bedrock.SessionJoinEvent;
import org.geysermc.geyser.api.event.java.ServerTransferEvent;
import org.geysermc.geyser.api.extension.ExtensionLogger;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 登录侧流程: 标记基岩玩家 -> 免密或表单登录 -> 签发票据 -> 把客户端 transfer 到游戏侧 Geyser。
 * <p>
 * 本类只在 role=login 时被创建; 票据只在登录侧签发, 游戏侧不写 cookie、不重开表单。
 *
 * @author Apleax
 */
final class LoginFlow {
    static final String FORM_TITLE = "登录";
    static final String FORM_HINT = "输入邮箱与密码后提交";
    static final String FORM_CLOSE_WARNING = "关闭登录窗口将退出服务器";
    /** ALogin 不可用(网络/服务端故障)时给玩家的提示 */
    private static final String SERVICE_UNAVAILABLE = "登录服务暂不可用，请稍后重试";
    private static final String EMPTY_FIELDS = "邮箱和密码不能为空";
    /**
     * XUID 补绑用的共享守护线程池（每次补绑会占用 socket 数秒）
     */
    private static final ExecutorService BIND_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "ALogin-BedrockBind");
        thread.setDaemon(true);
        return thread;
    });

    private final Settings settings;
    private final ExtensionLogger logger;
    private final ALoginClient client;

    LoginFlow(Settings settings, ExtensionLogger logger) {
        this.settings = settings;
        this.logger = logger;
        this.client = new ALoginClient(settings.aloginUrl(), settings.aloginHeader(), logger);
    }

    /**
     * 玩家刚连上登录侧 Geyser: 先让登录服知道这是基岩版, 再走免密或表单
     */
    void onSessionJoin(SessionJoinEvent event) {
        GeyserConnection connection = event.connection();
        markBedrock(connection);
        String xuid = connection.xuid();
        if (xuid == null || xuid.isBlank()) {
            logger.error("Missing the XUID of " + connection.bedrockUsername()
                    + ", unable to hand the session over to the game side");
            return;
        }
        if (settings.xuidAutologin() && autoLogin(connection, xuid)) return;
        if (settings.formLogin()) {
            openForm(connection, null, null);
        }
    }

    /**
     * 下游(登录服)把玩家 transfer 到游戏服时, 把基岩客户端指向游戏侧 Geyser 的基岩地址。
     * 本监听器只改 transfer 的目标地址, 不写票据: 没走过表单/免密登录的会话到游戏侧会因无票据被踢。
     */
    void onServerTransfer(ServerTransferEvent event) {
        Settings.HostPort destination = destination();
        if (destination == null) {
            logger.error("'bedrock-address' is not set, left the transfer of "
                    + event.connection().bedrockUsername() + " untouched");
            return;
        }
        event.bedrockHost(destination.host());
        event.bedrockPort(destination.port());
        logger.debug("Pointed the bedrock transfer of " + event.connection().bedrockUsername()
                + " to " + destination);
    }

    /**
     * 登录服命令由服务端提供, 用于把该玩家标记为基岩版(不再收到链接/指令提示)
     */
    private void markBedrock(GeyserConnection connection) {
        String command = settings.bedrockMarkCommand();
        if (command.isBlank()) return;
        connection.sendCommand(command);
    }

    /**
     * 已绑定 XUID 的免密交接: AutoLogin 换 token -> 签发票据 -> transfer
     *
     * @return true 表示已发起交接(不再弹表单)
     */
    private boolean autoLogin(GeyserConnection connection, String xuid) {
        ALoginClient.Result result = client.autoLoginByXuid(xuid, connection.bedrockUsername());
        if (!result.success()) {
            logger.debug("XUID " + xuid + " 免密登录不可用(" + result.message() + "), 回落到表单登录");
            return false;
        }
        if (!handoff(xuid, result.token())) {
            return false;
        }
        transferToGame(connection);
        return true;
    }

    /**
     * 弹登录表单; hint 为空时显示默认提示, 有错误时替换掉默认提示(关闭提示始终保留)
     */
    private void openForm(GeyserConnection connection, String email, String hint) {
        CustomForm.Builder builder = CustomForm.builder()
                .title(FORM_TITLE)
                .input("邮箱", "输入邮箱", email != null ? email : "")
                .input("密码", "输入密码")
                .label(hint != null ? hint : FORM_HINT)
                .label(FORM_CLOSE_WARNING);
        builder.validResultHandler((form, response) -> login(connection, response.asInput(0), response.asInput(1)));
        builder.invalidResultHandler(result -> logger.warning("The login form of " + connection.bedrockUsername()
                + " got an invalid response (" + result.errorMessage() + "), at component " + result.componentIndex()));
        builder.closedResultHandler(() -> closeForm(connection));
        connection.sendForm(builder.build());
    }

    /**
     * 玩家关闭表单: 让登录服把人踢掉, 不重开表单
     */
    private void closeForm(GeyserConnection connection) {
        String command = settings.formCloseCommand();
        logger.debug("The login form of " + connection.bedrockUsername() + " was closed; running '" + command + "'");
        if (command.isBlank()) return;
        connection.sendCommand(command);
    }

    /**
     * 表单回调: 校验输入 -> ALogin 登录 -> 签发票据 -> 补绑 XUID + transfer; 任一环节失败重开表单并提示
     */
    private void login(GeyserConnection connection, String email, String password) {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            openForm(connection, email, EMPTY_FIELDS);
            return;
        }
        String trimmedEmail = email.trim();
        ALoginClient.Result result = client.login(trimmedEmail, password);
        if (!result.success()) {
            openForm(connection, trimmedEmail, result.message());
            return;
        }
        String xuid = connection.xuid();
        if (xuid == null || xuid.isBlank()) {
            logger.error("Missing the XUID of " + connection.bedrockUsername()
                    + ", unable to issue the login handoff");
            openForm(connection, trimmedEmail, SERVICE_UNAVAILABLE);
            return;
        }
        if (!handoff(xuid, result.token())) {
            openForm(connection, trimmedEmail, SERVICE_UNAVAILABLE);
            return;
        }
        // 补绑走后台线程: 一次 HTTP 往返最长 3s 连接 + 5s 响应, 不能卡住 Geyser 事件线程
        bindXuidAsync(result.token(), xuid, connection.bedrockUsername());
        transferToGame(connection);
    }

    /**
     * 签发票据(同步, 短超时): 失败时不 transfer, 由调用方回落到表单
     */
    private boolean handoff(String xuid, String token) {
        boolean issued = client.handoff(xuid, token, settings.serverId());
        if (issued) {
            logger.info("基岩版登录交接已签发: " + xuid + " serverId=" + settings.serverId());
        } else {
            logger.warning("基岩版登录交接签发失败: " + xuid + " serverId=" + settings.serverId());
        }
        return issued;
    }

    /**
     * 把基岩客户端转到游戏侧 Geyser 的基岩地址
     */
    private void transferToGame(GeyserConnection connection) {
        Settings.HostPort destination = destination();
        if (destination == null) {
            logger.error("No bedrock address configured, unable to transfer " + connection.bedrockUsername());
            return;
        }
        if (connection.transfer(destination.host(), destination.port())) {
            logger.info("Player " + connection.bedrockUsername() + " transferring to " + destination);
        } else {
            logger.warning("Failed to transfer " + connection.bedrockUsername() + " to " + destination);
        }
    }

    /**
     * 客户端要被转到的基岩地址: 只认 bedrock-address。
     * transfer-target 是旧版的 Java 目标，不能当基岩地址用（Settings 已要求 login 侧必填 bedrock-address）。
     */
    private Settings.HostPort destination() {
        return settings.bedrockAddress();
    }

    /**
     * 异步补绑 XUID, 失败只记日志、不阻断交接
     */
    private void bindXuidAsync(String token, String xuid, String name) {
        if (!settings.xuidAutologin()) return;
        BIND_EXECUTOR.submit(() -> {
            try {
                client.bindXuid(token, xuid, name);
            } catch (RuntimeException e) {
                logger.warning("XUID 绑定调用异常(" + name + "): " + e.getMessage());
            }
        });
    }
}
