package xyz.apleax.ALogin.Util;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 重复键分类：只认主键/唯一键冲突，不把 FK/NOT NULL/CHECK 误判为重复。
 */
class SqlErrorsTest {
    @Test
    void recognizesDuplicateKeyPerDialect() {
        assertTrue(SqlErrors.isDuplicateKey(new SQLException("duplicate", "23000", 1062))); // MySQL
        assertTrue(SqlErrors.isDuplicateKey(new SQLException("unique index", "23000", 2601))); // SQL Server
        assertTrue(SqlErrors.isDuplicateKey(new SQLException("unique constraint", "23000", 2627)));
        assertTrue(SqlErrors.isDuplicateKey(new SQLException("unique", "23505", 23505))); // H2
        assertTrue(SqlErrors.isDuplicateKey(new SQLException("unique", null, 23505)));
        assertTrue(SqlErrors.isDuplicateKey(new SQLException(
                "[SQLITE_CONSTRAINT_UNIQUE] A UNIQUE constraint failed (UNIQUE constraint failed: t.v)", null, 19)));
        assertTrue(SqlErrors.isDuplicateKey(new SQLException(
                "[SQLITE_CONSTRAINT_PRIMARYKEY] A PRIMARY KEY constraint failed (UNIQUE constraint failed: t.id)", null, 19)));
    }

    @Test
    void recognizesDuplicateWrappedInCauseChain() {
        RuntimeException wrapped = new RuntimeException("outer", new SQLException("dup", "23000", 1062));
        assertTrue(SqlErrors.isDuplicateKey(wrapped));
    }

    @Test
    void doesNotTreatOtherConstraintsAsDuplicate() {
        assertFalse(SqlErrors.isDuplicateKey(new SQLException("fk", "23000", 1452))); // MySQL FK
        assertFalse(SqlErrors.isDuplicateKey(new SQLException("not null", "23000", 1048)));
        assertFalse(SqlErrors.isDuplicateKey(new SQLException("check", "23000", 3819)));
        assertFalse(SqlErrors.isDuplicateKey(new SQLException("fk", "23000", 547))); // SQL Server FK
        assertFalse(SqlErrors.isDuplicateKey(new SQLException("not null", "23000", 515)));
        assertFalse(SqlErrors.isDuplicateKey(new SQLException("check", "23000", 547)));
        assertFalse(SqlErrors.isDuplicateKey(new SQLException("fk", "23506", 23506))); // H2 FK
        assertFalse(SqlErrors.isDuplicateKey(new SQLException("not null", "23502", 23502))); // H2 NOT NULL
        assertFalse(SqlErrors.isDuplicateKey(new SQLException(
                "[SQLITE_CONSTRAINT_FOREIGNKEY] A foreign key constraint failed (FOREIGN KEY constraint failed)", null, 19)));
        assertFalse(SqlErrors.isDuplicateKey(new SQLException(
                "[SQLITE_CONSTRAINT_NOTNULL] A NOT NULL constraint failed (NOT NULL constraint failed: t.n)", null, 19)));
        assertFalse(SqlErrors.isDuplicateKey(new SQLException(
                "[SQLITE_CONSTRAINT_CHECK] A CHECK constraint failed (CHECK constraint failed: x)", null, 19)));
        assertFalse(SqlErrors.isDuplicateKey(new IllegalStateException("not sql")));
        assertFalse(SqlErrors.isDuplicateKey(null));
    }
}
