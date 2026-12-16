package xyz.apleax.ALogin.Service.User;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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
import xyz.apleax.ALogin.SQL.Service.IAccountService;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UNV-05 修复：GameProfile 的 last_login_ip 写入以服务端解析 IP 为准，
 * 自报 playerIp 仅在服务端解析不可用时经 {@link xyz.apleax.ALogin.Util.ClientIp#ipLiteralOrNull(String)}
 * 严格字面量校验后兜底；两者都不可用则放弃写入。uuid 分支不写。
 * <p>
 * 用真实 Sa-Token（mock context）走公开方法 {@link GameProfileServiceImpl#GameProfile(String, String, String, String)}，
 * DB 写入用 Proxy 假 {@link IAccountService} 捕获 update 的 set 值（无真实库），
 * 缓存用真 Caffeine 验证 invalidate 语义。
 */
class GameProfileServiceImplTest {
    private static final String ACCOUNT = "10000001";
    private static final String UUID_ACCOUNT = "7026783d-c75e-3b2f-aa1b-30a8ba84c250";
    private static final UUID MC_UUID = UUID.fromString(UUID_ACCOUNT);

    private final List<UpdateCapture> updates = new ArrayList<>();
    private LoadingCache<String, AccountPO> accountCache;
    private LoadingCache<AccountIndexCache, String> accountIndexCache;
    private GameProfileServiceImpl service;
    private String token;

    private record UpdateCapture(String value) {
    }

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
        service = new GameProfileServiceImpl(fakeAccountService(), accountCache, accountIndexCache);
    }

    @AfterEach
    void tearDown() {
        SaTokenContextMockUtil.clearContext();
    }

    @Test
    void writesResolvedIpWhenValid() {
        GameProfile profile = service.GameProfile(token, "", "9.9.9.9", "1.2.3.4");

        assertEquals(MC_UUID, profile.id());
        assertEquals("tester", profile.name());
        assertEquals(1, updates.size(), "服务端解析可用时必须落库且只写一次");
        assertEquals("1.2.3.4", updates.get(0).value(), "必须写服务端解析 IP，忽略自报值");
        assertNull(accountCache.getIfPresent(ACCOUNT), "写入后必须失效 AccountCache");
    }

    @Test
    void fallsBackToReportedIpWhenResolvedUnavailable() {
        // 服务端解析为 null：自报合法 IP 兜底
        GameProfile first = service.GameProfile(token, "", "1.2.3.4", null);
        assertEquals(MC_UUID, first.id());
        assertEquals(1, updates.size());
        assertEquals("1.2.3.4", updates.get(0).value());

        // 服务端解析为 hostname（非 IP 字面量）：同样回落到自报合法 IP
        GameProfile second = service.GameProfile(token, "", "5.6.7.8", "evil.example.com");
        assertEquals(MC_UUID, second.id());
        assertEquals(2, updates.size());
        assertEquals("5.6.7.8", updates.get(1).value());
    }

    @Test
    void rejectsReportedHostname() {
        GameProfile profile = service.GameProfile(token, "", "mc.example.com", null);

        assertEquals(MC_UUID, profile.id());
        assertTrue(updates.isEmpty(), "hostname 自报值不得落库");
        assertNotNull(accountCache.getIfPresent(ACCOUNT), "未写入时不得失效 AccountCache");
    }

    @Test
    void rejectsReportedWithInternalWhitespace() {
        GameProfile profile = service.GameProfile(token, "", "1.2.3.4 25565", null);

        assertEquals(MC_UUID, profile.id());
        assertTrue(updates.isEmpty(), "含内部空白的自报值不得落库");
    }

    @Test
    void rejectsWhitespaceOnlyReportedIp() {
        GameProfile profile = service.GameProfile(token, "", "   ", null);

        assertEquals(MC_UUID, profile.id());
        assertTrue(updates.isEmpty(), "空白自报值不得落库");
    }

    @Test
    void rejectsOverlongReportedIp() {
        GameProfile profile = service.GameProfile(token, "", "1".repeat(46), null);

        assertEquals(MC_UUID, profile.id());
        assertTrue(updates.isEmpty(), "超长自报值不得落库");
    }

    @Test
    void writesNothingWhenBothUnavailable() {
        // 两者都为 null
        service.GameProfile(token, "", null, null);
        // 服务端解析为 hostname、自报为空白
        service.GameProfile(token, "", "   ", "evil.example.com");

        assertTrue(updates.isEmpty(), "两者都不可用时不落库");
        assertNotNull(accountCache.getIfPresent(ACCOUNT), "未写入时不得失效 AccountCache");
    }

    @Test
    void uuidBranchNeverWritesLastLoginIp() {
        GameProfile profile = service.GameProfile("", UUID_ACCOUNT, "1.2.3.4", "5.6.7.8");

        assertEquals(MC_UUID, profile.id());
        assertEquals("tester", profile.name());
        assertTrue(updates.isEmpty(), "uuid 分支无会话凭证，不得写 last_login_ip");
        assertNotNull(accountCache.getIfPresent(ACCOUNT));
    }

    private IAccountService fakeAccountService() {
        return (IAccountService) Proxy.newProxyInstance(
                IAccountService.class.getClassLoader(),
                new Class<?>[]{IAccountService.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("update".equals(name)) {
                        LambdaUpdateWrapper<?> wrapper = (LambdaUpdateWrapper<?>) args[0];
                        Map<String, Object> pairs = wrapper.getParamNameValuePairs();
                        assertEquals(1, pairs.size(), "updateLastLoginIp 只应 set last_login_ip 一列");
                        // MP 3.5.17 在 set() 时以占位键（MPGENVAL1）存值，列名于执行期解析，这里只取唯一值
                        Object value = pairs.values().iterator().next();
                        updates.add(new UpdateCapture(value == null ? null : String.valueOf(value)));
                        return true;
                    }
                    if ("toString".equals(name)) return "FakeAccountService";
                    if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                    if ("equals".equals(name)) return proxy == args[0];
                    throw new UnsupportedOperationException("测试夹具未实现: " + name);
                });
    }

    private static AccountPO cachedAccount() {
        AccountPO po = new AccountPO();
        po.setAccount(ACCOUNT);
        po.setMcUuid(MC_UUID);
        po.setNickName("tester");
        po.setLastLoginIp("10.0.0.1");
        return po;
    }
}
