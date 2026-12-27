package xyz.apleax.ALogin.Controller;

import cn.dev33.satoken.annotation.SaIgnore;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.temp.SaTempUtil;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.Dami;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Consumes;
import org.noear.solon.annotation.Controller;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Mapping;
import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.MethodType;
import org.noear.solon.core.handle.Result;
import org.noear.solon.data.annotation.Transaction;
import org.noear.solon.validation.annotation.Valid;
import org.noear.solon.validation.annotation.Validated;
import xyz.apleax.ALogin.BO.AccountBO;
import xyz.apleax.ALogin.BO.LoginBO;
import xyz.apleax.ALogin.Config.ClientIpProperties;
import xyz.apleax.ALogin.ConvertMapper.VOtoBOConvert;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.VerifyCodeType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.Service.Account.LoginThrottleService;
import xyz.apleax.ALogin.Service.Account.LoginDeviceResolver;
import xyz.apleax.ALogin.Service.Account.VerifyCodeQuotaService;
import xyz.apleax.ALogin.Service.Permission.PermissionService;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;
import xyz.apleax.ALogin.Service.Remote.AccountService;
import xyz.apleax.ALogin.Util.ApiResults;
import xyz.apleax.ALogin.Util.ClientIp;
import xyz.apleax.ALogin.Util.MailUtil;
import xyz.apleax.ALogin.VO.*;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 账号管理
 *
 * @author Apleax
 */
@Slf4j
@Valid
@Controller
@Mapping(path = "/api/web/account", produces = "application/json", consumes = "application/json")
public class Account {
    /**
     * 内部调用密钥头（值 = Premium.assertion.secret）
     */
    private static final String KEY_HEADER = PremiumAssertionService.KEY_HEADER;

    private static final Pattern EMAIL_REGEX = Pattern.compile("^[A-Za-z0-9_-]+@[A-Za-z0-9]+(\\.[A-Za-z0-9-]+)+$");

    private final AccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;
    private final PremiumAssertionService assertionService;
    private final PermissionService permissionService;
    private final LoginThrottleService loginThrottleService;
    private final VerifyCodeQuotaService verifyCodeQuotaService;

    public Account(AccountService accountService,
                   @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
                   @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache,
                   PremiumAssertionService assertionService,
                   PermissionService permissionService,
                   LoginThrottleService loginThrottleService,
                   VerifyCodeQuotaService verifyCodeQuotaService) {
        this.accountService = accountService;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
        this.assertionService = assertionService;
        this.permissionService = permissionService;
        this.loginThrottleService = loginThrottleService;
        this.verifyCodeQuotaService = verifyCodeQuotaService;
    }

    @SaIgnore
    @Transaction
    @Mapping(path = "/Register", method = MethodType.POST,
            name = "注册", description = "注册接口，用于注册一个账号")
    public Result<String> Register(@Validated RegisterVO registerVO, Context context) {
        AccountBO accountBO = VOtoBOConvert.INSTANCE.registerVOToAccountBO(registerVO);
        String verify_code = registerVO.getVerify_code();
        return ApiResults.ok(accountService.register(accountBO, verify_code, context.realIp()));
    }

    @SaIgnore
    @Mapping(path = "/VerifyCode", method = MethodType.POST,
            name = "验证码", description = "获取一个验证码发送到请求的邮箱")
    public Result<Void> VerifyCode(@Validated VerifyCodeVO verifyCodeVO, Context context) {
        if (verifyCodeVO == null) throw ApiException.of(ErrorCode.PARAM_MISSING);
        // 登录挑战态重发：未注册/已注册统一 401012（不发信、不新增枚举面），
        // 其余准入（非挑战态/锁定/60s 冷却/日上限）由 LoginThrottleService 判定并抛错。
        // B3-3：登录发信复用 VerifyCodeQuotaService 的统一发信配额（IP 短窗口 + IP 日 + 邮箱日，
        // 在 LoginThrottleService#tryClaimSend 真正发信前占用，自动发信/重发同样受限）；
        // 登录纵向的 30/IP/日与 10/账号/日作为二次防御保留，但跨类型统一口径由配额服务承担，
        // 控制器这里不重复扣减（详见 VerifyCodeQuotaService 类注释与修复报告）。
        if (verifyCodeVO instanceof LoginVerifyCodeVO loginVerifyCodeVO) {
            String email = loginVerifyCodeVO.getEmail();
            String account = accountIndexCache.get(new AccountIndexCache(AccountType.EMAIL, email));
            if (account == null) throw loginThrottleService.challengeRequiredForUnknown(email);
            loginThrottleService.issueChallenge(account, email, resolveClientIp(context));
            return ApiResults.ok();
        }
        VerifyCodeKey verifyCodeKey = null;
        if (verifyCodeVO instanceof RegisterVerifyCodeVO registerVerifyCodeVO) {
            if (!EMAIL_REGEX.matcher(registerVerifyCodeVO.getEmail()).matches())
                throw ApiException.of(ErrorCode.EMAIL_INVALID);
            verifyCodeKey = new VerifyCodeKey(registerVerifyCodeVO.getEmail(), VerifyCodeType.REGISTER);
        }
        if (verifyCodeVO instanceof ResetPasswordVerifyCodeVO resetPasswordVerifyCodeVO) {
            if (!EMAIL_REGEX.matcher(resetPasswordVerifyCodeVO.getEmail()).matches())
                throw ApiException.of(ErrorCode.EMAIL_INVALID);
            verifyCodeKey = new VerifyCodeKey(resetPasswordVerifyCodeVO.getEmail(), VerifyCodeType.RESET_PASSWORD);
        }
        if (verifyCodeKey == null) throw ApiException.of(ErrorCode.PARAM_MISSING);
        // B3-3：Register/ResetPassword 先过统一发信配额（IP 短窗口/IP 日/邮箱日），再进入验证码服务；
        // 未真正发信的分支（60s 冷却 429001、发送失败 503001 等异常）退还原预留，避免正常用户被误扣配额。
        VerifyCodeQuotaService.SendTicket quotaTicket = verifyCodeQuotaService.reserve(
                verifyCodeKey.type(), verifyCodeKey.email(), resolveClientIp(context), System.currentTimeMillis());
        try {
            accountService.verifyCode(verifyCodeKey);
        } catch (RuntimeException e) {
            verifyCodeQuotaService.refund(quotaTicket, System.currentTimeMillis());
            throw e;
        }
        return ApiResults.ok();
    }

    /**
     * 登录：<b>刻意不加</b> {@code @Transaction}（规格 §3.6/T0 的控制器层遗漏修正）。
     * <p>
     * Solon 的 {@code @Transaction} 是 AOP 注解拦截（DataPlugin 把 TransactionInterceptor 注册到所有 bean 方法），
     * 在调用线程上包住整个方法；DbTran 在首次 DB 访问时取连接并持有到方法返回。挂在这里有两个后果：
     * 1) 失败登录抛 {@link ApiException} 时，经 Dami LPC 同线程派发到 LoginServiceImpl 内的限流计数写入
     *    （login_throttle）会随异常一起回滚，401005/401012 的计数丢失，§8.1#3 必挂；
     * 2) 连接从首次 DB 访问起被持有到控制器返回，包含约 300ms 的 Argon2，正是 §3.6 压测 c=50 时
     *    20 个连接被打满 → 500001 的成因。
     * 登录路径只有登录态表（account_login_state）与 pepper 升级两条独立单条写入，不需要跨语句原子性。
     */
    @SaIgnore
    @Mapping(path = "/Login", method = MethodType.POST,
            name = "登录", description = "登录接口，用于登录账号")
    public Result<SaTokenInfo> Login(@Validated LoginVO loginVO, Context ctx) {
        String token = ctx.param("token");
        // 挑战令牌/AToken 都是敏感认证材料（包含经 Dami 代理抛出的 401015），登录入口统一禁缓存。
        ctx.headerSet("Cache-Control", "no-store");
        ctx.headerSet("Pragma", "no-cache");
        SaTokenInfo info = doLogin(loginVO, token == null || token.isBlank() ? null : token, ctx);
        return ApiResults.ok(info);
    }

    private SaTokenInfo doLogin(LoginVO loginVO, String token, Context ctx) {
        LoginBO loginBO = null;
        if (loginVO instanceof LoginByEmailVO loginByEmailVO) {
            if (!EMAIL_REGEX.matcher(loginByEmailVO.getEmail()).matches())
                throw ApiException.of(ErrorCode.EMAIL_INVALID);
            loginBO = VOtoBOConvert.INSTANCE.loginByEmailVOToLoginBO(loginByEmailVO);
            loginBO.setAccount_type(AccountType.EMAIL);
        }
        if (loginVO instanceof LoginByAccountVO loginByAccountVO) {
            loginBO = VOtoBOConvert.INSTANCE.loginByAccountVOToLoginBO(loginByAccountVO);
            loginBO.setAccount_type(AccountType.ACCOUNT);
        }
        if (loginBO != null) {
            loginBO.setReal_ip(resolveClientIp(ctx));
            applyResolvedDevice(loginBO, token, ctx);
        }
        return accountService.login(loginBO, token);
    }

    /**
     * 解析本次请求的客户端 IP（安全默认：不信任转发头）。
     * <p>
     * 不能用 {@code ctx.realIp()}：Solon 的 {@code HostUtil.getRealIp} 无条件优先 {@code X-Real-IP} /
     * {@code X-Forwarded-For} 第一段，而这两个头客户端可任意伪造 —— 直接采信会让 IP 冷却（429003）
     * 与验证码 30 封/IP/日配额形同虚设（红队 B#1 实测）。
     * 只有连接对端在 {@code Security.client-ip.trusted-proxies} 里时才解析转发头。
     *
     * @return 合法 IP 字面量；取不到/非法时返回 null（登录路径随后按 {@code IP_UNAVAILABLE} 拒绝）
     */
    private static String resolveClientIp(Context ctx) {
        if (ctx == null) return null;
        return ClientIp.resolve(ctx.remoteIp(),
                ctx.header(ClientIp.HEADER_FORWARDED_FOR),
                ctx.header(ClientIp.HEADER_REAL_IP),
                ClientIpProperties.trustedProxies());
    }

    /**
     * 判定本次登录的设备（终端）类型并记录内部代发标记：只信服务端可验证的信号，不接受客户端自报。
     * <ul>
     *     <li>带<b>可解析的</b>进服会话临时 token（{@code POST /Login?token=...}）→ {@code game} 键（Java 客户端）</li>
     *     <li>带内部密钥头（仅 Geyser 扩展持有 {@code X-ALogin-Key}）且校验通过 → {@code game} 键（基岩，合并入 game），
     *         并通过 {@link LoginBO#setInternalProxy(boolean)} 打独立内部标记（跳过 {@code last_login_ip} 写入）</li>
     *     <li>其余 → {@code web_mobile}/{@code web_pc}：{@code Sec-CH-UA-Mobile: ?1} 优先，其次移动 UA，默认 {@code web_pc}</li>
     * </ul>
     * 临时 token 只判断"非空"不够：该参数完全由调用方控制，随便填一个字符串就能自报成 GAME 端，
     * 于是必须先用 {@link SaTempUtil} 解析，解析不出来才降级为网页端。
     */
    private void applyResolvedDevice(LoginBO loginBO, String gameToken, Context ctx) {
        LoginDeviceResolver.Resolution resolution = LoginDeviceResolver.resolve(
                gameToken,
                candidate -> SaTempUtil.parseToken(candidate, UUID.class) != null,
                ctx.header(KEY_HEADER),
                assertionService::matchesSharedKey,
                ctx.header(LoginDeviceResolver.HEADER_SEC_CH_UA_MOBILE),
                ctx.header(LoginDeviceResolver.HEADER_USER_AGENT));
        if (resolution.gameTokenRejected()) {
            log.warn("进服临时 token 无法解析（已过期、已消费或伪造），本次按网页端处理");
        }
        if (resolution.internalKeyRejected()) {
            // 密钥未配置（isEnabled()==false）或值不一致：基岩端会静默退化成网页端，留痕便于排查
            log.warn("内部密钥头 {} 校验未通过（Premium.assertion.secret 未配置或值不一致），本次按网页端处理", KEY_HEADER);
        }
        loginBO.setDevice(resolution.device());
        loginBO.setInternalProxy(resolution.internalProxy());
    }

    /**
     * 登出（B2-3 / R-02）：只允许 POST。SameSite=Lax 不会阻止跨站顶层 GET 带 Cookie，
     * 因此 GET 一旦有副作用就能被任意外部页面用导航/图片触发登出；改为 POST-only 后跨站 GET 命中路由返回 405。
     */
    @Mapping(path = "/Logout", method = MethodType.POST,
            name = "登出", description = "登出接口（仅 POST；GET 返回 405）")
    public Result<Void> Logout() {
        accountService.logout(null);
        return ApiResults.ok();
    }

    /**
     * 重置密码：<b>刻意不加</b> {@code @Transaction}。
     * <p>
     * Dami LPC 在同线程派发，控制器层事务会把 {@code ResetPasswordServiceImpl.resetPassword} 包进同一事务；
     * 而 provider 侧去掉事务后是"单条 UPDATE 自动提交"，pepper-core 需要在<b>提交之后</b>再
     * invalidate AccountCache（否则与并发登录的 pepper 懒升级交错时会用到旧哈希，红队 A#1）。
     * 本方法只有一条 UPDATE 语义，不需要跨语句原子性。
     */
    @SaIgnore
    @Mapping(path = "/ResetPassword", method = MethodType.POST,
            name = "重置密码", description = "重置密码接口")
    public Result<Boolean> ResetPassword(@Validated ResetPasswordVO resetPasswordVO) {
        accountService.resetPassword(resetPasswordVO.getEmail(),
                resetPasswordVO.getVerify_code(),
                resetPasswordVO.getNew_password());
        return ApiResults.ok(true);
    }

    @Mapping(path = "/RefreshCache", method = MethodType.POST,
            name = "刷新缓存", description = "清空账号、账号索引、权限与邮件模板缓存，保留验证码与登录会话")
    public Result<Boolean> RefreshCache() {
        StpUtil.checkLogin();
        String account = StpUtil.getLoginIdAsString();

        accountCache.invalidateAll();
        accountIndexCache.invalidateAll();
        permissionService.invalidateAll();
        MailUtil.clearTemplateCache();
        log.info("业务缓存刷新成功，account={}", account);
        return ApiResults.ok(true);
    }

    @SaIgnore
    @Mapping(path = "IsLogin", method = MethodType.ALL,
            name = "是否登录", description = "检查是否登录（只读：不读取 token、不投递登录放行事件）")
    public Result<Boolean> IsLogin() {
        boolean isLogin = StpUtil.isLogin();
        if (isLogin) {
            StpUtil.updateLastActiveToNow();
        }
        return ApiResults.ok(isLogin);
    }

    /**
     * 确认进服登录（B2-1 / A06 修复）：把当前网页登录会话的 sessionToken 交给指定进服临时 token 对应的游戏连接。
     * <p>
     * 旧实现由 {@code IsLogin?token=} 在 GET 中直接投递 LoginEvent，导致任意外部页面只要能让已登录用户
     * 加载一个带攻击者临时 token 的 URL（顶层 GET 在 SameSite=Lax 下仍携带 Cookie）即可把受害者会话写入
     * 攻击者的游戏连接。现在副作用只保留在本 POST 接口，并同时要求：
     * <ol>
     *     <li>请求体是 JSON（类级 consumes 已先拦截非 application/json；方法内再严格校验前缀）；</li>
     *     <li>来源为 {@code Sec-Fetch-Site: same-origin} 或 {@code Origin} 精确命中 {@code cross.allow-origin} 白名单；</li>
     *     <li>当前请求已登录（本方法未标注 @SaIgnore，Sa-Token 拦截器先校验 401001）。</li>
     * </ol>
     * 通过后投递带 {@code confirmed=true} 的 LoginEvent；下游 {@code LoginEventListener} 只接受已确认事件。
     *
     * @param confirmVO 请求体 {@code {"token":"<进服临时 token>"}}
     * @param ctx       请求上下文（读取 Content-Type / Origin / Sec-Fetch-Site）
     * @return 成功 {@code data=true}
     */
    @Consumes("application/json")
    @Mapping(path = "/GameLogin/Confirm", method = MethodType.POST,
            name = "确认进服登录", description = "把当前网页会话交给进服链接对应的游戏连接")
    public Result<Boolean> GameLoginConfirm(@Validated GameLoginConfirmVO confirmVO, Context ctx) {
        String contentType = ctx.contentType();
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            throw ApiException.of(ErrorCode.PARAM_INVALID);
        }
        String origin = ctx.header("Origin");
        String fetchSite = ctx.header("Sec-Fetch-Site");
        if (!isConfirmSourceAllowed(origin, fetchSite)) {
            log.warn("拒绝进服登录确认：来源校验失败，origin={}, secFetchSite={}", origin, fetchSite);
            throw ApiException.of(ErrorCode.CONFIRM_ORIGIN_REJECTED);
        }
        if (!StpUtil.isLogin()) throw ApiException.of(ErrorCode.NOT_LOGIN);
        String token = confirmVO == null ? null : confirmVO.getToken();
        if (token == null || token.isBlank()) throw ApiException.of(ErrorCode.GAME_TOKEN_MISSING);
        // 只接受当前仍有效的进服临时 token（过期/伪造/已用后删除均解析失败），避免把无效事件投递到下游
        if (SaTempUtil.parseToken(token, UUID.class) == null) throw ApiException.of(ErrorCode.GAME_TOKEN_INVALID);
        String account = StpUtil.getLoginIdAsString();
        String sessionToken = StpUtil.getTokenValue();
        if (account == null || sessionToken == null || sessionToken.isBlank()) throw ApiException.of(ErrorCode.NOT_LOGIN);
        StpUtil.updateLastActiveToNow();
        Dami.bus().send("LoginEvent", Map.of(
                "account", account,
                "token", token,
                "sessionToken", sessionToken,
                "confirmed", "true"));
        log.info("进服登录已确认，account={}", account);
        return ApiResults.ok(true);
    }

    /**
     * 进服登录确认的来源判定：{@code Sec-Fetch-Site: same-origin}，或 {@code Origin} 精确命中
     * {@code cross.allow-origin} 白名单（逗号分隔、逐项 trim；{@code *} 不放行，避免白名单通配沦为任意来源）。
     * 两个头都缺失时拒绝（浏览器同源 POST 会带 Origin，现代浏览器另带 Sec-Fetch-Site）。
     */
    private static boolean isConfirmSourceAllowed(String origin, String fetchSite) {
        if (fetchSite != null && "same-origin".equalsIgnoreCase(fetchSite.trim())) return true;
        if (origin == null || origin.isBlank()) return false;
        String configured = Solon.cfg().get("cross.allow-origin", "");
        if (configured == null || configured.isBlank()) return false;
        String candidateOrigin = origin.trim();
        for (String item : configured.split(",")) {
            String allowed = item.trim();
            if (allowed.isEmpty() || "*".equals(allowed)) continue;
            if (allowed.equals(candidateOrigin)) return true;
        }
        return false;
    }
}
