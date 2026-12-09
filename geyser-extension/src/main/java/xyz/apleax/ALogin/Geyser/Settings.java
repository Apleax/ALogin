package xyz.apleax.ALogin.Geyser;

import org.geysermc.geyser.api.extension.ExtensionLogger;

import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * 扩展配置: 按角色读取 config-login.properties / config-game.properties, 首次使用时在扩展数据目录生成模板。
 * 两个角色的字段互相隔离: 登录侧字段出现在游戏侧配置里直接拒绝启动, 避免用错角色跑错链路。
 *
 * @author Apleax
 */
public record Settings(HostPort bedrockAddress,
                       HostPort transferTarget,
                       boolean formLogin,
                       boolean xuidAutologin,
                       String aloginUrl,
                       String cookieKey,
                       Header aloginHeader,
                       String serverId,
                       String formCloseCommand,
                       String bedrockMarkCommand,
                       long consumeTimeoutMillis,
                       GameMode gameMode) {
    public static final String LOGIN_FILE_NAME = "config-login.properties";
    public static final String GAME_FILE_NAME = "config-game.properties";
    /** 基岩地址省略端口时的默认端口 */
    private static final int BEDROCK_DEFAULT_PORT = 19132;
    private static final String DEFAULT_SERVER_ID = "main";
    private static final String DEFAULT_COOKIE_KEY = "alogin";
    private static final String DEFAULT_FORM_CLOSE_COMMAND = "aloginclose";
    private static final String DEFAULT_BEDROCK_MARK_COMMAND = "aloginbedrock";
    private static final long DEFAULT_CONSUME_TIMEOUT_MILLIS = 1500L;
    private static final long MAX_CONSUME_TIMEOUT_MILLIS = 60_000L;
    private static final String SERVER_ID_PATTERN = "[A-Za-z0-9._-]{1,32}";
    private static final String COOKIE_KEY_PATTERN = "[A-Za-z0-9][A-Za-z0-9._-]*(:[A-Za-z0-9._-]+)?";
    private static final String LOGIN_TEMPLATE = """
            # ALogin Geyser 扩展（登录侧）配置
            # 首次启动生成, 填写后重启 Geyser 生效。

            # 基岩客户端登录成功后要 transfer 到的游戏侧 Geyser 地址, 例如 play.example.com:19132 (省略端口时默认 19132)
            # 必填
            bedrock-address=

            # 可选: 旧版配置兼容字段, 当前链路不读取（保留解析以免旧配置报错）
            transfer-target=

            # 是否启用基岩版表单登录(在登录服前面弹表单, 由本扩展直接向 ALogin 校验)
            form-login=true

            # 基岩版免密自动登录: 玩家首次用密码登录后自动绑定其 XUID, 之后进服直接免密交接, 不再弹表单
            # 需要与 ALogin 端 Premium.assertion.secret 一致的密钥(见 alogin-header-*), 且 alogin-url 指向 ALogin API
            xuid-autologin=true
            # form-login 与 xuid-autologin 至少开启一个

            # ALogin 服务地址, 表单登录与免密校验用, 例如 https://apleax.xyz 或 http://127.0.0.1:8080
            # 校验是同步等待, 建议填本机或内网地址; 必填
            alogin-url=

            # 票据所属的服务器标识, 需与游戏侧 server-id、ALogin 端配置一致 (1-32 位字母/数字/'.'/'_'/'-')
            server-id=main

            # cookie 键名, 需与登录服/代理的 cookie-key 保持一致
            cookie-key=alogin

            # 调用 ALogin 时额外附带的请求头, 用于给雷池等 WAF 免校验放行, 同时作为内部接口的共享密钥
            # (请求头名与值要和白名单规则、Premium.assertion.secret 一致, 例如 X-ALogin-Key = 那个密钥)
            # 两项都填才发送, 只填一项会报错并忽略; 不要填 Content-Type 或 Accept
            alogin-header-name=
            alogin-header-value=

            # 关闭登录表单后执行的服务端命令(由登录服处理, 直接断开该玩家)
            form-close-command=aloginclose

            # 进入登录服后先执行的服务端命令, 用于把该玩家标记为基岩版(登录服据此不再发链接/指令提示)
            bedrock-mark-command=aloginbedrock
            """;
    private static final String GAME_TEMPLATE = """
            # ALogin Geyser 扩展（游戏侧）配置
            # 首次启动生成, 填写后重启 Geyser 生效。

            # 票据所属的服务器标识, 需与登录侧 server-id、ALogin 端配置一致 (1-32 位字母/数字/'.'/'_'/'-')
            server-id=main

            # ALogin 服务地址, 消费票据用, 例如 http://127.0.0.1:8080 或 https://apleax.xyz (必填)
            alogin-url=

            # cookie 键名, 需与登录服/代理的 cookie-key 保持一致
            cookie-key=alogin

            # 调用 ALogin 时额外附带的请求头, 用于给雷池等 WAF 免校验放行, 同时作为内部接口的共享密钥
            # 两项都填才发送, 只填一项会报错并忽略; 不要填 Content-Type 或 Accept
            alogin-header-name=
            alogin-header-value=

            # 等待登录交接票据消费结果的超时时间, 单位毫秒(在 Geyser 登录线程上等待, 不要设太大)
            consume-timeout-ms=1500

            # direct = 消费到 token 后直接注入 cookie 并登录下游
            # self-transfer = 先把客户端转回本 Geyser, 重连时再注入 cookie
            game-mode=direct

            # 注意: 本文件不能出现 form-login / xuid-autologin / bedrock-address, 出现会拒绝启动
            """;

    /**
     * 读取(必要时生成)当前角色的配置文件
     *
     * @return 解析出的配置; 刚生成模板、配置非法或读写失败时返回 null(不注册流程)
     */
    public static Settings load(Path dataFolder, Role role, ExtensionLogger logger) {
        String fileName = role == Role.LOGIN ? LOGIN_FILE_NAME : GAME_FILE_NAME;
        Path path = dataFolder.resolve(fileName);
        Properties properties = new Properties();
        try {
            if (Files.notExists(path)) {
                Files.createDirectories(dataFolder);
                Files.writeString(path, role == Role.LOGIN ? LOGIN_TEMPLATE : GAME_TEMPLATE,
                        StandardCharsets.UTF_8);
                logger.info("Generated " + fileName + "; fill required fields and restart.");
                return null;
            }
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        } catch (Exception e) {
            logger.error("Failed to read " + fileName, e);
            return null;
        }

        if (role == Role.GAME) {
            String forbidden = firstLoginOnlyKey(properties);
            if (forbidden != null) {
                logger.error("'" + forbidden + "' is only valid on the login side (role=login), "
                        + "remove it from " + fileName + " and restart Geyser");
                return null;
            }
        }

        String aloginUrl = properties.getProperty("alogin-url", "").trim();
        if (aloginUrl.isEmpty()) {
            logger.error("'alogin-url' is required in " + fileName);
            return null;
        }
        if (!isValidUrl(aloginUrl)) {
            logger.error("Ignored the invalid 'alogin-url' value '" + aloginUrl + "', expected http://host[:port]");
            return null;
        }
        String cookieKey = properties.getProperty("cookie-key", DEFAULT_COOKIE_KEY).trim();
        if (!cookieKey.matches(COOKIE_KEY_PATTERN)) {
            logger.error("Ignored the invalid 'cookie-key' value '" + cookieKey + "', fall back to '"
                    + DEFAULT_COOKIE_KEY + "'");
            cookieKey = DEFAULT_COOKIE_KEY;
        }
        String serverId = properties.getProperty("server-id", DEFAULT_SERVER_ID).trim();
        if (!serverId.matches(SERVER_ID_PATTERN)) {
            logger.error("Ignored the invalid 'server-id' value '" + serverId
                    + "', expected 1-32 letters, digits, '.', '_' or '-'");
            return null;
        }
        Header header = parseHeader(properties, logger);

        HostPort bedrockAddress = null;
        HostPort transferTarget = null;
        boolean formLogin = false;
        boolean xuidAutologin = false;
        if (role == Role.LOGIN) {
            bedrockAddress = parseHostPort(properties, "bedrock-address", BEDROCK_DEFAULT_PORT, logger);
            transferTarget = parseHostPort(properties, "transfer-target", BEDROCK_DEFAULT_PORT, logger);
            formLogin = parseFlag(properties, "form-login", true, logger);
            xuidAutologin = parseFlag(properties, "xuid-autologin", true, logger);
            if (bedrockAddress == null) {
                logger.error("'bedrock-address' is required when role=login");
                return null;
            }
            if (!formLogin && !xuidAutologin) {
                logger.error("At least one of 'form-login' and 'xuid-autologin' must be true when role=login");
                return null;
            }
        }

        Settings settings = new Settings(
                bedrockAddress,
                transferTarget,
                formLogin,
                xuidAutologin,
                aloginUrl,
                cookieKey,
                header,
                serverId,
                parseCommand(properties, "form-close-command", DEFAULT_FORM_CLOSE_COMMAND, logger),
                parseCommand(properties, "bedrock-mark-command", DEFAULT_BEDROCK_MARK_COMMAND, logger),
                parseConsumeTimeout(properties, logger),
                parseGameMode(properties, logger));
        logger.info("role=" + role.value()
                + ", file=" + fileName
                + ", server-id=" + settings.serverId()
                + ", alogin-url=" + settings.aloginUrl()
                + ", cookie-key=" + settings.cookieKey()
                + ", alogin-header=" + (settings.aloginHeader() == null ? "none" : settings.aloginHeader().name())
                + (role == Role.LOGIN
                ? ", bedrock-address=" + settings.bedrockAddress()
                + ", transfer-target=" + settings.transferTarget()
                + ", form-login=" + settings.formLogin()
                + ", xuid-autologin=" + settings.xuidAutologin()
                + ", form-close-command=" + settings.formCloseCommand()
                + ", bedrock-mark-command=" + settings.bedrockMarkCommand()
                : ", consume-timeout-ms=" + settings.consumeTimeoutMillis()
                + ", game-mode=" + settings.gameMode().value()));
        return settings;
    }

    /**
     * 游戏侧不允许出现的登录侧字段
     */
    private static String firstLoginOnlyKey(Properties properties) {
        for (String key : new String[]{"form-login", "xuid-autologin", "bedrock-address"}) {
            if (properties.containsKey(key)) return key;
        }
        return null;
    }

    /**
     * 解析 host[:port]: 留空或非法返回 null(禁用)
     */
    private static HostPort parseHostPort(Properties properties, String key, int defaultPort, ExtensionLogger logger) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            HostPort parsed = HostPort.parse(value, defaultPort);
            if (parsed.host().isBlank() || parsed.port() < 1 || parsed.port() > 65535) {
                throw new IllegalArgumentException("invalid host or port");
            }
            return parsed;
        } catch (RuntimeException e) {
            logger.error("Ignored the invalid '" + key + "' value '" + value + "', expected host[:port]");
            return null;
        }
    }

    /**
     * 校验 URL 形如 http(s)://host[:port]，host 不可为空
     */
    private static boolean isValidUrl(String url) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false;
        try {
            return URI.create(url).getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 解析开关: 只认 true/false, 非法值回退默认
     */
    private static boolean parseFlag(Properties properties, String key, boolean defaultValue, ExtensionLogger logger) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String trimmed = value.trim();
        if ("true".equalsIgnoreCase(trimmed)) {
            return true;
        }
        if ("false".equalsIgnoreCase(trimmed)) {
            return false;
        }
        logger.error("Ignored the invalid '" + key + "' value '" + value + "', expected true or false");
        return defaultValue;
    }

    /**
     * 解析玩家命令: 去掉前导 '/' 与空白, 空值回退默认
     */
    private static String parseCommand(Properties properties, String key, String defaultValue,
                                       ExtensionLogger logger) {
        String value = properties.getProperty(key, defaultValue).trim();
        while (value.startsWith("/")) {
            value = value.substring(1).trim();
        }
        if (value.isEmpty()) {
            logger.error("Ignored the empty '" + key + "', fall back to '" + defaultValue + "'");
            return defaultValue;
        }
        return value;
    }

    /**
     * 解析票据消费等待超时(毫秒), 非法值回退默认
     */
    private static long parseConsumeTimeout(Properties properties, ExtensionLogger logger) {
        String value = properties.getProperty("consume-timeout-ms");
        if (value == null || value.isBlank()) {
            return DEFAULT_CONSUME_TIMEOUT_MILLIS;
        }
        try {
            long millis = Long.parseLong(value.trim());
            if (millis < 1 || millis > MAX_CONSUME_TIMEOUT_MILLIS) {
                logger.error("Ignored the invalid 'consume-timeout-ms' value '" + value + "', must be between 1 and "
                        + MAX_CONSUME_TIMEOUT_MILLIS);
                return DEFAULT_CONSUME_TIMEOUT_MILLIS;
            }
            return millis;
        } catch (NumberFormatException e) {
            logger.error("Ignored the invalid 'consume-timeout-ms' value '" + value + "', fall back to "
                    + DEFAULT_CONSUME_TIMEOUT_MILLIS);
            return DEFAULT_CONSUME_TIMEOUT_MILLIS;
        }
    }

    /**
     * 解析游戏侧工作模式, 非法值回退 direct
     */
    private static GameMode parseGameMode(Properties properties, ExtensionLogger logger) {
        String value = properties.getProperty("game-mode", GameMode.DIRECT.value()).trim();
        GameMode mode = GameMode.from(value);
        if (mode == null) {
            logger.error("Ignored the invalid 'game-mode' value '" + value + "', fall back to '"
                    + GameMode.DIRECT.value() + "'");
            return GameMode.DIRECT;
        }
        return mode;
    }

    /**
     * 解析额外请求头: 两项都留空返回 null(不发送); 只填一项或值非法则按 null 处理
     */
    private static Header parseHeader(Properties properties, ExtensionLogger logger) {
        String name = properties.getProperty("alogin-header-name", "").trim();
        String value = properties.getProperty("alogin-header-value", "").trim();
        if (name.isEmpty() && value.isEmpty()) {
            return null;
        }
        if (name.isEmpty() || value.isEmpty()) {
            logger.error("'alogin-header-name' and 'alogin-header-value' must be set together, ignored");
            return null;
        }
        return Header.parse(name, value, logger);
    }

    /**
     * 游戏侧工作模式
     */
    public enum GameMode {
        /**
         * 消费到 token 后直接注入 cookie 并登录下游
         */
        DIRECT("direct"),
        /**
         * 先把客户端转回本 Geyser, 重连时再注入 cookie
         */
        SELF_TRANSFER("self-transfer");

        private final String value;

        GameMode(String value) {
            this.value = value;
        }

        /**
         * 配置文件里写的值(direct/self-transfer)
         */
        public String value() {
            return value;
        }

        /**
         * 解析模式: 大小写不敏感, 非法返回 null
         */
        public static GameMode from(String value) {
            if (value == null) return null;
            String trimmed = value.strip();
            for (GameMode mode : values()) {
                if (mode.value.equalsIgnoreCase(trimmed)) return mode;
            }
            return null;
        }
    }

    /**
     * 附加到 ALogin 请求的请求头（给 WAF 放行用）
     */
    public record Header(String name, String value) {
        /**
         * 校验并构造: 非法返回 null 并记日志(不记值)
         */
        static Header parse(String name, String value, ExtensionLogger logger) {
            if (!name.matches("[A-Za-z0-9._-]+")) {
                logger.error("Ignored 'alogin-header-name': only letters, digits, '.', '-' and '_' are allowed");
                return null;
            }
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c < 0x20 || c > 0x7E) {
                    logger.error("Ignored 'alogin-header-value': only printable ASCII characters are allowed");
                    return null;
                }
            }
            return new Header(name, value);
        }
    }

    /**
     * 主机与端口, 支持省略端口与 IPv6 字面量（[::1]:19132）
     */
    public record HostPort(String host, int port) {
        /**
         * 解析 host[:port]: 值留空返回 null; 没有冒号时使用 defaultPort; 裸 IPv6 字面量无端口
         */
        public static HostPort parse(String value, int defaultPort) {
            if (value == null || value.isBlank()) {
                return null;
            }
            String trimmed = value.trim();
            if (trimmed.startsWith("[")) {
                int end = trimmed.indexOf(']');
                if (end < 0) throw new IllegalArgumentException("missing ']'");
                String host = trimmed.substring(1, end);
                String rest = trimmed.substring(end + 1);
                if (rest.isEmpty()) return new HostPort(host, defaultPort);
                if (!rest.startsWith(":")) throw new IllegalArgumentException("invalid suffix after ']'");
                return new HostPort(host, Integer.parseInt(rest.substring(1)));
            }
            int last = trimmed.lastIndexOf(':');
            if (last < 0) {
                return new HostPort(trimmed, defaultPort);
            }
            if (trimmed.indexOf(':') != last) {
                return new HostPort(trimmed, defaultPort);
            }
            return new HostPort(trimmed.substring(0, last), Integer.parseInt(trimmed.substring(last + 1)));
        }

        @Override
        public String toString() {
            return host + ":" + port;
        }
    }
}
