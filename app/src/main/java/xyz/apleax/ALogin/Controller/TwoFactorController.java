package xyz.apleax.ALogin.Controller;

import cn.dev33.satoken.annotation.SaIgnore;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import org.noear.solon.annotation.Controller;
import org.noear.solon.annotation.Mapping;
import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.MethodType;
import org.noear.solon.core.handle.Result;
import org.noear.solon.validation.annotation.Valid;
import xyz.apleax.ALogin.Config.ClientIpProperties;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.Service.Remote.UserService;
import xyz.apleax.ALogin.Service.TwoFactor.TwoFactorService;
import xyz.apleax.ALogin.Util.ApiResults;
import xyz.apleax.ALogin.Util.ClientIp;
import xyz.apleax.ALogin.VO.TwoFactorCodeVO;
import xyz.apleax.ALogin.VO.TwoFactorLoginVerifyVO;
import xyz.apleax.ALogin.VO.TwoFactorSetupResponseVO;
import xyz.apleax.ALogin.VO.TwoFactorSetupVO;
import xyz.apleax.ALogin.VO.TwoFactorToggleVO;
import xyz.apleax.ALogin.VO.UserConfigVO;

/**
 * 双因素验证：首次绑定、暂停/恢复、解绑走网页会话（/api/web/** 设备白名单由 Sa-Token 拦截器统一校验），
 * 登录第二步只认密码阶段签发的短期挑战，不要求已有会话，也不把挑战当 AToken。
 *
 * @author Apleax
 */
@Valid
@Controller
@Mapping(path = "/api/web/account", produces = "application/json", consumes = "application/json")
public class TwoFactorController {
    private final TwoFactorService twoFactorService;
    private final UserService userService;

    public TwoFactorController(TwoFactorService twoFactorService, UserService userService) {
        this.twoFactorService = twoFactorService;
        this.userService = userService;
    }

    @Mapping(path = "/TwoFactor/Setup", method = MethodType.POST,
            name = "发起双因素绑定", description = "仅未绑定账号可调用；校验当前密码后返回一次性 otpauth URI 与手输密钥")
    public Result<TwoFactorSetupResponseVO> setup(TwoFactorSetupVO request, Context ctx) {
        noStore(ctx);
        String account = StpUtil.getLoginIdAsString();
        return ApiResults.ok(twoFactorService.beginSetup(account, request, resolveClientIp(ctx)));
    }

    @Mapping(path = "/TwoFactor/Confirm", method = MethodType.POST,
            name = "确认双因素绑定", description = "校验待确认密钥生成的动态码，成功后才开启；已绑定账号拒绝覆盖")
    public Result<UserConfigVO> confirm(TwoFactorCodeVO request, Context ctx) {
        noStore(ctx);
        String account = StpUtil.getLoginIdAsString();
        twoFactorService.confirm(account, request == null ? null : request.getCode());
        return ApiResults.ok(userService.getUserConfig());
    }

    @Mapping(path = "/TwoFactor/Toggle", method = MethodType.POST,
            name = "暂停或恢复双因素验证", description = "enabled=false 暂停校验但保留绑定；enabled=true 用原验证器恢复启用；两者均须校验当前动态码")
    public Result<UserConfigVO> toggle(TwoFactorToggleVO request, Context ctx) {
        noStore(ctx);
        String account = StpUtil.getLoginIdAsString();
        twoFactorService.toggle(account, request == null ? null : request.getEnabled(),
                request == null ? null : request.getCode());
        return ApiResults.ok(userService.getUserConfig());
    }

    @Mapping(path = "/TwoFactor/Unbind", method = MethodType.POST,
            name = "解绑双因素验证", description = "校验当前生效动态码后永久移除绑定凭据；暂停或启用状态均可解绑")
    public Result<UserConfigVO> unbind(TwoFactorCodeVO request, Context ctx) {
        noStore(ctx);
        String account = StpUtil.getLoginIdAsString();
        twoFactorService.unbind(account, request == null ? null : request.getCode());
        return ApiResults.ok(userService.getUserConfig());
    }

    @SaIgnore
    @Mapping(path = "/Login/TwoFactor", method = MethodType.POST,
            name = "完成双因素登录", description = "密码阶段签发的挑战 + 6 位动态码换会话；成功才下发 AToken")
    public Result<SaTokenInfo> verifyLogin(TwoFactorLoginVerifyVO request, Context ctx) {
        noStore(ctx);
        if (request == null) throw ApiException.of(ErrorCode.TWO_FACTOR_INVALID);
        SaTokenInfo info = twoFactorService.verifyLogin(request.getChallengeToken(), request.getCode());
        return ApiResults.ok(info);
    }

    private static void noStore(Context ctx) {
        if (ctx == null) return;
        ctx.headerSet("Cache-Control", "no-store");
        ctx.headerSet("Pragma", "no-cache");
    }

    private static String resolveClientIp(Context ctx) {
        if (ctx == null) return null;
        return ClientIp.resolve(ctx.remoteIp(),
                ctx.header(ClientIp.HEADER_FORWARDED_FOR),
                ctx.header(ClientIp.HEADER_REAL_IP),
                ClientIpProperties.trustedProxies());
    }
}
