package xyz.apleax.ALogin.Service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.LoginThrottlePO;
import xyz.apleax.ALogin.PO.SkinLibraryPO;
import xyz.apleax.ALogin.PO.SkinPO;
import xyz.apleax.ALogin.POJO.GameProfile;
import xyz.apleax.ALogin.SQL.Mapper.AccountLoginStateMapper;
import xyz.apleax.ALogin.SQL.Mapper.AccountMapper;
import xyz.apleax.ALogin.SQL.Mapper.LoginThrottleMapper;
import xyz.apleax.ALogin.SQL.Mapper.SkinLibraryMapper;
import xyz.apleax.ALogin.SQL.Mapper.SkinMapper;
import xyz.apleax.ALogin.SQL.Migrate.DatabaseDialect;
import xyz.apleax.ALogin.SQL.Migrate.SqlScriptSplitter;
import xyz.apleax.ALogin.SQL.Service.Impl.IAccountLoginStateServiceImpl;
import xyz.apleax.ALogin.SQL.Service.Impl.ILoginThrottleServiceImpl;
import xyz.apleax.ALogin.SQL.Service.Impl.ISkinLibraryServiceImpl;
import xyz.apleax.ALogin.SQL.Service.Impl.ISkinServiceImpl;
import xyz.apleax.ALogin.Service.Account.AccountLoginStateService;
import xyz.apleax.ALogin.Service.User.SkinPersistenceService;
import xyz.apleax.ALogin.Service.User.SkinPropertiesService;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实数据库（SQLite 默认运行；MySQL / SQL Server 通过环境变量门控）上的应用读写回归：
 * 账号登录态、皮肤属性持久化与缓存失效、登录限流 SQL 的方言兼容。
 * <p>
 * MySQL / SQL Server 的环境变量只能指向可丢弃的专用临时测试库（库名必须以 {@code alogin_rw_it_} 开头），
 * 测试开始会先删除并重建该库中的 ALogin 业务表。
 */
class RealDialectReadWriteTest {
    @TempDir
    Path tempDir;

    @Test
    void sqliteReadWriteWorks() {
        String url = "jdbc:sqlite:" + tempDir.resolve("alogin_rw_it_sqlite.db");
        DataSource ds = new UnpooledDataSource("org.sqlite.JDBC", url, "", "");
        runReadWrite(ds, DatabaseDialect.SQLITE);
    }

    @Test
    void mysqlReadWriteWorks() {
        String url = System.getenv("ALOGIN_RW_MYSQL_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "未设置 ALOGIN_RW_MYSQL_URL，跳过 MySQL 实测");
        assertDisposableDatabase(DatabaseDialect.MYSQL, url);
        DataSource ds = new UnpooledDataSource("com.mysql.cj.jdbc.Driver", url,
                System.getenv("ALOGIN_RW_MYSQL_USER"), System.getenv("ALOGIN_RW_MYSQL_PASSWORD"));
        runReadWrite(ds, DatabaseDialect.MYSQL);
    }

    @Test
    void sqlserverReadWriteWorks() {
        String url = System.getenv("ALOGIN_RW_MSSQL_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "未设置 ALOGIN_RW_MSSQL_URL，跳过 SQL Server 实测");
        assertDisposableDatabase(DatabaseDialect.SQLSERVER, url);
        DataSource ds = new UnpooledDataSource("com.microsoft.sqlserver.jdbc.SQLServerDriver", url,
                System.getenv("ALOGIN_RW_MSSQL_USER"), System.getenv("ALOGIN_RW_MSSQL_PASSWORD"));
        runReadWrite(ds, DatabaseDialect.SQLSERVER);
    }

    /**
     * 防止环境变量误指生产/共享库：只有库名以 alogin_rw_it_ 开头的专用临时库才允许清表
     */
    private static void assertDisposableDatabase(DatabaseDialect dialect, String url) {
        String name;
        if (dialect == DatabaseDialect.MYSQL) {
            // 只取 authority 之后的第一个路径段；查询参数里可能含 '/'（如 serverTimezone=Asia/Shanghai）
            int scheme = url.indexOf("://");
            int slash = scheme < 0 ? -1 : url.indexOf('/', scheme + 3);
            int query = slash < 0 ? -1 : url.indexOf('?', slash + 1);
            name = slash < 0 ? "" : url.substring(slash + 1, query < 0 ? url.length() : query);
        } else if (dialect == DatabaseDialect.SQLSERVER) {
            int start = url.indexOf("databaseName=");
            if (start < 0) start = url.indexOf("database=");
            if (start < 0) {
                name = "";
            } else {
                start = url.indexOf('=', start) + 1;
                int end = url.indexOf(';', start);
                name = url.substring(start, end < 0 ? url.length() : end);
            }
        } else {
            String path = url.substring("jdbc:sqlite:".length());
            int sep = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
            name = sep < 0 ? path : path.substring(sep + 1);
        }
        if (!name.startsWith("alogin_rw_it_")) {
            throw new IllegalStateException("真实读写测试只能指向库名以 alogin_rw_it_ 开头的专用临时库，当前库名: " + name);
        }
    }

    private void runReadWrite(DataSource ds, DatabaseDialect dialect) {
        try {
            executeLatestSchema(ds, dialect);
            MybatisConfiguration configuration = new MybatisConfiguration();
            GlobalConfigUtils.setGlobalConfig(configuration,
                    new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()));
            configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(), ds));
            for (Class<?> po : List.of(AccountPO.class, AccountLoginStatePO.class, SkinPO.class,
                    SkinLibraryPO.class, LoginThrottlePO.class)) {
                TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "test"), po);
            }
            configuration.addMapper(AccountMapper.class);
            configuration.addMapper(AccountLoginStateMapper.class);
            configuration.addMapper(SkinMapper.class);
            configuration.addMapper(SkinLibraryMapper.class);
            configuration.addMapper(LoginThrottleMapper.class);
            SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(configuration);

            try (SqlSession session = factory.openSession(true)) {
                AccountMapper accountMapper = session.getMapper(AccountMapper.class);
                AccountLoginStateMapper loginStateMapper = session.getMapper(AccountLoginStateMapper.class);
                SkinMapper skinMapper = session.getMapper(SkinMapper.class);
                SkinLibraryMapper libraryMapper = session.getMapper(SkinLibraryMapper.class);
                LoginThrottleMapper throttleMapper = session.getMapper(LoginThrottleMapper.class);

                // 两条可空唯一列全为 NULL 的账号：验证 SQL Server 过滤唯一索引/各库建表可用
                UUID uuidA = UUID.randomUUID();
                UUID uuidB = UUID.randomUUID();
                AccountPO a = account(1L, "10000001", "a@dialect.test", uuidA);
                AccountPO b = account(2L, "10000002", "b@dialect.test", uuidB);
                assertEquals(1, accountMapper.insert(a));
                assertEquals(1, accountMapper.insert(b));

                IAccountLoginStateServiceImpl loginStateImpl = new IAccountLoginStateServiceImpl();
                loginStateImpl.setBaseMapper(loginStateMapper);
                AccountLoginStateService loginState = new AccountLoginStateService(loginStateImpl);

                assertNull(loginState.getLastLoginIp("10000001"));
                assertTrue(loginState.recordLogin("10000001", "203.0.113.10", 1111L));
                assertEquals("203.0.113.10", loginState.getLastLoginIp("10000001"));
                assertTrue(loginState.recordLoginWithoutIp("10000001", 2222L));
                AccountLoginStatePO afterTimeOnly = loginStateMapper.selectById("10000001");
                assertEquals("203.0.113.10", afterTimeOnly.getLastLoginIp());
                assertEquals(2222L, afterTimeOnly.getLastLoginTime());
                assertTrue(loginState.updateLastLoginIp("10000001", "203.0.113.11"));
                AccountLoginStatePO afterIpOnly = loginStateMapper.selectById("10000001");
                assertEquals("203.0.113.11", afterIpOnly.getLastLoginIp());
                assertEquals(2222L, afterIpOnly.getLastLoginTime(), "非登录动作不得改 last_login_time");
                assertTrue(loginState.recordLoginWithoutIp("10000002", 3333L));
                AccountLoginStatePO bState = loginStateMapper.selectById("10000002");
                assertNotNull(bState);
                assertNull(bState.getLastLoginIp());
                assertEquals(3333L, bState.getLastLoginTime());

                ISkinServiceImpl skinService = new ISkinServiceImpl();
                skinService.setBaseMapper(skinMapper);
                ISkinLibraryServiceImpl libraryService = new ISkinLibraryServiceImpl();
                libraryService.setBaseMapper(libraryMapper);
                SkinPersistenceService persistence = new SkinPersistenceService(skinService, libraryService);
                SkinPropertiesService propertiesService = new SkinPropertiesService(skinService);

                GameProfile.Property tex1 = new GameProfile.Property("textures", "V".repeat(408), "S".repeat(684));
                GameProfile.Property tex2 = new GameProfile.Property("textures", "V2".repeat(204), "S2".repeat(342));
                GameProfile.Property tex3 = new GameProfile.Property("textures", "value-3", "signature-3");
                UUID skinUuid1 = UUID.randomUUID();
                long libraryId = persistence.addLibraryItem("10000001", uuidA, skinUuid1, "a".repeat(64),
                        "CLASSIC", new byte[]{1, 2, 3}, new byte[]{9, 8}, List.of(tex1), true);
                assertTrue(libraryId > 0);
                SkinPO skin = skinMapper.selectOne(new LambdaQueryWrapper<SkinPO>().eq(SkinPO::getMcUuid, uuidA));
                assertNotNull(skin);
                assertEquals(skinUuid1, skin.getSkinUuid());
                assertArrayEquals(new byte[]{9, 8}, skin.getAvatar());
                assertEquals(tex1, skin.getProperties().getFirst());
                assertEquals(List.of(tex1), propertiesService.get(uuidA));

                // 换肤：properties 重写、avatar 置空，缓存失效后必须读到新值
                UUID skinUuid2 = UUID.randomUUID();
                persistence.writeSkin(uuidA, skinUuid2, new byte[]{4, 5}, null, List.of(tex2));
                propertiesService.invalidate(uuidA);
                SkinPO switched = skinMapper.selectById(skin.getId());
                assertEquals(skinUuid2, switched.getSkinUuid());
                assertArrayEquals(new byte[]{4, 5}, switched.getSkinImg());
                assertNull(switched.getAvatar(), "avatar 显式置空必须真正落 NULL");
                assertEquals(tex2, switched.getProperties().getFirst());
                assertEquals(List.of(tex2), propertiesService.get(uuidA));

                // 只收藏不应用：不改变当前生效皮肤
                persistence.addLibraryItem("10000001", uuidA, UUID.randomUUID(), "b".repeat(64),
                        "SLIM", new byte[]{6}, null, List.of(tex3), false);
                assertEquals(tex2, skinMapper.selectById(skin.getId()).getProperties().getFirst());
                assertEquals(2, libraryMapper.selectCount(new LambdaQueryWrapper<SkinLibraryPO>()
                        .eq(SkinLibraryPO::getAccount, "10000001")));

                long now = 1_760_000_000_000L;
                assertEquals(1, throttleMapper.insertFirstFailure("10000001", now, "203.0.113.10"));
                assertEquals(1, throttleMapper.incrementWindowFailure("10000001", now + 1000, 1_800_000L));
                assertEquals(1, throttleMapper.markChallengeRequired("10000001", now + 2000));
                LoginThrottlePO throttle = throttleMapper.selectById("10000001");
                assertTrue(throttle.getChallengeRequired());
                assertEquals(2, throttle.getFailCount());
            }

            // 旧 account 表的 properties/last_login_ip 不应被新写路径改动
            try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(
                         "SELECT properties, last_login_ip FROM account WHERE account = '10000001'")) {
                assertTrue(rs.next());
                assertNull(rs.getString(1));
                assertNull(rs.getString(2));
            }
        } catch (Exception e) {
            throw new AssertionError(dialect + " 真实数据库读写回归失败: " + e.getMessage(), e);
        }
    }

    private static AccountPO account(long id, String account, String email, UUID mcUuid) {
        AccountPO po = new AccountPO();
        po.setId(id);
        po.setAccount(account);
        po.setEmail(email);
        po.setNickName("nick" + id);
        po.setPassword("hash");
        po.setSalt("salt");
        po.setAlgorithm("ARGON2");
        po.setRegistrationTime(1_700_000_000L);
        po.setMcUuid(mcUuid);
        return po;
    }

    private static void executeLatestSchema(DataSource ds, DatabaseDialect dialect) throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("app/src/main/resources/SQL"))) {
            root = root.getParent();
        }
        assertNotNull(root, "找不到仓库根目录（app/src/main/resources/SQL）");
        Path dir = root.resolve("app/src/main/resources/SQL").resolve(dialect.key());
        List<Path> files;
        try (var stream = Files.list(dir)) {
            files = stream.filter(p -> p.toString().endsWith(".sql")).sorted().toList();
        }
        assertTrue(files.size() >= 11, "最新结构脚本应至少 11 个");
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            // 测试库必须是可丢弃的专用临时库：先清掉上一次运行留下的同名表，保证从空库开始
            for (String table : List.of("two_factor_enrollment", "account_two_factor",
                    "playtime_session", "player_playtime", "account_login_state",
                    "skin_library", "skin", "user_config", "login_throttle", "data_version", "account")) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
            for (Path file : files) {
                String script = Files.readString(file, StandardCharsets.UTF_8);
                for (String sql : SqlScriptSplitter.split(script)) {
                    statement.execute(sql);
                }
            }
        }
    }
}
