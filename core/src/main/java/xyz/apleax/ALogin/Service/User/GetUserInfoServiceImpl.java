package xyz.apleax.ALogin.Service.User;

import cn.dev33.satoken.stp.StpUtil;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.VO.UserInfoVO;

/**
 *
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("user")
public class GetUserInfoServiceImpl {
    /**
     * 头像接口路径（相对站点根），不含 size：具体尺寸由调用方按需拼接
     */
    private static final String AVATAR_PATH = "/api/web/user/Avatar";

    private final LoadingCache<@NotNull String, AccountPO> accountCache;

    public GetUserInfoServiceImpl(
            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache) {
        this.accountCache = accountCache;
    }
    
    public UserInfoVO getUserInfo() {
        String account = StpUtil.getLoginIdAsString();
        if (account == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        String uuid = accountPO.getMcUuid() == null ? null : accountPO.getMcUuid().toString();
        return new UserInfoVO(accountPO.getAccount(), accountPO.getNickName(), uuid,
                avatarUrl(uuid),
                accountPO.getPremiumUuid() == null ? null : accountPO.getPremiumUuid().toString(),
                accountPO.getPremiumName(),
                accountPO.getBedrockXuid(), accountPO.getBedrockName());
    }

    /**
     * 皮肤头像地址：只给到 uuid，尺寸由调用方按需拼（如前端 128、Plan 插件 120）
     */
    private static String avatarUrl(String uuid) {
        return uuid == null ? null : AVATAR_PATH + "?uuid=" + uuid;
    }
}
