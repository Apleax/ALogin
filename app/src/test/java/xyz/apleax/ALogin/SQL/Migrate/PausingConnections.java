package xyz.apleax.ALogin.SQL.Migrate;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 并发取证/回归用的真实连接代理：命中指定 SQL 的第一条 {@link Statement#execute(String)} 时先放行
 * {@code reachedDdl} 再阻塞等待 {@code resume}，用于把“第一实例已持锁、建表前暂停”这一真实交错固定下来；
 * 其余调用全部透传（不改变事务/锁行为）。超时未放行则抛 SQLException，避免用例失败时挂死线程。
 */
final class PausingConnections {
    private PausingConnections() {
    }

    static Connection pauseOnceOn(Connection delegate, Predicate<String> sqlToPause,
                                  CountDownLatch reachedDdl, CountDownLatch resume) {
        ClassLoader loader = Connection.class.getClassLoader();
        return (Connection) Proxy.newProxyInstance(loader, new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            String name = method.getName();
            if (name.equals("equals")) return proxy == args[0];
            if (name.equals("hashCode")) return System.identityHashCode(proxy);
            if (name.equals("toString")) return "PausingConnection[" + delegate + "]";
            Object result = invoke(delegate, method, args);
            if (result instanceof Statement statement && name.equals("createStatement")) {
                return pauseStatement(statement, sqlToPause, reachedDdl, resume);
            }
            return result;
        });
    }

    private static Statement pauseStatement(Statement delegate, Predicate<String> sqlToPause,
                                            CountDownLatch reachedDdl, CountDownLatch resume) {
        ClassLoader loader = Statement.class.getClassLoader();
        return (Statement) Proxy.newProxyInstance(loader, new Class<?>[]{Statement.class}, (proxy, method, args) -> {
            String name = method.getName();
            if (name.equals("equals")) return proxy == args[0];
            if (name.equals("hashCode")) return System.identityHashCode(proxy);
            if (name.equals("toString")) return "PausingStatement[" + delegate + "]";
            if (name.equals("execute") && args != null && args.length >= 1 && args[0] instanceof String sql
                    && sqlToPause.test(sql) && reachedDdl.getCount() > 0) {
                reachedDdl.countDown();
                if (!resume.await(30, TimeUnit.SECONDS)) {
                    throw new SQLException("测试等待 resume 放行超时（30s）");
                }
            }
            return invoke(delegate, method, args);
        });
    }

    /**
     * 只返回同一个已包装连接的测试 DataSource（bootstrap 只 getConnection 一次并在结束时 close）。
     */
    static DataSource dataSourceOf(Connection connection) {
        ClassLoader loader = DataSource.class.getClassLoader();
        return (DataSource) Proxy.newProxyInstance(loader, new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
            if (method.getName().equals("getConnection")) return connection;
            if (method.getName().equals("equals")) return proxy == args[0];
            if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
            if (method.getName().equals("toString")) return "SingleConnectionDataSource[" + connection + "]";
            return null;
        });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
