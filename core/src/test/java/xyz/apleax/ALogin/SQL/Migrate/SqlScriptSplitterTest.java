package xyz.apleax.ALogin.SQL.Migrate;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlScriptSplitterTest {
    @Test
    void splitsStatementsAndSkipsLineAndBlockComments() {
        String script = """
                -- leading comment; with semicolon
                CREATE TABLE a (id INT, note VARCHAR(20) DEFAULT 'x;y');
                /* block; comment */
                CREATE INDEX idx_a ON a (id); # mysql tail; comment
                -- only comment
                """;

        List<String> statements = SqlScriptSplitter.split(script);

        assertEquals(2, statements.size());
        assertTrue(statements.get(0).startsWith("CREATE TABLE a"));
        assertTrue(statements.get(0).contains("'x;y'"));
        assertTrue(statements.get(1).startsWith("CREATE INDEX idx_a"));
    }

    @Test
    void handlesQuotesEscapesAndEmptyScript() {
        List<String> statements = SqlScriptSplitter.split("""
                INSERT INTO t VALUES ('it''s; ok', "a;b", `col;name`);
                INSERT INTO t VALUES ('back\\'slash; still string');
                """);

        assertEquals(2, statements.size());
        assertTrue(statements.get(0).contains("'it''s; ok'"));
        assertTrue(statements.get(0).contains("`col;name`"));
        assertTrue(statements.get(1).contains("'back\\'slash; still string'"));
        assertTrue(SqlScriptSplitter.split(" -- nothing \n /* here */ ").isEmpty());
        assertTrue(SqlScriptSplitter.split(null).isEmpty());
    }
}
