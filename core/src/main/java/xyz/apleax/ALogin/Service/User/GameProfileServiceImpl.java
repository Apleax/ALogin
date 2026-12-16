package xyz.apleax.ALogin.Service.User;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Util.ClientIp;

import java.util.Collections;
import java.util.List;

/**
 *
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("user")
public class GameProfileServiceImpl {
    private final IAccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;

    public GameProfileServiceImpl(
            @Ds("DataBase") IAccountService accountService,
            @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
            @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache) {
        this.accountService = accountService;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
    }

    public GameProfile GameProfile(String token, String uuid, String playerIp, String resolvedIp) {
        String account;
        AccountPO accountPO;
        if (token != null && !token.isBlank()) {
            try {
                account = (String) StpUtil.getLoginIdByToken(token);
            } catch (NotLoginException e) {
                throw ApiException.of(ErrorCode.LOGIN_TOKEN_INVALID);
            }
        } else {
            account = accountIndexCache.get(new AccountIndexCache(AccountType.UUID, uuid));
        }
        if (account == null) throw ApiException.of(ErrorCode.PROFILE_NOT_FOUND);
        accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        if (token != null && !token.isBlank()) updateLastLoginIp(account, playerIp, resolvedIp);
        List<GameProfile.Property> properties = accountPO.getProperties();
        if (properties == null) properties = Collections.emptyList();
        return new GameProfile(
                accountPO.getMcUuid(),
                accountPO.getNickName(),
                properties);
    }

    /**
     * 尽力更新最后登录 IP，失败不影响取档案；仅 token 分支调用（uuid 分支无会话凭证，不写）。
     * <p>
     * <b>信任边界</b>：{@code reportedIp}（playerIp 参数）是调用方可任意伪造的自报值（UNV-05），
     * 不再直接落库。写入以 Controller 用受信代理规则解析的 {@code resolvedIp} 为准；仅在其不可用
     * （null/空白/非法）时，才把自报值经 {@link ClientIp#ipLiteralOrNull(String)} 严格字面量校验后兜底
     * （hostname/带端口/非法串/空白/超长一律拒绝）。两者都不可用则放弃写入并留 warn 日志。
     * 判据从宽松 {@link ClientIp#isValid(String)} 换成严格 {@link ClientIp#ipLiteralOrNull(String)}，
     * 其余入口（Login/Premium）沿用原判据，不在本改动范围内。
     */
    private void updateLastLoginIp(String account, String reportedIp, String resolvedIp) {
        // 服务端解析优先；不可用才考虑自报兜底。ipLiteralOrNull 只做字符级解析，永不触发 DNS
        String ip = ClientIp.ipLiteralOrNull(resolvedIp);
        if (ip == null) ip = ClientIp.ipLiteralOrNull(reportedIp);
        if (ip == null) {
            log.warn("忽略不可用的登录 IP（服务端解析与自报兜底均非法或缺失），account={}, resolvedLen={}, reportedLen={}",
                    account, resolvedIp == null ? 0 : resolvedIp.length(), reportedIp == null ? 0 : reportedIp.length());
            return;
        }
        try {
            boolean updated = accountService.update(new LambdaUpdateWrapper<AccountPO>()
                    .set(AccountPO::getLastLoginIp, ip)
                    .eq(AccountPO::getAccount, account));
            if (updated) accountCache.invalidate(account);
            else log.warn("更新最后登录 IP 失败，account={}", account);
        } catch (Exception e) {
            log.warn("更新最后登录 IP 异常，account={}: {}", account, e.getMessage());
        }
    }
}
