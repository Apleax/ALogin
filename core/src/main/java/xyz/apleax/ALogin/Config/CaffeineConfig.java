package xyz.apleax.ALogin.Config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.RemovalCause;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.noear.solon.Solon;
import org.noear.solon.annotation.Configuration;
import org.noear.solon.annotation.Managed;
import org.noear.solon.core.bean.LifecycleBean;
import org.noear.solon.data.annotation.Ds;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.UserConfigPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.Handoff;
import xyz.apleax.ALogin.POJO.ServerState;
import xyz.apleax.ALogin.POJO.VerifyCodeKey;
import xyz.apleax.ALogin.POJO.VerifyCodePOJO;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.SQL.Service.IUserConfigService;
import xyz.apleax.ALogin.Service.Account.IpSendQuota;
import xyz.apleax.ALogin.Service.Account.IpThrottleState;
import xyz.apleax.ALogin.Service.User.AvatarDefaultProvider;
import xyz.apleax.ALogin.TypeHandler.UuidTypeHandler;
import xyz.apleax.ALogin.Util.RandomStringUtils;
import xyz.apleax.ALogin.VO.SkinStatusVO;

import java.awt.image.BufferedImage;
import java.time.Duration;

/**
 * 所有的缓存配置
 *
 * @author Apleax
 */
@Slf4j
@Configuration
public record CaffeineConfig(@Ds("DataBase") IAccountService accountService,
                             @Ds("DataBase") IUserConfigService userConfigService,
                             LoginThrottleProperties throttleProperties) implements LifecycleBean {
    private static final String CACHE_REMOVED_SIMPLE = "键 {} 被移除，原因：{}";
    /**
     * 头像渲染缓存的总字节上限
     */
    private static final long AVATAR_RENDER_CACHE_MAX_BYTES = 32L * 1024 * 1024;
    /**
     * 头像未命中负缓存存活时间
     */
    private static final Duration AVATAR_MISS_CACHE_TTL = Duration.ofMinutes(1);

    private static void onRemoval(Object key, Object value, RemovalCause cause) {
        log.debug(CACHE_REMOVED_SIMPLE, key, cause);
    }

    @Override
    public void start() {
        log.info("Caching Components Loading Complete");
    }

    //验证码缓存
    @Managed(name = "VerifyCode", index = -100)
    public LoadingCache<@NotNull VerifyCodeKey, VerifyCodePOJO> VerifyCode() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(500)
                .initialCapacity(100)
                .expireAfterWrite(Duration.ofMinutes(30))
                .recordStats()
                .build(_ -> new VerifyCodePOJO(RandomStringUtils.generateLowerUpper(4), null));
    }

    // 账号缓存
    @Managed(name = "AccountCache", index = -100)
    public LoadingCache<@NotNull String, AccountPO> AccountCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(3_000)
                .initialCapacity(2000)
                .expireAfterAccess(Duration.ofHours(12))
                .refreshAfterWrite(Duration.ofHours(1))
                .recordStats()
                .build(account -> accountService.getOne(new LambdaQueryWrapper<AccountPO>()
                        .eq(AccountPO::getAccount, account)));
    }

    // 账号索引缓存
    @Managed(name = "AccountIndexCache", index = -100)
    public LoadingCache<@NotNull AccountIndexCache, String> AccountIndexCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(3_000)
                .initialCapacity(2000)
                .expireAfterAccess(Duration.ofHours(12))
                .refreshAfterWrite(Duration.ofHours(1))
                .recordStats()
                .build(Type -> {
                    LambdaQueryWrapper<AccountPO> queryWrapper =
                            new LambdaQueryWrapper<AccountPO>()
                                    .select(AccountPO::getAccount);
                    switch (Type.index()) {
                        case ACCOUNT -> queryWrapper.eq(AccountPO::getAccount, Type.value());
                        case EMAIL -> queryWrapper.eq(AccountPO::getEmail, Type.value());
                        case QQ_ACCOUNT -> queryWrapper.eq(AccountPO::getQqAccount, Type.value());
                        case UUID -> queryWrapper.eq(AccountPO::getMcUuid, UuidTypeHandler.parse(Type.value()));
                        case PREMIUM_UUID ->
                                queryWrapper.eq(AccountPO::getPremiumUuid, UuidTypeHandler.parse(Type.value()));
                        case BEDROCK_XUID -> queryWrapper.eq(AccountPO::getBedrockXuid, Type.value());
                    }
                    AccountPO accountPO = accountService.getOne(queryWrapper);
                    return accountPO == null ? null : accountPO.getAccount();
                });
    }

    // IP 冷却缓存：key = 客户端 IP，值是不可变的窗口状态。TTL 由 LoginThrottle 配置推导（见 ipThrottleTtl）：
    // 窗口计数与冷却截止都落在这条时间线上，每次失败写回会刷新 TTL，取两者最大值可保证冷却不会因缓存先过期而丢
    @Managed(name = "IpThrottleCache", index = -100)
    public Cache<@NotNull String, IpThrottleState> IpThrottleCache() {
        return ipThrottleCache(ipThrottleTtl());
    }

    /**
     * IP 冷却缓存的 TTL：{@code max(ip-window-minutes, ip-cooldown-minutes)}（红队 A#8：
     * 原实现写死 10 分钟，运维把 cooldown 配大后缓存会提前过期、冷却实际变短）。
     * <p>
     * 属性缺失时回退 10 分钟（与旧行为一致）；属性 bean 尚未注入时 getter 自带默认值兜底。
     */
    Duration ipThrottleTtl() {
        if (throttleProperties == null) return Duration.ofMinutes(10);
        int minutes = Math.max(throttleProperties.ipWindowMinutes(), throttleProperties.ipCooldownMinutes());
        return Duration.ofMinutes(Math.max(1, minutes));
    }

    // IP 发信配额缓存：key = 客户端 IP，24h 窗口，日上限 30 封（规格 §3.4）
    @Managed(name = "IpSendQuotaCache", index = -100)
    public Cache<@NotNull String, IpSendQuota> IpSendQuotaCache() {
        return ipSendQuotaCache(Duration.ofHours(24));
    }

    // 用户配置缓存：无行时返回默认对象（两个开关都是开），由 UserConfigServiceImpl 解释
    @Managed(name = "UserConfigCache", index = -100)
    public LoadingCache<@NotNull String, UserConfigPO> UserConfigCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(3_000)
                .initialCapacity(2000)
                .expireAfterAccess(Duration.ofHours(12))
                .refreshAfterWrite(Duration.ofHours(1))
                .recordStats()
                .build(account -> {
                    UserConfigPO userConfig = userConfigService.getOne(new LambdaQueryWrapper<UserConfigPO>()
                            .eq(UserConfigPO::getAccount, account));
                    return userConfig == null ? UserConfigPO.defaults(account) : userConfig;
                });
    }

    // 服务器代理状态缓存：键为 server-id，值由 Agent 上报更新，不需要加载器
    @Managed(name = "ServerStateCache", index = -100)
    public Cache<@NotNull String, ServerState> ServerStateCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(64)
                .recordStats()
                .build();
    }

    // 默认头像缓存：key = 配置的来源（Avatar.default-source）。加载失败返回 null，
    // Caffeine 不缓存 null，所以配置修好后下一次请求立即生效，也不会把失败结果缓存住。
    @Managed(name = "AvatarDefaultCache", index = -100)
    public LoadingCache<@NotNull String, BufferedImage> AvatarDefaultCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(4)
                .expireAfterWrite(Duration.ofHours(1))
                .recordStats()
                .build(AvatarDefaultProvider::resolve);
    }

    // 头像渲染结果缓存：key = mcUuid|版本|size|overlay，按总字节数限额
    @Managed(name = "AvatarRenderCache", index = -100)
    public Cache<@NotNull String, byte[]> AvatarRenderCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumWeight(AVATAR_RENDER_CACHE_MAX_BYTES)
                .weigher((String key, byte[] png) -> png.length)
                .expireAfterAccess(Duration.ofMinutes(30))
                .recordStats()
                .build();
    }

    /**
     * 默认头像按边长编码后的 PNG 缓存：key = 来源|边长；由 {@code AvatarDefaultProvider} 自持
     */
    public static Cache<@NotNull String, byte[]> avatarDefaultPngCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(16)
                .recordStats()
                .build();
    }

    /**
     * 头像未命中负缓存：key = mcUuid|版本，值为标记；由 {@code AvatarServiceImpl} 自持，短 TTL 避免脏标记
     */
    public static Cache<@NotNull String, Boolean> avatarMissCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(10_000)
                .expireAfterWrite(AVATAR_MISS_CACHE_TTL)
                .recordStats()
                .build();
    }

    // 皮肤处理状态：上传后写入，10 分钟无更新即过期；只放内存，不进库
    @Managed(name = "SkinStatusCache", index = -100)
    public Cache<@NotNull String, SkinStatusVO> SkinStatusCache() {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(3_000)
                .expireAfterWrite(Duration.ofMinutes(10))
                .recordStats()
                .build();
    }

    // 基岩版登录交接票据：key = serverId:xuid，登录侧 Geyser 签发、游戏侧 Geyser 一次性消费
    @Managed(name = "HandoffCache", index = -100)
    public Cache<@NotNull String, Handoff> HandoffCache() {
        return handoffCache(Duration.ofSeconds(Solon.cfg().getLong("Bedrock.handoff.ttl-seconds", 60L)),
                Solon.cfg().getLong("Bedrock.handoff.max-size", 3000L));
    }

    /**
     * IP 冷却缓存的构造入口：单独抽出来，单测可以用短 TTL 验证窗口过期语义（生产走 {@link #IpThrottleCache()}）
     */
    static Cache<@NotNull String, IpThrottleState> ipThrottleCache(Duration ttl) {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(10_000)
                .expireAfterWrite(ttl)
                .recordStats()
                .build();
    }

    /**
     * IP 发信配额缓存的构造入口：单独抽出来，单测可以直接构造（生产走 {@link #IpSendQuotaCache()}）
     */
    static Cache<@NotNull String, IpSendQuota> ipSendQuotaCache(Duration ttl) {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(10_000)
                .expireAfterWrite(ttl)
                .recordStats()
                .build();
    }

    /**
     * 票据缓存的构造入口：单独抽出来，单测可以用短 TTL 验证过期语义（生产走 {@link #HandoffCache()}）
     */
    static Cache<@NotNull String, Handoff> handoffCache(Duration ttl, long maxSize) {
        return Caffeine.newBuilder()
                .removalListener(CaffeineConfig::onRemoval)
                .maximumSize(maxSize)
                .expireAfterWrite(ttl)
                .recordStats()
                .build();
    }
}
