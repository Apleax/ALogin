package xyz.apleax.ALogin.Controller;

import cn.dev33.satoken.annotation.SaIgnore;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.noear.solon.annotation.Controller;
import org.noear.solon.annotation.Mapping;
import org.noear.solon.core.handle.Context;
import org.noear.solon.core.handle.MethodType;
import org.noear.solon.core.handle.Result;
import org.noear.solon.core.handle.UploadedFile;
import org.noear.solon.data.annotation.Transaction;
import org.noear.solon.validation.annotation.Valid;
import org.noear.solon.validation.annotation.Validated;
import xyz.apleax.ALogin.Config.AvatarConfig;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.Service.Remote.UserService;
import xyz.apleax.ALogin.TypeHandler.UuidTypeHandler;
import xyz.apleax.ALogin.Util.ApiResults;
import xyz.apleax.ALogin.Util.AvatarRenderer;
import xyz.apleax.ALogin.Util.ErrorUtils;
import xyz.apleax.ALogin.VO.AutoLoginVO;
import xyz.apleax.ALogin.VO.SkinStatusVO;
import xyz.apleax.ALogin.VO.UserConfigVO;
import xyz.apleax.ALogin.VO.UserInfoVO;

/**
 * 用户管理
 *
 * @author Apleax
 */
@Slf4j
@Valid
@Controller
@AllArgsConstructor
@Mapping(path = "/api/web/user")
public class User {
    private final UserService userService;

    @Mapping(path = "/GetUserInfo", method = MethodType.GET,
            name = "获取用户信息", description = "获取用户信息接口，用于获取用户信息")
    public Result<UserInfoVO> GetUserInfo() {
        return ApiResults.ok(userService.getUserInfo());
    }

    @Mapping(path = "/Config", method = MethodType.GET,
            name = "获取用户配置", description = "返回当前账号的自动登录开关等个人配置")
    public Result<UserConfigVO> Config() {
        return ApiResults.ok(userService.getUserConfig());
    }

    @Mapping(path = "/SkinStatus", method = MethodType.GET,
            name = "皮肤处理状态", description = "查询当前账号最近一次皮肤上传的处理进度：IDLE/QUEUED/PROCESSING/SUCCESS/FAILED")
    public Result<SkinStatusVO> SkinStatus() {
        return ApiResults.ok(userService.skinStatus());
    }

    @Mapping(path = "/AutoLogin", method = MethodType.POST,
            name = "开关自动登录",
            description = "按 type(java/bedrock) 开关当前账号的免密自动登录；关闭后进服不再自动登录，改走指令/网页登录")
    public Result<UserConfigVO> AutoLogin(@Validated AutoLoginVO autoLoginVO) {
        if (autoLoginVO == null) throw ApiException.of(ErrorCode.BODY_MISSING);
        return ApiResults.ok(userService.setAutoLogin(autoLoginVO.getType(),
                Boolean.TRUE.equals(autoLoginVO.getEnabled())));
    }

    @Mapping(path = "/UploadSkin", method = MethodType.POST,
            name = "上传皮肤", description = "上传皮肤接口，用于更改皮肤")
    public Result<Boolean> UploadSkin(UploadedFile skin, String variant) {
        if (skin == null || skin.getContent() == null || variant == null || variant.isEmpty())
            throw ApiException.of(ErrorCode.SKIN_REQUEST_INVALID);
        userService.uploadSkin(skin, variant);
        return ApiResults.ok(true, "皮肤上传成功，正在处理中");
    }

    @SaIgnore
    @Mapping(path = "/Avatar", method = MethodType.GET,
            name = "获取玩家头像", description = "按 mcUuid 返回玩家头像 PNG；size(1-512)、overlay(true/false，是否绘制帽子层，缺省 false)")
    public void Avatar(String uuid, String size, String overlay, Context ctx) throws Throwable {
        if (uuid == null || uuid.isBlank()) {
            badRequest(ctx, ErrorCode.AVATAR_UUID_MISSING);
            return;
        }
        if (UuidTypeHandler.parse(uuid) == null) {
            badRequest(ctx, ErrorCode.AVATAR_UUID_INVALID);
            return;
        }
        int side = AvatarRenderer.DEFAULT_SIZE;
        if (size != null && !size.isBlank()) {
            try {
                side = AvatarRenderer.clampSize(Integer.parseInt(size.trim()));
            } catch (NumberFormatException e) {
                badRequest(ctx, ErrorCode.AVATAR_SIZE_INVALID);
                return;
            }
        }
        // overlay 是开关：只认 true/false（大小写不敏感），缺省或空值按 false；其它值直接报错，避免"看起来生效其实没有"
        boolean withOverlay = false;
        if (overlay != null && !overlay.isBlank()) {
            String value = overlay.trim();
            if ("true".equalsIgnoreCase(value)) withOverlay = true;
            else if (!"false".equalsIgnoreCase(value)) {
                badRequest(ctx, ErrorCode.AVATAR_OVERLAY_INVALID);
                return;
            }
        }
        // scale / default 参数不声明即被忽略
        byte[] png = userService.avatar(uuid, side, withOverlay);
        if (png == null) png = AvatarRenderer.placeholder(side);
        ctx.contentType("image/png");
        ctx.headerSet("Cache-Control", "public, max-age=" + AvatarConfig.cacheSeconds());
        ctx.output(png);
    }

    private static void badRequest(Context ctx, ErrorCode code) throws Throwable {
        ctx.status(400);
        ctx.render(ApiResults.failure(code));
    }

    @Transaction
    @Mapping(path = "/ChangeNickName", method = MethodType.PUT,
            name = "修改昵称", description = "修改昵称接口，用于修改昵称")
    public Result<Boolean> ChangeNickName(String nickname) {
        if (nickname == null || nickname.isEmpty()) throw ApiException.of(ErrorCode.NICKNAME_EMPTY);
        userService.changeNickName(nickname);
        return ApiResults.ok(true);
    }

    /**
     * 校验Token并获取玩家配置；uuid 分支供服务器插件按 UUID 取皮肤数据，无会话凭证
     */
    @SaIgnore
    @Mapping(path = "/GameProfile", method = MethodType.POST,
            name = "校验Token", description = "校验Token并获取玩家配置")
    public GameProfile GameProfile(String token, String uuid, String playerIp, Context ctx) throws Throwable {
        if (token != null && uuid != null) {
            ctx.status(400);
            throw ApiException.of(ErrorCode.PARAM_INVALID);
        }
        try {
            GameProfile profile = null;
            if (token != null && !token.isBlank()) profile = userService.GameProfile(token, "", playerIp);
            else if (uuid != null && !uuid.isBlank()) profile = userService.GameProfile("", uuid, playerIp);
            if (profile == null) {
                ctx.status(400);
                throw ApiException.of(ErrorCode.PROFILE_NOT_FOUND);
            }
            return profile;
        } catch (Throwable e) {
            if (ErrorUtils.findApiException(e) != null) ctx.status(400);
            throw e;
        }
    }
}
