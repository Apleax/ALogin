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
import xyz.apleax.ALogin.Config.ClientIpProperties;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.Service.Remote.UserService;
import xyz.apleax.ALogin.TypeHandler.UuidTypeHandler;
import xyz.apleax.ALogin.Util.ApiResults;
import xyz.apleax.ALogin.Util.AvatarRenderer;
import xyz.apleax.ALogin.Util.ClientIp;
import xyz.apleax.ALogin.Util.ErrorUtils;
import xyz.apleax.ALogin.VO.AutoLoginVO;
import xyz.apleax.ALogin.VO.SkinDownloadVO;
import xyz.apleax.ALogin.VO.SkinLibraryVO;
import xyz.apleax.ALogin.VO.SkinStatusVO;
import xyz.apleax.ALogin.VO.UserConfigVO;
import xyz.apleax.ALogin.VO.UserInfoVO;

import java.util.Arrays;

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
    /**
     * 公开可缓存的图片响应：ETag 校验，命中即 304
     */
    private static final String PUBLIC_CACHE_CONTROL = "public, max-age=0, must-revalidate";
    /**
     * 登录态私有图片响应：只允许浏览器私有缓存
     */
    private static final String PRIVATE_CACHE_CONTROL = "private, max-age=0, must-revalidate";

    private final UserService userService;

    @Mapping(path = "/GetUserInfo", method = MethodType.GET,
            name = "获取用户信息", description = "获取用户信息接口，用于获取用户信息")
    public Result<UserInfoVO> GetUserInfo() {
        return ApiResults.ok(userService.getUserInfo());
    }

    @Mapping(path = "/Config", method = MethodType.GET,
            name = "获取用户配置", description = "返回当前账号的自动登录开关等个人配置")
    public Result<UserConfigVO> Config(Context ctx) {
        if (ctx != null) ctx.headerSet("Cache-Control", "no-store");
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
        Integer side = parseSide(ctx, size);
        if (side == null) return;
        Boolean withOverlay = parseOverlay(ctx, overlay);
        if (withOverlay == null) return;
        byte[] png = userService.avatar(uuid, side, withOverlay);
        writeImage(ctx, png, side, PUBLIC_CACHE_CONTROL);
    }

    @Mapping(path = "/SkinLibrary", method = MethodType.GET,
            name = "皮肤衣柜", description = "返回当前账号的衣柜条目、上限与正在使用的那一条")
    public Result<SkinLibraryVO> SkinLibrary() {
        return ApiResults.ok(userService.getSkinLibrary());
    }

    @Mapping(path = "/SkinLibrary/Use", method = MethodType.POST,
            name = "使用衣柜皮肤", description = "把衣柜里的一条设为当前使用的皮肤，切换后头像立即刷新")
    public Result<Boolean> UseSkinLibraryItem(String id) {
        return ApiResults.ok(userService.useSkinLibraryItem(parseItemId(id)));
    }

    @Mapping(path = "/SkinLibrary", method = MethodType.DELETE,
            name = "删除衣柜皮肤", description = "删除衣柜条目；正在使用的那条需要先切换再删")
    public Result<Boolean> DeleteSkinLibraryItem(String id) {
        return ApiResults.ok(userService.deleteSkinLibraryItem(parseItemId(id)));
    }

    @Mapping(path = "/SkinAvatar", method = MethodType.GET,
            name = "衣柜皮肤预览", description = "按条目 id 渲染预览头像 PNG；size(1-512)、overlay(true/false，缺省 false)")
    public void SkinAvatar(String id, String size, String overlay, Context ctx) throws Throwable {
        Long itemId = parseItemId(id);
        Integer side = parseSide(ctx, size);
        if (side == null) return;
        Boolean withOverlay = parseOverlay(ctx, overlay);
        if (withOverlay == null) return;
        byte[] png = userService.skinAvatarItem(itemId, side, withOverlay);
        writeImage(ctx, png, side, PRIVATE_CACHE_CONTROL);
    }

    @Mapping(path = "/SkinDownload", method = MethodType.GET,
            name = "下载衣柜皮肤",
            description = "下载自己衣柜里的 64×64 原始皮肤 PNG；需登录，只能下载自己的条目")
    public void SkinDownload(String id, Context ctx) throws Throwable {
        Long itemId = parseItemId(id);
        SkinDownloadVO skin = userService.skinDownloadItem(itemId);
        byte[] body = skin.png();
        // ETag 取内容摘要，重复下载时返回 304
        String etag = "\"" + Integer.toHexString(Arrays.hashCode(body)) + "\"";
        ctx.headerSet("ETag", etag);
        ctx.headerSet("Cache-Control", PRIVATE_CACHE_CONTROL);
        if (skin.variant() != null && !skin.variant().isBlank())
            ctx.headerSet("X-Skin-Variant", skin.variant());
        if (etag.equals(ctx.header("If-None-Match"))) {
            ctx.status(304);
            return;
        }
        ctx.contentType("image/png");
        ctx.headerSet("Content-Disposition",
                "attachment; filename=\"" + skin.fileName() + "\"");
        ctx.output(body);
    }

    /**
     * 解析衣柜条目 id；缺参、空白或非数字抛参数错误，条目是否存在由业务层判断
     */
    private static Long parseItemId(String id) {
        if (id == null || id.isBlank()) throw ApiException.of(ErrorCode.PARAM_INVALID);
        try {
            return Long.valueOf(id.trim());
        } catch (NumberFormatException e) {
            throw ApiException.of(ErrorCode.PARAM_INVALID);
        }
    }

    /**
     * 解析尺寸参数；缺省用默认边长，非整数或越界（1-512）时已写好 400 响应并返回 {@code null}
     */
    private static Integer parseSide(Context ctx, String size) throws Throwable {
        if (size == null || size.isBlank()) return AvatarRenderer.DEFAULT_SIZE;
        int value;
        try {
            value = Integer.parseInt(size.trim());
        } catch (NumberFormatException e) {
            badRequest(ctx, ErrorCode.AVATAR_SIZE_INVALID);
            return null;
        }
        if (value < AvatarRenderer.MIN_SIZE || value > AvatarRenderer.MAX_SIZE) {
            badRequest(ctx, ErrorCode.AVATAR_SIZE_INVALID);
            return null;
        }
        return value;
    }

    /**
     * 解析帽子层开关；只认 true/false（大小写不敏感），非法时已写好 400 响应并返回 {@code null}
     */
    private static Boolean parseOverlay(Context ctx, String overlay) throws Throwable {
        if (overlay == null || overlay.isBlank()) return false;
        String value = overlay.trim();
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        badRequest(ctx, ErrorCode.AVATAR_OVERLAY_INVALID);
        return null;
    }

    /**
     * 输出 PNG；{@code png} 为空时用占位头像兜底
     */
    private static void writeImage(Context ctx, byte[] png, int side, String cacheControl) throws Throwable {
        byte[] body = png == null ? AvatarRenderer.placeholder(side) : png;
        // ETag 取内容摘要：切换皮肤后同一 URL 的 ETag 会变，浏览器必须拿新图，不会再挂旧缓存
        String etag = "\"" + Integer.toHexString(Arrays.hashCode(body)) + "\"";
        ctx.headerSet("ETag", etag);
        ctx.headerSet("Cache-Control", cacheControl);
        if (etag.equals(ctx.header("If-None-Match"))) {
            ctx.status(304);
            return;
        }
        ctx.contentType("image/png");
        ctx.output(body);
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
        // 服务端解析的客户端 IP：写入 last_login_ip 以此为准；playerIp 参数保留但语义变为「自报兜底值」（UNV-05）
        String resolvedIp = resolveClientIp(ctx);
        try {
            GameProfile profile = null;
            if (token != null && !token.isBlank()) profile = userService.GameProfile(token, "", playerIp, resolvedIp);
            else if (uuid != null && !uuid.isBlank()) profile = userService.GameProfile("", uuid, playerIp, resolvedIp);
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

    /**
     * 解析本次请求的客户端 IP（安全默认：不信任转发头），与 Account 控制器的 resolveClientIp 同款逻辑。
     * <p>
     * 不能用 {@code ctx.realIp()}：Solon 的 {@code HostUtil.getRealIp} 无条件优先 {@code X-Real-IP} /
     * {@code X-Forwarded-For} 第一段，而这两个头客户端可任意伪造 —— GameProfile 的 playerIp 本就是自报值，
     * 服务端解析必须同样只信受信代理白名单（{@code Security.client-ip.trusted-proxies}）内的转发头。
     *
     * @return 合法 IP 字面量；取不到/非法时返回 null（服务层按「服务端解析不可用」处理）
     */
    private static String resolveClientIp(Context ctx) {
        if (ctx == null) return null;
        return ClientIp.resolve(ctx.remoteIp(),
                ctx.header(ClientIp.HEADER_FORWARDED_FOR),
                ctx.header(ClientIp.HEADER_REAL_IP),
                ClientIpProperties.trustedProxies());
    }
}
