package xyz.apleax.ALogin.Service.Bedrock;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.BindType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.Handoff;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Service.Account.AccountLoginStateService;
import xyz.apleax.ALogin.Service.Account.GameATokenPolicy;
import xyz.apleax.ALogin.Service.Premium.PremiumAssertionService;
import xyz.apleax.ALogin.Service.User.UserConfigServiceImpl;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 基岩版（XUID）免密登录、绑定与登录交接
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("bedrock")
public class BedrockServiceImpl {
    /**
     * 服务器标识：1-32 位字母、数字、点、下划线、短横线
     */
    private static final Pattern SERVER_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");

    private final PremiumAssertionService assertionService;
    private final IAccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;
    private final UserConfigServiceImpl userConfigService;
    private final Cache<@NotNull String, Handoff> handoffCache;
    private final AccountLoginStateService loginStateService;

    public BedrockServiceImpl(PremiumAssertionService assertionService,
                              @Ds("DataBase") IAccountService accountService,
                              @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
                              @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache,
                              UserConfigServiceImpl userConfigService,
                              @Inject("HandoffCache") Cache<@NotNull String, Handoff> handoffCache,
                              AccountLoginStateService loginStateService) {
        this.assertionService = assertionService;
        this.accountService = accountService;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
        this.userConfigService = userConfigService;
        this.handoffCache = handoffCache;
        this.loginStateService = loginStateService;
    }

    /**
     * 已绑定 XUID 的免密登录，返回供扩展写入进服 cookie 的 sa-token
     */
    public String autoLogin(String key, String xuid, String name) {
        if (!assertionService.matchesSharedKey(key)) throw ApiException.of(ErrorCode.CLIENT_KEY_MISMATCH);
        if (!isValidXuid(xuid)) throw ApiException.of(ErrorCode.BEDROCK_XUID_INVALID);
        String account = accountIndexCache.get(new AccountIndexCache(AccountType.BEDROCK_XUID, xuid));
        if (account == null) throw ApiException.of(ErrorCode.BEDROCK_NOT_BOUND);
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        if (!userConfigService.isAutoLoginEnabled(account, BindType.BEDROCK))
            throw ApiException.of(ErrorCode.AUTO_LOGIN_DISABLED);
        if (name != null && !name.isBlank() && !Objects.equals(name, accountPO.getBedrockName()))
            updateBedrockName(account, name);
        // B5 DES-01：基岩合并到 game 键（Java/基岩同 game 互顶），并走统一的 game 键 AToken TTL 策略
        GameATokenPolicy.login(account);
        recordLoginTimeWithoutIp(account);
        StpUtil.getTokenSession().set("loginMethod", AccountType.BEDROCK_XUID.getKey());
        return StpUtil.getTokenInfo().getTokenValue();
    }

    /**
     * 记录成功登录时间（基岩免密登录由扩展代发，不写登录 IP）；时间字段非关键元数据，失败只告警
     */
    private void recordLoginTimeWithoutIp(String account) {
        try {
            if (!loginStateService.recordLoginWithoutIp(account, System.currentTimeMillis()))
                log.warn("更新最后登录时间未命中账号，account={}", account);
        } catch (RuntimeException e) {
            log.warn("更新最后登录时间异常，account={}: {}", account, e.getMessage());
        }
    }

    /**
     * 把 XUID 绑定到 token 对应的账号（仅扩展调用）
     */
    public void bind(String key, String token, String xuid, String name) {
        if (!assertionService.matchesSharedKey(key)) throw ApiException.of(ErrorCode.CLIENT_KEY_MISMATCH);
        if (!isValidXuid(xuid)) throw ApiException.of(ErrorCode.BEDROCK_XUID_INVALID);
        Object loginId = token == null || token.isBlank() ? null : StpUtil.getLoginIdByToken(token);
        if (loginId == null) throw ApiException.of(ErrorCode.LOGIN_TOKEN_INVALID);
        String account = loginId.toString();
        String boundAccount = accountIndexCache.get(new AccountIndexCache(AccountType.BEDROCK_XUID, xuid));
        if (boundAccount != null && !boundAccount.equals(account))
            throw ApiException.of(ErrorCode.BEDROCK_TAKEN);
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        String previousXuid = accountPO.getBedrockXuid();
        if (xuid.equals(previousXuid)) {
            if (name != null && !name.isBlank() && !Objects.equals(name, accountPO.getBedrockName()))
                updateBedrockName(account, name);
            log.info("基岩版账号重复绑定（幂等），account={}, xuid={}", account, xuid);
            return;
        }
        boolean updated;
        try {
            LambdaUpdateWrapper<AccountPO> update = new LambdaUpdateWrapper<AccountPO>()
                    .set(AccountPO::getBedrockXuid, xuid)
                    .eq(AccountPO::getAccount, account);
            // 名称只用于展示：扩展不总是能给出游戏名（空串/空白），此时保留库中旧值而不是覆盖成空
            // （与 updateBedrockName、幂等分支同款判据）
            if (name != null && !name.isBlank()) update.set(AccountPO::getBedrockName, name);
            updated = accountService.update(update);
        } catch (RuntimeException e) {
            log.error("绑定基岩版 XUID 异常，account={}, xuid={}", account, xuid, e);
            throw ApiException.of(ErrorCode.BIND_FAILED_HINT);
        }
        if (!updated) {
            log.error("绑定基岩版 XUID 失败，account={}", account);
            throw ApiException.of(ErrorCode.BIND_FAILED);
        }
        accountCache.invalidate(account);
        accountIndexCache.invalidate(new AccountIndexCache(AccountType.BEDROCK_XUID, xuid));
        if (previousXuid != null)
            accountIndexCache.invalidate(new AccountIndexCache(AccountType.BEDROCK_XUID, previousXuid));
        log.info("基岩版绑定成功，account={}, xuid={}, name={}, previousXuid={}", account, xuid, name, previousXuid);
    }

    /**
     * 签发登录交接票据：按 serverId+xuid 覆盖保存（最新登录优先），供游戏侧 Geyser 一次性消费
     *
     * @param key      共享密钥（须与 Premium.assertion.secret 一致）
     * @param xuid     Xbox 账号的 XUID
     * @param token    登录侧拿到的 sa-token
     * @param serverId 服务器标识（须与游戏侧配置一致）
     */
    public boolean handoff(String key, String xuid, String token, String serverId) {
        if (!assertionService.matchesSharedKey(key)) throw ApiException.of(ErrorCode.CLIENT_KEY_MISMATCH);
        if (!isValidXuid(xuid)) throw ApiException.of(ErrorCode.BEDROCK_XUID_INVALID);
        if (!isValidServerId(serverId)) throw ApiException.of(ErrorCode.BEDROCK_HANDOFF_SERVER_INVALID);
        Object loginId = token == null || token.isBlank() ? null : StpUtil.getLoginIdByToken(token);
        if (loginId == null) throw ApiException.of(ErrorCode.BEDROCK_HANDOFF_TOKEN_INVALID);
        String account = loginId.toString();
        handoffCache.put(handoffKey(serverId, xuid), new Handoff(token, account, System.currentTimeMillis()));
        log.info("基岩版登录交接已签发，xuid={}, serverId={}, account={}", xuid, serverId, account);
        return true;
    }

    /**
     * 消费登录交接票据：取出即删除（并发下只有一次成功），重复消费与过期同样视为不存在
     *
     * @param key      共享密钥（须与 Premium.assertion.secret 一致）
     * @param xuid     Xbox 账号的 XUID
     * @param serverId 服务器标识（须与登录侧配置一致）
     * @return 签发时保存的 sa-token
     */
    public String consumeHandoff(String key, String xuid, String serverId) {
        if (!assertionService.matchesSharedKey(key)) throw ApiException.of(ErrorCode.CLIENT_KEY_MISMATCH);
        if (!isValidXuid(xuid)) throw ApiException.of(ErrorCode.BEDROCK_XUID_INVALID);
        if (!isValidServerId(serverId)) throw ApiException.of(ErrorCode.BEDROCK_HANDOFF_SERVER_INVALID);
        Handoff handoff = handoffCache.asMap().remove(handoffKey(serverId, xuid));
        if (handoff == null) throw ApiException.of(ErrorCode.BEDROCK_HANDOFF_NOT_FOUND);
        log.info("基岩版登录交接已消费，xuid={}, serverId={}, account={}", xuid, serverId, handoff.account());
        return handoff.token();
    }

    /**
     * 解除当前登录账号的基岩版绑定
     */
    public void unbindBedrock() {
        String account = StpUtil.getLoginIdAsString();
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        String previousXuid = accountPO.getBedrockXuid();
        if (previousXuid == null) throw ApiException.of(ErrorCode.BEDROCK_BIND_NOT_FOUND);
        boolean updated;
        try {
            updated = accountService.update(new LambdaUpdateWrapper<AccountPO>()
                    .set(AccountPO::getBedrockXuid, null)
                    .set(AccountPO::getBedrockName, null)
                    .eq(AccountPO::getAccount, account));
        } catch (RuntimeException e) {
            log.error("解绑基岩版 XUID 异常，account={}, xuid={}", account, previousXuid, e);
            throw ApiException.of(ErrorCode.UPDATE_FAILED);
        }
        if (!updated) {
            log.error("解绑基岩版 XUID 失败，account={}", account);
            throw ApiException.of(ErrorCode.UPDATE_FAILED);
        }
        accountCache.invalidate(account);
        accountIndexCache.invalidate(new AccountIndexCache(AccountType.BEDROCK_XUID, previousXuid));
        log.info("基岩版解绑成功，account={}, xuid={}", account, previousXuid);
    }

    /**
     * 同步基岩版展示名称（仅用于展示）
     */
    private void updateBedrockName(String account, String name) {
        if (name == null || name.isBlank()) return;
        try {
            if (accountService.update(new LambdaUpdateWrapper<AccountPO>()
                    .set(AccountPO::getBedrockName, name)
                    .eq(AccountPO::getAccount, account))) {
                accountCache.invalidate(account);
                log.info("基岩版名称已同步，account={}, name={}", account, name);
            }
        } catch (RuntimeException e) {
            log.warn("同步基岩版名称异常，account={}: {}", account, e.getMessage());
        }
    }

    /**
     * XUID 是 Xbox 账号的十进制数字 ID
     */
    private static boolean isValidXuid(String xuid) {
        return xuid != null && !xuid.isBlank() && xuid.length() <= 32
                && xuid.chars().allMatch(Character::isDigit);
    }

    /**
     * 票据键：同一 serverId + xuid 只保留最新一次签发
     */
    private static String handoffKey(String serverId, String xuid) {
        return serverId + ":" + xuid;
    }

    /**
     * 服务器标识：1-32 位字母、数字、点、下划线、短横线
     */
    private static boolean isValidServerId(String serverId) {
        return serverId != null && SERVER_ID_PATTERN.matcher(serverId).matches();
    }
}
