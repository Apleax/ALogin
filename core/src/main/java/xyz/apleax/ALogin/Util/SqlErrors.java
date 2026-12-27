package xyz.apleax.ALogin.Util;

import java.sql.SQLException;

/**
 * 数据库异常分类：只把真正的主键/唯一键冲突识别为重复键，不把外键、NOT NULL、CHECK 等约束失败混为一类。
 *
 * @author Apleax
 */
public final class SqlErrors {
    private SqlErrors() {
    }

    /**
     * 异常链中是否包含主键/唯一键冲突：MySQL 1062、SQL Server 2601/2627、H2 23505、SQLite 19（且消息为 UNIQUE/PRIMARY KEY 约束失败）。
     */
    public static boolean isDuplicateKey(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (!(cause instanceof SQLException sqlException)) continue;
            int errorCode = sqlException.getErrorCode();
            String sqlState = sqlException.getSQLState();
            if (errorCode == 1062 || errorCode == 2601 || errorCode == 2627 || errorCode == 23505) return true;
            if ("23505".equals(sqlState)) return true;
            if (errorCode == 19) {
                String message = sqlException.getMessage();
                if (message != null && (message.contains("UNIQUE constraint failed") || message.contains("PRIMARY KEY constraint failed"))) {
                    return true;
                }
            }
        }
        return false;
    }
}
