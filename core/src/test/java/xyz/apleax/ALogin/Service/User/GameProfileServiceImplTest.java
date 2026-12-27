package xyz.apleax.ALogin.Service.User;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.apleax.ALogin.Enum.AccountType;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.POJO.AccountIndexCache;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.Service.Account.AccountLoginStateService;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UNV-05 修复：GameProfile 的 last_login_ip 写入以服务端解析 IP 为准，
 * 自报 playerIp 仅在服务端解析不可用时经 {@link xyz.apleax.ALogin.Util.ClientIp#ipLiteralOrNull(String)}
 * 严格字面量校验后兜底；两者都不可用则放弃写入。uuid 分支不写。
 * <p>
 * 登录 IP 写 account_login_state（不再失效 AccountCache）；皮肤属性从皮肤域按 mcUuid 取。
 * 用真实 Sa-Token（mock context）走公开方法 {@link GameProfileServiceImpl#GameProfile(String, String, String, String)}。
 */
class GameProfileServiceImplTest {
    private static final String ACCOUNT = "10000001";
    private static final String UUID_ACCOUNT = "7026783d-c75e-3b2f-aa1b-30a8ba84c250";
    private static final UUID MC_UUID = UUID.fromString(UUID_ACCOUNT);
    private static final GameProfile.Property TEXTURE =
            new GameProfile.Property("textures", "skin-value", "skin-signature");

    private final List<String> ipUpdates = new ArrayList<>();
    private final List<UUID> skinPropertyRequests = new ArrayList<>();
    private LoadingCache<String, AccountPO> accountCache;
    private LoadingCache<AccountIndexCache, String> accountIndexCache;
    private GameProfileServiceImpl service;
    private String token;

    /**
     * 纯单元测试没有 Mapper 扫描，lambda 列名解析需要手动登记表信息（同 AvatarServiceImplTest）
     */
    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), AccountPO.class);
    }

    @BeforeEach
    void setUp() {
        SaTokenContextMockUtil.setMockContext();
        StpUtil.login(ACCOUNT);
        token = StpUtil.getTokenValue();
        accountCache = Caffeine.newBuilder().maximumSize(16).build(key -> ACCOUNT.equals(key) ? cachedAccount() : null);
        accountIndexCache = Caffeine.newBuilder().maximumSize(16)
                .build(index -> index.index() == AccountType.UUID && UUID_ACCOUNT.equals(index.value()) ? ACCOUNT : null);
        AccountLoginStateService loginStateService = new AccountLoginStateService(null) {
            @Override
            public boolean updateLastLoginIp(String account, String ip) {
                ipUpdates.add(ip);
                return true;
            }
        };
        SkinPropertiesService skinPropertiesService = new SkinPropertiesService(null) {
            @Override
            public List<GameProfile.Property> get(UUID mcUuid) {
                skinPropertyRequests.add(mcUuid);
                return List.of(TEXTURE);
            }
        };
        service = new GameProfileServiceImpl(accountCache, accountIndexCache, loginStateService, skinPropertiesService);
    }

    @AfterEach
    void tearDown() {
        SaTokenContextMockUtil.clearContext();
    }

    @Test
    void writesResolvedIpWhenValidAndKeepsAccountCache() {
        AccountPO before = accountCache.get(ACCOUNT);
        GameProfile profile = service.GameProfile(token, "", "9.9.9.9", "1.2.3.4");

        assertEquals(MC_UUID, profile.id());
        assertEquals("tester", profile.name());
        assertEquals(List.of(TEXTURE), profile.properties(), "皮肤属性应来自 skin.properties 缓存");
        assertEquals(List.of(MC_UUID), skinPropertyRequests, "应按账号的 mcUuid 取皮肤属性");
        assertEquals(1, ipUpdates.size(), "服务端解析可用时必须落库且只写一次");
        assertEquals("1.2.3.4", ipUpdates.get(0), "必须写服务端解析 IP，忽略自报值");
        assertSame(before, accountCache.get(ACCOUNT), "只写 account_login_state，不得失效整行 AccountCache");
        assertNotNull(accountCache.getIfPresent(ACCOUNT));
    }

    @Test
    void fallsBackToReportedIpWhenResolvedUnavailable() {
        // 服务端解析为 null：自报合法 IP 兜底
        GameProfile first = service.GameProfile(token, "", "1.2.3.4", null);
        assertEquals(MC_UUID, first.id());
        assertEquals(1, ipUpdates.size());
        assertEquals("1.2.3.4", ipUpdates.get(0));

        // 服务端解析为 hostname（非 IP 字面量）：同样回落到自报合法 IP
        GameProfile second = service.GameProfile(token, "", "5.6.7.8", "evil.example.com");
        assertEquals(MC_UUID, second.id());
        assertEquals(2, ipUpdates.size());
        assertEquals("5.6.7.8", ipUpdates.get(1));
    }

    @Test
    void rejectsReportedHostname() {
        GameProfile profile = service.GameProfile(token, "", "mc.example.com", null);

        assertEquals(MC_UUID, profile.id());
        assertTrue(ipUpdates.isEmpty(), "hostname 自报值不得落库");
        assertNotNull(accountCache.getIfPresent(ACCOUNT), "未写入时不得失效 AccountCache");
    }

    @Test
    void rejectsReportedWithInternalWhitespace() {
        GameProfile profile = service.GameProfile(token, "", "1.2.3.4 25565", null);

        assertEquals(MC_UUID, profile.id());
        assertTrue(ipUpdates.isEmpty(), "含内部空白的自报值不得落库");
    }

    @Test
    void rejectsWhitespaceOnlyReportedIp() {
        GameProfile profile = service.GameProfile(token, "", "   ", null);

        assertEquals(MC_UUID, profile.id());
        assertTrue(ipUpdates.isEmpty(), "空白自报值不得落库");
    }

    @Test
    void rejectsOverlongReportedIp() {
        GameProfile profile = service.GameProfile(token, "", "1".repeat(46), null);

        assertEquals(MC_UUID, profile.id());
        assertTrue(ipUpdates.isEmpty(), "超长自报值不得落库");
    }

    @Test
    void writesNothingWhenBothUnavailable() {
        // 两者都为 null
        service.GameProfile(token, "", null, null);
        // 服务端解析为 hostname、自报为空白
        service.GameProfile(token, "", "   ", "evil.example.com");

        assertTrue(ipUpdates.isEmpty(), "两者都不可用时不落库");
        assertNotNull(accountCache.getIfPresent(ACCOUNT), "未写入时不得失效 AccountCache");
    }

    @Test
    void uuidBranchNeverWritesLastLoginIpButStillReturnsSkinProperties() {
        GameProfile profile = service.GameProfile("", UUID_ACCOUNT, "1.2.3.4", "5.6.7.8");

        assertEquals(MC_UUID, profile.id());
        assertEquals("tester", profile.name());
        assertEquals(List.of(TEXTURE), profile.properties());
        assertTrue(ipUpdates.isEmpty(), "uuid 分支无会话凭证，不得写登录 IP");
        assertTrue(accountCache.getIfPresent(ACCOUNT) != null);
    }

    private static AccountPO cachedAccount() {
        AccountPO po = new AccountPO();
        po.setAccount(ACCOUNT);
        po.setMcUuid(MC_UUID);
        po.setNickName("tester");
        return po;
    }
}
