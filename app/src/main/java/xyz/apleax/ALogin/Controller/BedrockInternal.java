package xyz.apleax.ALogin.Controller;

import cn.dev33.satoken.annotation.SaIgnore;
import lombok.AllArgsConstructor;
import org.noear.solon.annotation.Controller;
import org.noear.solon.annotation.Mapping;
import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.MethodType;
import org.noear.solon.core.handle.Result;
import org.noear.solon.validation.annotation.Valid;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;
import xyz.apleax.ALogin.Service.Remote.BedrockService;
import xyz.apleax.ALogin.Util.ApiResults;
import xyz.apleax.ALogin.VO.BedrockAutoLoginVO;
import xyz.apleax.ALogin.VO.BedrockBindVO;
import xyz.apleax.ALogin.VO.BedrockConsumeHandoffVO;
import xyz.apleax.ALogin.VO.BedrockHandoffVO;

/**
 * 基岩版相关的内部接口（供 Geyser 扩展调用，密钥即 Premium.assertion.secret）
 *
 * @author Apleax
 */
@Valid
@Controller
@AllArgsConstructor
@Mapping(path = "/api/internal/bedrock", produces = "application/json", consumes = "application/json")
public class BedrockInternal {
    /**
     * 扩展调用时携带的请求头名（值 = Premium.assertion.secret）
     */
    public static final String KEY_HEADER = PremiumAssertionService.KEY_HEADER;

    private final PremiumAssertionService assertionService;
    private final BedrockService bedrockService;

    @SaIgnore
    @Mapping(path = "/AutoLogin", method = MethodType.POST,
            name = "基岩版免密登录", description = "按 XUID 找到已绑定账号并返回可用的 sa-token，供扩展写入进服 cookie")
    public Result<String> AutoLogin(BedrockAutoLoginVO body, Context context) {
        requireSharedKey(context);
        if (body == null) throw ApiException.of(ErrorCode.BODY_MISSING);
        return ApiResults.ok(bedrockService.autoLogin(context.header(KEY_HEADER), body.getXuid(), body.getName()));
    }

    @SaIgnore
    @Mapping(path = "/Bind", method = MethodType.POST,
            name = "基岩版绑定", description = "把 XUID 绑定到刚完成密码登录的账号（token 证明账号、密钥证明调用方）")
    public Result<Boolean> Bind(BedrockBindVO body, Context context) {
        requireSharedKey(context);
        if (body == null) throw ApiException.of(ErrorCode.BODY_MISSING);
        bedrockService.bind(context.header(KEY_HEADER), body.getToken(), body.getXuid(), body.getName());
        return ApiResults.ok(true);
    }

    @SaIgnore
    @Mapping(path = "/Handoff", method = MethodType.POST,
            name = "基岩版登录交接签发", description = "校验登录令牌后按 serverId+XUID 签发一次性票据，供游戏侧 Geyser 消费")
    public Result<Boolean> Handoff(BedrockHandoffVO body, Context context) {
        requireSharedKey(context);
        if (body == null) throw ApiException.of(ErrorCode.BODY_MISSING);
        return ApiResults.ok(bedrockService.handoff(context.header(KEY_HEADER),
                body.getXuid(), body.getToken(), body.getServerId()));
    }

    @SaIgnore
    @Mapping(path = "/ConsumeHandoff", method = MethodType.POST,
            name = "基岩版登录交接消费", description = "原子取出并删除票据，返回可写入进服 cookie 的 sa-token")
    public Result<String> ConsumeHandoff(BedrockConsumeHandoffVO body, Context context) {
        requireSharedKey(context);
        if (body == null) throw ApiException.of(ErrorCode.BODY_MISSING);
        return ApiResults.ok(bedrockService.consumeHandoff(context.header(KEY_HEADER),
                body.getXuid(), body.getServerId()));
    }

    /**
     * 校验调用方携带的共享密钥，未授权按统一错误码拒绝
     */
    private void requireSharedKey(Context context) {
        if (!assertionService.matchesSharedKey(context.header(KEY_HEADER)))
            throw ApiException.of(ErrorCode.CLIENT_KEY_MISMATCH);
    }
}
