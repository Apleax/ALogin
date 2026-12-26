package xyz.apleax.ALogin.Service.Account;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import xyz.apleax.ALogin.PO.AccountPO;
import xyz.apleax.ALogin.PO.AccountLoginStatePO;
import xyz.apleax.ALogin.SQL.Service.IAccountService;
import xyz.apleax.ALogin.SQL.Service.IAccountLoginStateService;

import java.io.Serializable;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 单测共享夹具：真实 H2（MySQL 模式）+ MyBatis-Plus 的 {@code account} 表，
 * 并把 {@link IAccountService} 用动态代理适配到真实 Mapper（只实现单测用到的几个方法）。
 * <p>
 * 每个实例独立库名，互不干扰；{@link #accountService(AtomicInteger)} 可注入"DB 访问计数器"，
 * 用于断言"Argon2 之前没有访问数据库"（红队 A#9）。
 *
 * @author Apleax
 */
final class TestAccountDb implements AutoCloseable {
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String DDL = """
            CREATE TABLE account (
                id BIGINT NOT NULL PRIMARY KEY,
                account VARCHAR(8) NOT NULL,
                email VARCHAR(255) NOT NULL,
                nick_name VARCHAR(32) NOT NULL,
                password VARCHAR(255) NOT NULL,
                salt VARCHAR(32) NOT NULL,
                algorithm VARCHAR(15) NOT NULL,
                pepper_version INT,
                avatar VARCHAR(255),
                mc_uuid VARCHAR(38) NOT NULL,
                premium_uuid VARCHAR(36),
                premium_name VARCHAR(32),
                bedrock_xuid VARCHAR(32),
                bedrock_name VARCHAR(32),
                properties VARCHAR(2000),
                qq_account INT,
                registration_time BIGINT NOT NULL,
                bind_qq_account_time BIGINT,
                last_login_ip VARCHAR(100),
                last_change_nick_name_time BIGINT,
                previous_name VARCHAR(32)
            )
            """;
    private static final String LOGIN_STATE_DDL = """
            CREATE TABLE account_login_state (
                account VARCHAR(8) NOT NULL PRIMARY KEY,
                last_login_ip VARCHAR(100),
                last_login_time BIGINT,
                updated_at BIGINT NOT NULL
            )
            """;

    interface AccountMapper extends BaseMapper<AccountPO> {
    }

    interface AccountLoginStateMapper extends BaseMapper<AccountLoginStatePO> {
    }

    private final SqlSessionFactory factory;
    private final List<SqlSession> sessions = Collections.synchronizedList(new ArrayList<>());

    TestAccountDb() {
        this("alogin_pepper_" + SEQ.incrementAndGet());
    }

    TestAccountDb(String name) {
        String url = "jdbc:h2:mem:" + name + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";
        MybatisConfiguration configuration = new MybatisConfiguration();
        GlobalConfigUtils.setGlobalConfig(configuration,
                new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()));
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(),
                new UnpooledDataSource("org.h2.Driver", url, "sa", "")));
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "test"), AccountPO.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "test"), AccountLoginStatePO.class);
        configuration.addMapper(AccountMapper.class);
        configuration.addMapper(AccountLoginStateMapper.class);
        this.factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        try (SqlSession session = factory.openSession(true)) {
            session.getConnection().createStatement().execute(DDL);
            session.getConnection().createStatement().execute(LOGIN_STATE_DDL);
        } catch (SQLException e) {
            throw new IllegalStateException("建表失败", e);
        }
    }

    private SqlSession session() {
        SqlSession session = factory.openSession(true);
        sessions.add(session);
        return session;
    }

    AccountMapper mapper() {
        return session().getMapper(AccountMapper.class);
    }

    AccountLoginStateMapper loginStateMapper() {
        return session().getMapper(AccountLoginStateMapper.class);
    }

    void exec(String sql) {
        try {
            session().getConnection().createStatement().execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行 SQL 失败: " + sql, e);
        }
    }

    AccountPO selectByAccount(String account) {
        return mapper().selectOne(new LambdaQueryWrapper<AccountPO>().eq(AccountPO::getAccount, account));
    }

    AccountPO selectByEmail(String email) {
        return mapper().selectOne(new LambdaQueryWrapper<AccountPO>().eq(AccountPO::getEmail, email));
    }

    long accountCount() {
        return mapper().selectCount(new LambdaQueryWrapper<AccountPO>());
    }

    AccountLoginStatePO selectLoginState(String account) {
        return loginStateMapper().selectById(account);
    }

    void insertLoginState(String account, String lastLoginIp, Long lastLoginTime) {
        AccountLoginStatePO state = new AccountLoginStatePO();
        state.setAccount(account);
        state.setLastLoginIp(lastLoginIp);
        state.setLastLoginTime(lastLoginTime);
        state.setUpdatedAt(System.currentTimeMillis());
        assertEquals(1, loginStateMapper().insert(state));
    }

    /**
     * 读取旧 account 表中的 last_login_ip 原值（新代码不应再写该列）
     */
    String selectLegacyLastLoginIp(String account) {
        try (java.sql.PreparedStatement ps = session().getConnection()
                .prepareStatement("SELECT last_login_ip FROM account WHERE account = ?")) {
            ps.setString(1, account);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询旧 last_login_ip 失败", e);
        }
    }

    /**
     * 把账号表包装成 {@link IAccountService}（只实现单测需要的读取/写入路径）。
     *
     * @param dbAccesses 可选的 DB 访问计数器（每次真实 SQL 前 +1）；可传 null
     */
    IAccountService accountService(AtomicInteger dbAccesses) {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if ("update".equals(name)) {
                touch(dbAccesses);
                int rows = mapper().update(args.length == 2 ? (AccountPO) args[0] : null,
                        castWrapper(args[args.length - 1]));
                // IService#update(Wrapper) 返回 boolean（rows>0），update(entity, Wrapper) 返回 int
                return method.getReturnType() == boolean.class ? rows > 0 : rows;
            }
            if ("save".equals(name)) {
                touch(dbAccesses);
                return mapper().insert((AccountPO) args[0]) > 0;
            }
            if ("exists".equals(name)) {
                touch(dbAccesses);
                return mapper().selectCount(castWrapper(args[0])) > 0;
            }
            if ("getOne".equals(name)) {
                touch(dbAccesses);
                return mapper().selectOne(castWrapper(args[0]));
            }
            if ("count".equals(name)) {
                touch(dbAccesses);
                return mapper().selectCount(castWrapper(args[0]));
            }
            if ("getBaseMapper".equals(name)) return mapper();
            if ("toString".equals(name)) return "TestAccountService";
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("equals".equals(name)) return proxy == args[0];
            throw new UnsupportedOperationException("测试夹具未实现: " + name);
        };
        return (IAccountService) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{IAccountService.class}, handler);
    }

    /**
     * 把登录态表包装成 {@link IAccountLoginStateService}（只实现单测需要的读写路径）。
     */
    IAccountLoginStateService loginStateService() {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            switch (name) {
                case "update": {
                    int rows = loginStateMapper().update(args.length == 2 ? (AccountLoginStatePO) args[0] : null,
                            castWrapper(args[args.length - 1]));
                    return method.getReturnType() == boolean.class ? rows > 0 : rows;
                }
                case "save":
                    return loginStateMapper().insert((AccountLoginStatePO) args[0]) > 0;
                case "getOne":
                    return loginStateMapper().selectOne(castWrapper(args[0]));
                case "getById":
                    return loginStateMapper().selectById((Serializable) args[0]);
                case "getBaseMapper":
                    return loginStateMapper();
                case "toString":
                    return "TestAccountLoginStateService";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    throw new UnsupportedOperationException("测试夹具未实现: " + name);
            }
        };
        return (IAccountLoginStateService) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{IAccountLoginStateService.class}, handler);
    }

    private static void touch(AtomicInteger dbAccesses) {
        if (dbAccesses != null) dbAccesses.incrementAndGet();
    }

    @SuppressWarnings("unchecked")
    private static <T> Wrapper<T> castWrapper(Object wrapper) {
        return (Wrapper<T>) wrapper;
    }

    @Override
    public void close() {
        synchronized (sessions) {
            for (SqlSession session : sessions) {
                try {
                    session.close();
                } catch (RuntimeException ignored) {
                    // 关闭失败不影响用例结论
                }
            }
            sessions.clear();
        }
    }
}
