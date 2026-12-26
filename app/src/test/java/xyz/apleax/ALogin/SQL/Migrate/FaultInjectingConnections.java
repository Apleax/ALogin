package xyz.apleax.ALogin.SQL.Migrate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.Predicate;

/**
 * 故障注入连接：真实 JDBC 连接外包一层动态代理，只拦截 {@link Statement} 上带 SQL 文本的
 * {@code execute*} 调用；命中原语时抛带指定错误码/消息的 {@link SQLException}，其余调用（含 PreparedStatement 读写、
 * autoCommit/commit/rollback、锁的获取/释放）全部透传给真实驱动。
 * <p>
 * 用途：本地测试以 root/sa 运行，无法自然触发"无 DDL 权限"；也不同方言地制造脚本第 2 条语句失败（SQLite 可用真实索引重名，
 * SQL Server 索引名按表作用域、MySQL 脚本为单语句）。故障注入只替换驱动调用，事务回滚、autoCommit 恢复、锁释放仍由真实数据库结算。
 */
final class FaultInjectingConnections {
    private FaultInjectingConnections() {
    }

    static Connection alwaysFailOn(Connection delegate, Predicate<String> sqlToFail, int errorCode, String message) {
        ClassLoader loader = Connection.class.getClassLoader();
        return (Connection) Proxy.newProxyInstance(loader, new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            String name = method.getName();
            if (name.equals("equals")) return proxy == args[0];
            if (name.equals("hashCode")) return System.identityHashCode(proxy);
            if (name.equals("toString")) return "FaultInjectingConnection[" + delegate + "]";
            Object result = invoke(delegate, method, args);
            if (result instanceof Statement statement && name.equals("createStatement")) {
                return wrapStatement(statement, sqlToFail, errorCode, message);
            }
            return result;
        });
    }

    private static Statement wrapStatement(Statement delegate, Predicate<String> sqlToFail, int errorCode, String message) {
        ClassLoader loader = Statement.class.getClassLoader();
        return (Statement) Proxy.newProxyInstance(loader, new Class<?>[]{Statement.class}, (proxy, method, args) -> {
            String name = method.getName();
            if ((name.equals("execute") || name.equals("executeUpdate") || name.equals("executeLargeUpdate")
                    || name.equals("executeQuery") || name.equals("addBatch"))
                    && args != null && args.length >= 1 && args[0] instanceof String sql && sqlToFail.test(sql)) {
                throw new SQLException(message, "HY000", errorCode);
            }
            if (name.equals("equals")) return proxy == args[0];
            if (name.equals("hashCode")) return System.identityHashCode(proxy);
            if (name.equals("toString")) return "FaultInjectingStatement[" + delegate + "]";
            return invoke(delegate, method, args);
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
