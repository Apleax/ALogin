package xyz.apleax.ALogin.Service.Premium;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.temp.SaTempUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.dami2.Dami;
import org.noear.dami2.solon.annotation.DamiTopic;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Managed;
import org.noear.solon.core.bean.LifecycleBean;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.Enum.BindType;
import xyz.apleax.ALogin.Error.ApiException;
import xyz.apleax.ALogin.Error.ErrorCode;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.PremiumDeviceCode;
import xyz.apleax.ALogin.POJO.PremiumFlowStatus;
import xyz.apleax.ALogin.POJO.PremiumProfile;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.Service.Account.AccountLoginStateService;
import xyz.apleax.ALogin.Service.Account.GameATokenPolicy;
import xyz.apleax.ALogin.Service.User.UserConfigServiceImpl;
import xyz.apleax.ALogin.Util.ClientIp;
import xyz.apleax.ALogin.Util.RandomStringUtils;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * 正版（微软 OAuth）绑定与一键登录
 *
 * @author Apleax
 */
@Slf4j
@Managed
@DamiTopic("premium")
public class PremiumServiceImpl implements LifecycleBean {
    /**
     * 设备码授权流程状态（过期自动清理）
     */
    private static final Cache<String, Flow> FLOWS = Caffeine.newBuilder()
            .maximumSize(1_000)
            .expireAfterWrite(Duration.ofMinutes(20))
            .build();
    private final ExecutorService flowExecutor = Executors.newVirtualThreadPerTaskExecutor();

    private final PremiumOAuthService oauthService;
    private final PremiumAssertionService assertionService;
    private final IAccountService accountService;
    private final LoadingCache<@NotNull String, AccountPO> accountCache;
    private final LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache;
    private final UserConfigServiceImpl userConfigService;
    private final AccountLoginStateService loginStateService;

    public PremiumServiceImpl(PremiumOAuthService oauthService,
                              PremiumAssertionService assertionService,
                              @Ds("DataBase") IAccountService accountService,
                              @Inject("AccountCache") LoadingCache<@NotNull String, AccountPO> accountCache,
                              @Inject("AccountIndexCache") LoadingCache<@NotNull AccountIndexCache, String> accountIndexCache,
                              UserConfigServiceImpl userConfigService,
                              AccountLoginStateService loginStateService) {
        this.oauthService = oauthService;
        this.assertionService = assertionService;
        this.accountService = accountService;
        this.accountCache = accountCache;
        this.accountIndexCache = accountIndexCache;
        this.userConfigService = userConfigService;
        this.loginStateService = loginStateService;
    }

    @Override
    public void stop() {
        flowExecutor.shutdownNow();
    }

    /**
     * 发起绑定正版账号的设备码授权（需网页已登录）
     */
    public PremiumDeviceCode getBindCode() {
        return startFlow("bind", StpUtil.getLoginIdAsString(), null, null);
    }

    /**
     * 发起"微软账号一键进入"的设备码授权
     *
     * @param token  进服会话临时 token
     * @param realIp 来源 IP
     */
    public PremiumDeviceCode getLoginCode(String token, String realIp) {
        if (token == null || token.isBlank() || SaTempUtil.parseToken(token, UUID.class) == null)
            throw ApiException.of(ErrorCode.GAME_TOKEN_INVALID);
        return startFlow("login", null, token, realIp);
    }

    /**
     * 已绑定正版 UUID 名单（换行分隔）
     */
    public String getBoundUuids(String key) {
        if (!assertionService.matchesSharedKey(key)) throw ApiException.of(ErrorCode.CLIENT_KEY_MISMATCH);
        List<AccountPO> accounts = accountService.list(new LambdaQueryWrapper<AccountPO>()
                .select(AccountPO::getPremiumUuid)
                .isNotNull(AccountPO::getPremiumUuid));
        String joined = accounts.stream()
                // 元素级过滤必须放在 map 之前：premium_uuid 为空串/非法值的行会被 MyBatis 映射成
                // null 元素（历史上正是这个 NPE 让插件拉不到名单），先滤元素再取字段
                .filter(Objects::nonNull)
                .map(AccountPO::getPremiumUuid)
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .collect(Collectors.joining("\n"));
        return joined;
    }

    /**
     * 查询授权流程状态（前端轮询用）
     */
    public PremiumFlowStatus getStatus(String flowKey) {
        Flow flow = FLOWS.getIfPresent(flowKey);
        if (flow == null) throw ApiException.of(ErrorCode.FLOW_NOT_FOUND);
        return new PremiumFlowStatus(flow.status, flow.message, flow.name, flow.code);
    }

    /**
     * 发起一次设备码授权
     */
    private PremiumDeviceCode startFlow(String type, String account, String gameToken, String realIp) {
        PremiumOAuthService.DeviceCode deviceCode = oauthService.startDeviceCode();

        String flowKey = RandomStringUtils.generateLowerUpper(32);
        Flow flow = new Flow(type, account, gameToken, realIp, deviceCode.deviceCode());
        FLOWS.put(flowKey, flow);
        flowExecutor.submit(() -> {
            try {
                pollUntilDone(flow, deviceCode);
            } catch (ApiException e) {
                flow.fail(e);
            } catch (Exception e) {
                log.error("设备码轮询异常，type={}, flowKey={}", type, flowKey, e);
                flow.fail(ErrorCode.PREMIUM_FLOW_FAILED);
            }
        });
        log.info("已发起正版设备码授权，type={}, account={}, 有效期={}秒",
                type, account, deviceCode.expiresInSeconds());
        return new PremiumDeviceCode(flowKey, deviceCode.userCode(),
                deviceCode.verificationUri(), deviceCode.expiresInSeconds());
    }

    @SuppressWarnings("BusyWait")
    private void pollUntilDone(Flow flow, PremiumOAuthService.DeviceCode deviceCode) {
        long deadline = System.currentTimeMillis() + deviceCode.expiresInSeconds() * 1000L;
        long intervalMillis = deviceCode.intervalSeconds() * 1000L;
        while (System.currentTimeMillis() < deadline && PremiumFlowStatus.PENDING.equals(flow.status)) {
            PremiumOAuthService.DevicePoll polled = oauthService.pollDeviceCode(flow.deviceCode);
            switch (polled.status()) {
                case PENDING -> intervalMillis = deviceCode.intervalSeconds() * 1000L;
                case SLOW_DOWN -> intervalMillis += 5_000L;
                case SUCCESS -> {
                    complete(flow, polled.microsoftToken());
                    return;
                }
                case FAILED -> {
                    flow.fail(polled.errorCode());
                    return;
                }
            }
            long waitMillis = Math.max(intervalMillis, 1_000L);
            try {
                Thread.sleep(waitMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // 轮询被中断（应用关闭等）：流程不能停在 pending，否则前端会一直轮询到 20 分钟后才报"会话不存在"
                if (PremiumFlowStatus.PENDING.equals(flow.status)) flow.fail(ErrorCode.PREMIUM_FLOW_CANCELLED);
                return;
            }
        }
        if (PremiumFlowStatus.PENDING.equals(flow.status)) flow.fail(ErrorCode.PREMIUM_FLOW_TIMEOUT);
    }

    /**
     * 授权成功后的收尾
     */
    private void complete(Flow flow, String microsoftToken) {
        PremiumProfile profile;
        try {
            profile = oauthService.resolveProfile(microsoftToken);
        } catch (ApiException e) {
            flow.fail(e);
            return;
        }
        try {
            if ("bind".equals(flow.type)) bind(flow.account, profile);
            else login(flow.gameToken, profile, flow.realIp);
        } catch (ApiException e) {
            flow.fail(e);
            return;
        }
        flow.succeed(profile.name());
    }

    /**
     * 绑定：把正版 UUID 写入账号（幂等；已被其他账号绑定则拒绝）
     */
    public PremiumProfile bind(String account, PremiumProfile profile) {
        AccountIndexCache key = new AccountIndexCache(AccountType.PREMIUM_UUID, profile.uuid().toString());
        String boundAccount = accountIndexCache.get(key);
        if (boundAccount != null && !boundAccount.equals(account))
            throw ApiException.of(ErrorCode.PREMIUM_TAKEN);
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        UUID previousUuid = accountPO.getPremiumUuid();
        if (profile.uuid().equals(previousUuid)) {
            if (!Objects.equals(profile.name(), accountPO.getPremiumName()))
                if (updatePremiumName(account, profile.name()))
                    log.debug("正版账号重复绑定（幂等），补写正版名称，account={}, name={}", account, profile.name());
                else log.warn("正版账号重复绑定（幂等），正版名称补写失败，account={}", account);
            else log.info("正版账号重复绑定（幂等），account={}, premiumUuid={}", account, profile.uuid());
            return profile;
        }
        boolean updated;
        try {
            LambdaUpdateWrapper<AccountPO> update = new LambdaUpdateWrapper<AccountPO>()
                    .set(AccountPO::getPremiumUuid, profile.uuid())
                    .eq(AccountPO::getAccount, account);
            // 名称只用于展示：本次拿不到名字时保留库中旧值，不能用空串覆盖（与 updatePremiumName 同款判据）
            if (profile.name() != null && !profile.name().isBlank())
                update.set(AccountPO::getPremiumName, profile.name());
            updated = accountService.update(update);
        } catch (RuntimeException e) {
            log.error("绑定正版 UUID 异常，account={}, premiumUuid={}", account, profile.uuid(), e);
            throw ApiException.of(ErrorCode.BIND_FAILED_HINT);
        }
        if (!updated) {
            log.error("绑定正版 UUID 失败，account={}", account);
            throw ApiException.of(ErrorCode.BIND_FAILED);
        }
        accountCache.invalidate(account);
        accountIndexCache.invalidate(key);
        if (previousUuid != null)
            accountIndexCache.invalidate(new AccountIndexCache(AccountType.PREMIUM_UUID, previousUuid.toString()));
        log.info("正版绑定成功，account={}, premiumUuid={}, previousPremiumUuid={}, name={}",
                account, profile.uuid(), previousUuid, profile.name());
        return profile;
    }

    /**
     * 解除当前登录账号的正版（Java）绑定
     */
    public void unbindPremium() {
        String account = StpUtil.getLoginIdAsString();
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        UUID previousUuid = accountPO.getPremiumUuid();
        if (previousUuid == null) throw ApiException.of(ErrorCode.PREMIUM_BIND_NOT_FOUND);
        boolean updated;
        try {
            updated = accountService.update(new LambdaUpdateWrapper<AccountPO>()
                    .set(AccountPO::getPremiumUuid, null)
                    .set(AccountPO::getPremiumName, null)
                    .eq(AccountPO::getAccount, account));
        } catch (RuntimeException e) {
            log.error("解绑正版 UUID 异常，account={}, premiumUuid={}", account, previousUuid, e);
            throw ApiException.of(ErrorCode.UPDATE_FAILED);
        }
        if (!updated) {
            log.error("解绑正版 UUID 失败，account={}", account);
            throw ApiException.of(ErrorCode.UPDATE_FAILED);
        }
        accountCache.invalidate(account);
        accountIndexCache.invalidate(new AccountIndexCache(AccountType.PREMIUM_UUID, previousUuid.toString()));
        log.info("正版解绑成功，account={}, premiumUuid={}", account, previousUuid);
    }

    /**
     * 同步正版名称（仅用于展示）
     */
    private boolean updatePremiumName(String account, String name) {
        if (name == null || name.isBlank()) return false;
        try {
            boolean updated = accountService.update(new LambdaUpdateWrapper<AccountPO>()
                    .set(AccountPO::getPremiumName, name)
                    .eq(AccountPO::getAccount, account));
            if (updated) accountCache.invalidate(account);
            return updated;
        } catch (RuntimeException e) {
            log.warn("更新正版名称异常，account={}: {}", account, e.getMessage());
            return false;
        }
    }

    /**
     * 一键登录：按正版 UUID 找到账号并通知登录服放行
     */
    private PremiumProfile login(String token, PremiumProfile profile, String realIp) {
        if (!ClientIp.isValid(realIp)) throw ApiException.of(ErrorCode.IP_UNAVAILABLE);
        String account = accountIndexCache.get(
                new AccountIndexCache(AccountType.PREMIUM_UUID, profile.uuid().toString()));
        if (account == null) throw ApiException.of(ErrorCode.PREMIUM_NOT_BOUND_HINT);
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        return completeLogin(account, accountPO, realIp, token, profile);
    }

    /**
     * 自动登录：由 PremiumAutoLoginListener 调用，dami 线程置登录态需 mock 上下文
     *
     * @param token 本次进服会话的临时 token（登录服 spawn 阶段已生成，LoginEvent 靠它定位玩家）。
     *              复用同一个而不是新建一个：一次进服只留一个可重放凭证，且与网页兜底链接同源
     */
    public PremiumProfile autoLogin(String account, String token, PremiumProfile profile, String realIp) {
        if (token == null || token.isBlank()) {
            log.warn("正版自动登录被拒：缺少进服临时 token，account={}", account);
            throw ApiException.of(ErrorCode.LOGIN_CREDENTIAL_MISSING);
        }
        String boundAccount = accountIndexCache.get(
                new AccountIndexCache(AccountType.PREMIUM_UUID, profile.uuid().toString()));
        if (account == null || !account.equals(boundAccount)) {
            log.warn("正版自动登录被拒：绑定关系不匹配，account={}, premiumUuid={}", account, profile.uuid());
            throw ApiException.of(ErrorCode.PREMIUM_NOT_BOUND);
        }
        AccountPO accountPO = accountCache.get(account);
        if (accountPO == null) throw ApiException.of(ErrorCode.ACCOUNT_NOT_FOUND);
        if (!userConfigService.isAutoLoginEnabled(account, BindType.JAVA))
            throw ApiException.of(ErrorCode.AUTO_LOGIN_DISABLED);
        return completeLogin(account, accountPO, realIp, token, profile);
    }

    /**
     * 正版登录收尾：记录 IP/名称、置登录态并触发 LoginEvent 放行。
     * 在轮询线程执行时无 sa-token 上下文，统一使用 mock 上下文。
     */
    private PremiumProfile completeLogin(String account, AccountPO accountPO, String realIp,
                                         String token, PremiumProfile profile) {
        SaTokenContextMockUtil.setMockContext();
        try {
            if (!Objects.equals(profile.name(), accountPO.getPremiumName())
                    && updatePremiumName(account, profile.name()))
                log.info("正版名称变更已同步，account={}, premiumName={}", account, profile.name());
            if (ClientIp.isValid(realIp)) {
                boolean updated = loginStateService.recordLogin(account, realIp, System.currentTimeMillis());
                if (!updated) {
                    log.error("更新最后登录 IP 失败，拒绝正版登录，account={}", account);
                    throw ApiException.of(ErrorCode.LOGIN_PERSIST_FAILED);
                }
            } else {
                try {
                    if (!loginStateService.recordLoginWithoutIp(account, System.currentTimeMillis())) {
                        log.warn("更新最后登录时间失败，account={}", account);
                    }
                } catch (RuntimeException e) {
                    log.warn("更新最后登录时间异常，account={}: {}", account, e.getMessage());
                }
            }
            // B5 DES-01 A：正版自动登录/一键登录统一走 game 键 AToken TTL 策略
            GameATokenPolicy.login(account);
            StpUtil.getTokenSession().set("loginMethod", AccountType.PREMIUM_UUID.getKey());
            Dami.bus().send("LoginEvent", loginEventPayload(account, token, StpUtil.getTokenValue()));
            return profile;
        } finally {
            SaTokenContextMockUtil.clearContext();
        }
    }

    /**
     * LoginEvent 载荷：sessionToken 必须是本次登录刚生成的 token，下游不得按 account 反查"最后一个 token"
     */
    private Map<String, String> loginEventPayload(String account, String token, String sessionToken) {
        Map<String, String> payload = new HashMap<>();
        payload.put("account", account);
        if (token != null) payload.put("token", token);
        if (sessionToken != null && !sessionToken.isBlank()) payload.put("sessionToken", sessionToken);
        // 本次登录的账号↔正版绑定已经生效（账号就是按 premium_uuid 查出来的），
        // 明确告知下游不必再走 PremiumBind 兜底，省掉一次必然幂等的绑定写入
        payload.put("premiumBound", "true");
        // B2-1 / A06：正版自动登录/一键登录是合法放行生产者，显式确认
        payload.put("confirmed", "true");
        return payload;
    }

    /**
     * 一次设备码授权流程
     */
    private static final class Flow {
        private final String type;
        private final String account;
        private final String gameToken;
        private final String realIp;
        /**
         * 原始 device_code，不下发前端
         */
        private final String deviceCode;
        private volatile String status = PremiumFlowStatus.PENDING;
        private volatile String message;
        private volatile String name;
        /**
         * 业务码，成功/等待为 200
         */
        private volatile Integer code = 200;

        private Flow(String type, String account, String gameToken, String realIp, String deviceCode) {
            this.type = type;
            this.account = account;
            this.gameToken = gameToken;
            this.realIp = realIp;
            this.deviceCode = deviceCode;
        }

        private void succeed(String name) {
            this.name = name;
            this.code = 200;
            this.status = PremiumFlowStatus.SUCCESS;
        }

        private void fail(ErrorCode code) {
            this.code = code.code();
            this.message = code.message();
            this.status = PremiumFlowStatus.ERROR;
        }

        private void fail(ApiException e) {
            this.code = e.errorCode().code();
            this.message = e.description();
            this.status = PremiumFlowStatus.ERROR;
        }
    }
}
