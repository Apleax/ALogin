package xyz.apleax.ALogin.SQL.Migrate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 通过各数据库自己的 catalog / PRAGMA 独立读取结构（不调用被测类的私有查询），用于对比新旧结构与校验索引/外键。
 */
final class SchemaInspector {
    private SchemaInspector() {
    }

    record IndexDef(String table, String name, boolean primary, boolean unique, List<String> columns) {
    }

    record ForeignKeyDef(String table, String name, List<String> columns, String refTable, List<String> refColumns,
                         String onDelete, String onUpdate) {
    }

    record NormalizedSchema(SortedMap<String, List<String>> columnsByTable, List<String> indexes,
                            List<String> foreignKeys) {
    }

    record SchemaSnapshot(SortedMap<String, List<String>> columnsByTable, List<IndexDef> indexes,
                          List<ForeignKeyDef> foreignKeys) {
        /**
         * 归一化签名：SQLite 自动索引名依赖约束声明顺序，用 (primary/unique + 列) 代替自动名；其余方言保留真实索引/约束名。
         */
        NormalizedSchema normalized(DatabaseDialect dialect) {
            TreeSet<String> indexSignatures = new TreeSet<>();
            for (IndexDef index : indexes) indexSignatures.add(indexSignature(index, dialect));
            TreeSet<String> foreignKeySignatures = new TreeSet<>();
            for (ForeignKeyDef foreignKey : foreignKeys) foreignKeySignatures.add(foreignKeySignature(foreignKey));
            return new NormalizedSchema(columnsByTable, List.copyOf(indexSignatures), List.copyOf(foreignKeySignatures));
        }
    }

    static SchemaSnapshot capture(Connection connection, DatabaseDialect dialect) throws SQLException {
        return switch (dialect) {
            case MYSQL -> new SchemaSnapshot(columnMap(connection,
                    "SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS "
                            + "WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME, COLUMN_NAME"),
                    mysqlIndexes(connection), mysqlForeignKeys(connection));
            case SQLSERVER -> new SchemaSnapshot(columnMap(connection,
                    "SELECT t.name AS table_name, c.name AS column_name FROM sys.tables t "
                            + "JOIN sys.columns c ON c.object_id = t.object_id "
                            + "WHERE t.is_ms_shipped = 0 ORDER BY t.name, c.name"),
                    sqlServerIndexes(connection), sqlServerForeignKeys(connection));
            case SQLITE -> sqliteSnapshot(connection);
        };
    }

    /**
     * 列级元数据：顺序、类型/长度、可空、默认值、字符集/排序规则。用于比较
     * 「最新 DDL 直接建表」与「迁移步骤 ALTER/内置 DDL 建表」是否只差在结构集合而类型/默认值已漂移。
     */
    static SortedMap<String, List<String>> columnDetails(Connection connection, DatabaseDialect dialect) throws SQLException {
        return switch (dialect) {
            case MYSQL -> mysqlColumnDetails(connection);
            case SQLSERVER -> sqlServerColumnDetails(connection);
            case SQLITE -> sqliteColumnDetails(connection);
        };
    }

    /**
     * 命名 CHECK 约束定义（SQL Server 经 sys.check_constraints，MySQL 经 information_schema；
     * SQLite 的 CHECK 内联在表 DDL 中，由运行时拒绝用例覆盖）。
     */
    static List<String> checkConstraints(Connection connection, DatabaseDialect dialect) throws SQLException {
        TreeSet<String> checks = new TreeSet<>();
        if (dialect == DatabaseDialect.SQLSERVER) {
            String sql = "SELECT t.name AS table_name, cc.name, cc.definition FROM sys.check_constraints cc "
                    + "JOIN sys.tables t ON t.object_id = cc.parent_object_id "
                    + "WHERE t.is_ms_shipped = 0 ORDER BY t.name, cc.name";
            try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    checks.add(lower(rs.getString(1)) + "|" + lower(rs.getString(2)) + "|"
                            + rs.getString(3).replaceAll("\\s+", " ").trim());
                }
            }
        } else if (dialect == DatabaseDialect.MYSQL) {
            String sql = "SELECT tc.TABLE_NAME, cc.CONSTRAINT_NAME, cc.CHECK_CLAUSE "
                    + "FROM information_schema.TABLE_CONSTRAINTS tc "
                    + "JOIN information_schema.CHECK_CONSTRAINTS cc "
                    + "ON cc.CONSTRAINT_SCHEMA = tc.CONSTRAINT_SCHEMA AND cc.CONSTRAINT_NAME = tc.CONSTRAINT_NAME "
                    + "WHERE tc.TABLE_SCHEMA = DATABASE() AND tc.CONSTRAINT_TYPE = 'CHECK' "
                    + "ORDER BY tc.TABLE_NAME, cc.CONSTRAINT_NAME";
            try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    checks.add(lower(rs.getString(1)) + "|" + lower(rs.getString(2)) + "|"
                            + rs.getString(3).replaceAll("\\s+", " ").trim());
                }
            }
        }
        return List.copyOf(checks);
    }

    private static SortedMap<String, List<String>> mysqlColumnDetails(Connection connection) throws SQLException {
        TreeMap<String, List<String>> details = new TreeMap<>();
        String sql = "SELECT TABLE_NAME, ORDINAL_POSITION, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA, "
                + "CHARACTER_SET_NAME, COLLATION_NAME FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME, ORDINAL_POSITION";
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String table = lower(rs.getString(1));
                String signature = rs.getInt(2) + "|" + lower(rs.getString(3)) + "|" + lower(rs.getString(4))
                        + "|nullable=" + lower(rs.getString(5))
                        + "|default=" + nullable(rs.getString(6))
                        + "|extra=" + lower(rs.getString(7))
                        + "|charset=" + lower(rs.getString(8))
                        + "|collation=" + lower(rs.getString(9));
                details.computeIfAbsent(table, key -> new ArrayList<>()).add(signature);
            }
        }
        return Collections.unmodifiableSortedMap(details);
    }

    private static SortedMap<String, List<String>> sqlServerColumnDetails(Connection connection) throws SQLException {
        TreeMap<String, List<String>> details = new TreeMap<>();
        String sql = "SELECT t.name AS table_name, c.column_id, c.name AS column_name, ty.name AS type_name, "
                + "c.max_length, c.precision, c.scale, c.is_nullable, c.is_identity, dc.name AS default_name, "
                + "dc.definition AS default_definition "
                + "FROM sys.tables t JOIN sys.columns c ON c.object_id = t.object_id "
                + "JOIN sys.types ty ON ty.user_type_id = c.user_type_id "
                + "LEFT JOIN sys.default_constraints dc ON dc.parent_object_id = c.object_id AND dc.parent_column_id = c.column_id "
                + "WHERE t.is_ms_shipped = 0 ORDER BY t.name, c.column_id";
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String table = lower(rs.getString("table_name"));
                String signature = rs.getInt("column_id") + "|" + lower(rs.getString("column_name")) + "|"
                        + lower(rs.getString("type_name"))
                        + "|len=" + rs.getInt("max_length") + "," + rs.getInt("precision") + "," + rs.getInt("scale")
                        + "|nullable=" + rs.getBoolean("is_nullable")
                        + "|identity=" + rs.getBoolean("is_identity")
                        + "|default=" + lower(rs.getString("default_name"))
                        + ":" + normalize(rs.getString("default_definition"));
                details.computeIfAbsent(table, key -> new ArrayList<>()).add(signature);
            }
        }
        return Collections.unmodifiableSortedMap(details);
    }

    private static SortedMap<String, List<String>> sqliteColumnDetails(Connection connection) throws SQLException {
        TreeMap<String, List<String>> details = new TreeMap<>();
        List<String> tables = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")) {
            while (rs.next()) tables.add(lower(rs.getString(1)));
        }
        for (String table : tables) {
            List<String> columns = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("PRAGMA table_info(\"" + escapeIdentifier(table) + "\")")) {
                while (rs.next()) {
                    columns.add(rs.getInt("cid") + "|" + lower(rs.getString("name")) + "|"
                            + lower(rs.getString("type"))
                            + "|notnull=" + rs.getInt("notnull")
                            + "|default=" + nullable(rs.getString("dflt_value"))
                            + "|pk=" + rs.getInt("pk"));
                }
            }
            details.put(table, List.copyOf(columns));
        }
        return Collections.unmodifiableSortedMap(details);
    }

    private static String nullable(String value) {
        return value == null ? "<null>" : "[" + value + "]";
    }

    private static String normalize(String value) {
        return value == null ? "<none>" : "[" + value.replaceAll("\\s+", " ").trim() + "]";
    }

    private static SchemaSnapshot sqliteSnapshot(Connection connection) throws SQLException {
        TreeMap<String, List<String>> columns = new TreeMap<>();
        List<String> tables = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")) {
            while (rs.next()) tables.add(rs.getString(1).toLowerCase(Locale.ROOT));
        }
        List<IndexDef> indexes = new ArrayList<>();
        List<ForeignKeyDef> foreignKeys = new ArrayList<>();
        for (String table : tables) {
            List<String> tableColumns = new ArrayList<>();
            List<String> declaredPkColumns = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement("SELECT name, pk FROM pragma_table_info(?) ORDER BY pk")) {
                ps.setString(1, table);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String column = lower(rs.getString(1));
                        tableColumns.add(column);
                        if (rs.getInt("pk") > 0) declaredPkColumns.add(column);
                    }
                }
            }
            Collections.sort(tableColumns);
            columns.put(table, List.copyOf(tableColumns));

            boolean primaryIndexFound = false;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("PRAGMA index_list(\"" + escapeIdentifier(table) + "\")")) {
                while (rs.next()) {
                    String name = rs.getString("name");
                    boolean unique = rs.getInt("unique") != 0;
                    String origin = rs.getString("origin");
                    boolean primary = "pk".equalsIgnoreCase(origin);
                    if (primary) primaryIndexFound = true;
                    List<String> indexColumns = new ArrayList<>();
                    try (Statement inner = connection.createStatement();
                         ResultSet info = inner.executeQuery("PRAGMA index_info(\"" + escapeIdentifier(name) + "\")")) {
                        while (info.next()) {
                            String column = info.getString("name");
                            indexColumns.add(column == null ? "<expression>" : lower(column));
                        }
                    }
                    indexes.add(new IndexDef(table, lower(name), primary, unique, List.copyOf(indexColumns)));
                }
            }
            // SQLite 的 INTEGER PRIMARY KEY 是 rowid 别名：PRAGMA index_list 不会列它，但 PRAGMA table_info.pk 会标出主键列。
            if (!primaryIndexFound && !declaredPkColumns.isEmpty()) {
                indexes.add(new IndexDef(table, "rowid-alias-pk", true, true, List.copyOf(declaredPkColumns)));
            }

            Map<Integer, ForeignKeyBuilder> byId = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("PRAGMA foreign_key_list(\"" + escapeIdentifier(table) + "\")")) {
                while (rs.next()) {
                    int id = rs.getInt("id");
                    ForeignKeyBuilder builder = byId.get(id);
                    if (builder == null) {
                        builder = new ForeignKeyBuilder(table, "fk#" + id, lower(rsString(rs, "table")),
                                rsString(rs, "on_delete"), rsString(rs, "on_update"));
                        byId.put(id, builder);
                    }
                    builder.columns.add(lower(rsString(rs, "from")));
                    builder.refColumns.add(lower(rsString(rs, "to")));
                }
            }
            for (ForeignKeyBuilder builder : byId.values()) foreignKeys.add(builder.build());
        }
        return new SchemaSnapshot(Collections.unmodifiableSortedMap(columns), List.copyOf(indexes), List.copyOf(foreignKeys));
    }

    private static String rsString(ResultSet rs, String column) throws SQLException {
        String value = rs.getString(column);
        return value == null ? "" : value;
    }

    private static TreeMap<String, List<String>> columnMap(Connection connection, String sql) throws SQLException {
        TreeMap<String, List<String>> columns = new TreeMap<>();
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                columns.computeIfAbsent(lower(rs.getString(1)), key -> new ArrayList<>())
                        .add(lower(rs.getString(2)));
            }
        }
        for (Map.Entry<String, List<String>> entry : columns.entrySet()) {
            Collections.sort(entry.getValue());
            entry.setValue(List.copyOf(entry.getValue()));
        }
        return columns;
    }

    private static List<IndexDef> mysqlIndexes(Connection connection) throws SQLException {
        Map<String, IndexBuilder> byKey = new LinkedHashMap<>();
        String sql = "SELECT TABLE_NAME, INDEX_NAME, NON_UNIQUE, COLUMN_NAME FROM information_schema.STATISTICS "
                + "WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX";
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String table = lower(rs.getString(1));
                String name = lower(rs.getString(2));
                String key = table + "\u0000" + name;
                IndexBuilder builder = byKey.get(key);
                if (builder == null) {
                    builder = new IndexBuilder(table, name, "primary".equals(name), rs.getInt(3) == 0);
                    byKey.put(key, builder);
                }
                String column = rs.getString(4);
                builder.columns.add(column == null ? "<expression>" : lower(column));
            }
        }
        return finishIndexes(byKey);
    }

    private static List<IndexDef> sqlServerIndexes(Connection connection) throws SQLException {
        Map<String, IndexBuilder> byKey = new LinkedHashMap<>();
        String sql = "SELECT t.name AS table_name, i.name AS index_name, i.is_primary_key, i.is_unique, col.name AS column_name "
                + "FROM sys.indexes i "
                + "JOIN sys.tables t ON t.object_id = i.object_id "
                + "JOIN sys.index_columns ic ON ic.object_id = i.object_id AND ic.index_id = i.index_id "
                + "JOIN sys.columns col ON col.object_id = ic.object_id AND col.column_id = ic.column_id "
                + "WHERE t.is_ms_shipped = 0 AND i.name IS NOT NULL AND i.type > 0 "
                + "AND ic.is_included_column = 0 AND ic.key_ordinal > 0 "
                + "ORDER BY t.name, i.name, ic.key_ordinal";
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String table = lower(rs.getString("table_name"));
                String name = lower(rs.getString("index_name"));
                String key = table + "\u0000" + name;
                IndexBuilder builder = byKey.get(key);
                if (builder == null) {
                    builder = new IndexBuilder(table, name, rs.getBoolean("is_primary_key"), rs.getBoolean("is_unique"));
                    byKey.put(key, builder);
                }
                builder.columns.add(lower(rs.getString("column_name")));
            }
        }
        return finishIndexes(byKey);
    }

    private static List<IndexDef> finishIndexes(Map<String, IndexBuilder> byKey) {
        List<IndexDef> indexes = new ArrayList<>();
        for (IndexBuilder builder : byKey.values()) indexes.add(builder.build());
        indexes.sort(Comparator.comparing(IndexDef::table).thenComparing(IndexDef::name));
        return List.copyOf(indexes);
    }

    private static List<ForeignKeyDef> mysqlForeignKeys(Connection connection) throws SQLException {
        Map<String, ForeignKeyBuilder> byKey = new LinkedHashMap<>();
        String sql = "SELECT k.TABLE_NAME, k.CONSTRAINT_NAME, k.COLUMN_NAME, k.REFERENCED_TABLE_NAME, k.REFERENCED_COLUMN_NAME, "
                + "rc.UPDATE_RULE, rc.DELETE_RULE "
                + "FROM information_schema.KEY_COLUMN_USAGE k "
                + "JOIN information_schema.REFERENTIAL_CONSTRAINTS rc "
                + "ON rc.CONSTRAINT_SCHEMA = k.CONSTRAINT_SCHEMA AND rc.CONSTRAINT_NAME = k.CONSTRAINT_NAME AND rc.TABLE_NAME = k.TABLE_NAME "
                + "WHERE k.TABLE_SCHEMA = DATABASE() AND k.REFERENCED_TABLE_NAME IS NOT NULL "
                + "ORDER BY k.TABLE_NAME, k.CONSTRAINT_NAME, k.ORDINAL_POSITION";
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String table = lower(rs.getString(1));
                String name = lower(rs.getString(2));
                String key = table + "\u0000" + name;
                ForeignKeyBuilder builder = byKey.get(key);
                if (builder == null) {
                    builder = new ForeignKeyBuilder(table, name, lower(rsString(rs, "REFERENCED_TABLE_NAME")),
                            rsString(rs, "DELETE_RULE"), rsString(rs, "UPDATE_RULE"));
                    byKey.put(key, builder);
                }
                builder.columns.add(lower(rs.getString(3)));
                builder.refColumns.add(lower(rs.getString(5)));
            }
        }
        return finishForeignKeys(byKey);
    }

    private static List<ForeignKeyDef> sqlServerForeignKeys(Connection connection) throws SQLException {
        Map<String, ForeignKeyBuilder> byKey = new LinkedHashMap<>();
        String sql = "SELECT fk.name AS fk_name, tp.name AS parent_table, cp.name AS parent_column, tr.name AS ref_table, "
                + "cr.name AS ref_column, fk.delete_referential_action_desc AS delete_rule, "
                + "fk.update_referential_action_desc AS update_rule "
                + "FROM sys.foreign_keys fk "
                + "JOIN sys.foreign_key_columns fkc ON fkc.constraint_object_id = fk.object_id "
                + "JOIN sys.tables tp ON tp.object_id = fk.parent_object_id "
                + "JOIN sys.columns cp ON cp.object_id = fkc.parent_object_id AND cp.column_id = fkc.parent_column_id "
                + "JOIN sys.tables tr ON tr.object_id = fk.referenced_object_id "
                + "JOIN sys.columns cr ON cr.object_id = fkc.referenced_object_id AND cr.column_id = fkc.referenced_column_id "
                + "ORDER BY tp.name, fk.name, fkc.constraint_column_id";
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String table = lower(rs.getString("parent_table"));
                String name = lower(rs.getString("fk_name"));
                String key = table + "\u0000" + name;
                ForeignKeyBuilder builder = byKey.get(key);
                if (builder == null) {
                    builder = new ForeignKeyBuilder(table, name, lower(rs.getString("ref_table")),
                            rsString(rs, "delete_rule"), rsString(rs, "update_rule"));
                    byKey.put(key, builder);
                }
                builder.columns.add(lower(rs.getString("parent_column")));
                builder.refColumns.add(lower(rs.getString("ref_column")));
            }
        }
        return finishForeignKeys(byKey);
    }

    private static List<ForeignKeyDef> finishForeignKeys(Map<String, ForeignKeyBuilder> byKey) {
        List<ForeignKeyDef> foreignKeys = new ArrayList<>();
        for (ForeignKeyBuilder builder : byKey.values()) foreignKeys.add(builder.build());
        foreignKeys.sort(Comparator.comparing(ForeignKeyDef::table).thenComparing(ForeignKeyDef::name));
        return List.copyOf(foreignKeys);
    }

    private static String indexSignature(IndexDef index, DatabaseDialect dialect) {
        StringBuilder signature = new StringBuilder();
        signature.append(index.table()).append('|');
        if (dialect == DatabaseDialect.SQLITE && index.name().startsWith("sqlite_autoindex_")) {
            signature.append(index.primary() ? "auto:primary" : "auto:unique");
        } else {
            signature.append(index.name());
        }
        signature.append('|').append(index.primary() ? "primary" : index.unique() ? "unique" : "index");
        signature.append("|(").append(String.join(",", index.columns())).append(')');
        return signature.toString();
    }

    private static String foreignKeySignature(ForeignKeyDef fk) {
        return fk.table() + "|" + fk.name() + "|(" + String.join(",", fk.columns()) + ")->"
                + fk.refTable() + "(" + String.join(",", fk.refColumns()) + ")|del=" + fk.onDelete().toUpperCase(Locale.ROOT)
                + "|upd=" + fk.onUpdate().toUpperCase(Locale.ROOT);
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static String escapeIdentifier(String identifier) {
        return identifier.replace("\"", "\"\"");
    }

    private static final class IndexBuilder {
        private final String table;
        private final String name;
        private final boolean primary;
        private final boolean unique;
        private final List<String> columns = new ArrayList<>();

        private IndexBuilder(String table, String name, boolean primary, boolean unique) {
            this.table = table;
            this.name = name;
            this.primary = primary;
            this.unique = unique;
        }

        private IndexDef build() {
            return new IndexDef(table, name, primary, unique, List.copyOf(columns));
        }
    }

    private static final class ForeignKeyBuilder {
        private final String table;
        private final String name;
        private final String refTable;
        private final String onDelete;
        private final String onUpdate;
        private final List<String> columns = new ArrayList<>();
        private final List<String> refColumns = new ArrayList<>();

        private ForeignKeyBuilder(String table, String name, String refTable, String onDelete, String onUpdate) {
            this.table = table;
            this.name = name;
            this.refTable = refTable;
            this.onDelete = onDelete == null ? "" : onDelete;
            this.onUpdate = onUpdate == null ? "" : onUpdate;
        }

        private ForeignKeyDef build() {
            return new ForeignKeyDef(table, name, List.copyOf(columns), refTable, List.copyOf(refColumns), onDelete, onUpdate);
        }
    }
}
