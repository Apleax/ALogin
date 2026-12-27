package xyz.apleax.ALogin.SQL.Migrate;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Locale;

/**
 * 1.8.0 基线 DDL 上的合成存量数据。全部为测试构造的确定性假数据，不含任何真实账号/口令/密钥。
 * <p>
 * 完整档（{@link #full()}，1452 个账号）：
 * <ul>
 *     <li>[0, 955)：有 skin 行且 account.properties 非 NULL（955 个，skin.properties 迁移后必须与 account.properties 逐行一致）</li>
 *     <li>[1000, 1050)：有 skin 行但 account.properties 恰好为 NULL（50 个，skin.properties 迁移后保持 NULL）</li>
 *     <li>[1100, 1150)：account.properties 非 NULL 但没有 skin 行（50 个，迁移后不得新建 skin 行）</li>
 *     <li>其余账号既无 account.properties 也无 skin 行</li>
 *     <li>last_login_ip 按 i % 8 覆盖：普通 IPv4、IPv6(短/带分段/大写)、NULL、空串 ''；迁移后空串必须变 NULL</li>
 * </ul>
 * 精简档（{@link #compact()}，96 个账号）保持同样四类分组与 8 种 IP 形态，供恢复/失败/幂等用例快速重复建库。
 */
final class LegacyFixtures {
    static final int FULL_ACCOUNT_COUNT = 1452;
    static final int FULL_SKIN_WITH_PROPS_COUNT = 955;
    static final int FULL_SKIN_NULL_PROP_COUNT = 50;
    static final int FULL_PROPS_WITHOUT_SKIN_COUNT = 50;
    static final long REGISTRATION_BASE = 1_700_000_000_000L;
    /**
     * 完整手工回填场景写入的标记值：manager 只补版本时这些值必须原样保留。
     */
    static final long MANUAL_LOGIN_TIME_BASE = 1_600_000_000_000L;
    static final long MANUAL_UPDATED_AT_BASE = 1_600_000_100_000L;
    /**
     * 手工回填完成场景中，给第 0 行 skin.properties 写入与 account.properties 不同的自定义值，校验已有非 NULL 数据不被覆盖。
     */
    static final String MANUAL_SKIN_SENTINEL = "{\"value\":\"manual-custom-properties\",\"signature\":\"manual-sentinel\"}";
    /**
     * 非 NULL 空串属性边界：该账号有 skin 行且 account.properties = ''（非 NULL）。
     * v4 回填条件是 a.properties IS NOT NULL，必须把空串原样复制为 skin.properties=''（非 NULL），
     * 既不能跳过成 NULL，也不能把已有空串当成待回填覆盖掉。
     */
    static final int EMPTY_ACCOUNT_PROPERTIES_INDEX = 3;

    private LegacyFixtures() {
    }

    record Profile(int total, int withPropsAndSkinEnd, int skinNullStart, int skinNullEnd,
                   int propsNoSkinStart, int propsNoSkinEnd) {
        static Profile full() {
            return new Profile(FULL_ACCOUNT_COUNT, FULL_SKIN_WITH_PROPS_COUNT, 1000, 1050, 1100, 1150);
        }

        static Profile compact() {
            return compact(96);
        }

        static Profile compact(int total) {
            if (total < 32 || total % 8 != 0) throw new IllegalArgumentException("compact total 必须为 >=32 的 8 的倍数");
            int bothEnd = total * 2 / 3;
            int skinNullEnd = bothEnd + total / 6;
            int propsNoSkinEnd = skinNullEnd + total / 16;
            return new Profile(total, bothEnd, bothEnd, skinNullEnd, skinNullEnd, propsNoSkinEnd);
        }

        boolean hasAccountProperties(int index) {
            return index < withPropsAndSkinEnd || (index >= propsNoSkinStart && index < propsNoSkinEnd);
        }

        boolean hasSkinRow(int index) {
            return index < withPropsAndSkinEnd || (index >= skinNullStart && index < skinNullEnd);
        }

        int expectedSkinRows() {
            return withPropsAndSkinEnd + (skinNullEnd - skinNullStart);
        }

        int expectedSkinWithPropsRows() {
            return withPropsAndSkinEnd;
        }

        int expectedSkinNullPropRows() {
            return skinNullEnd - skinNullStart;
        }

        int expectedAccountPropertiesRows() {
            return withPropsAndSkinEnd + (propsNoSkinEnd - propsNoSkinStart);
        }

        int expectedPropsWithoutSkinRows() {
            return propsNoSkinEnd - propsNoSkinStart;
        }
    }

    static String accountName(int index) {
        return String.format(Locale.ROOT, "u%05d", index);
    }

    static String mcUuid(int index) {
        return String.format(Locale.ROOT, "00000000-0000-3000-8000-%012d", index);
    }

    static String skinUuid(int index) {
        return String.format(Locale.ROOT, "10000000-0000-3000-8000-%012d", index);
    }

    static String librarySkinUuid(int index) {
        return String.format(Locale.ROOT, "20000000-0000-3000-8000-%012d", index);
    }

    static String email(int index) {
        return accountName(index) + "@it.example";
    }

    static String nickName(int index) {
        return "nick" + String.format(Locale.ROOT, "%05d", index);
    }

    /**
     * 迁移前 account.last_login_ip 的原始值（8 种形态循环）。
     */
    static String rawLastLoginIp(int index) {
        return switch (index % 8) {
            case 0 -> "203.0.113." + (index % 250 + 1);
            case 1 -> "2001:db8::" + Integer.toHexString(index + 1);
            case 2 -> null;
            case 3 -> "";
            case 4 -> "198.51.100." + (index % 250 + 1);
            case 5 -> "2001:db8:1::" + Integer.toHexString(index + 1);
            case 6 -> "192.0.2." + (index % 250 + 1);
            default -> "2001:db8:2::" + Integer.toHexString(index + 1).toUpperCase(Locale.ROOT);
        };
    }

    /**
     * 迁移后 account_login_state.last_login_ip 的期望值：仅把空串归一为 NULL，其它原样保留。
     */
    static String normalizedLastLoginIp(int index) {
        String raw = rawLastLoginIp(index);
        return raw == null || raw.isEmpty() ? null : raw;
    }

    static String accountProperties(int index) {
        if (index == EMPTY_ACCOUNT_PROPERTIES_INDEX) return "";
        return String.format(Locale.ROOT, "{\"value\":\"textures-value-%05d\",\"signature\":\"sig-%05d-abcdef\"}", index, index);
    }

    static byte[] skinImage(int index) {
        return ("synthetic-skin-image-bytes-" + index).getBytes(StandardCharsets.UTF_8);
    }

    static byte[] skinAvatar(int index) {
        return index % 2 == 0 ? ("synthetic-skin-avatar-bytes-" + index).getBytes(StandardCharsets.UTF_8) : null;
    }

    static void seedLegacy(Connection connection, DatabaseDialect dialect, Profile profile) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            seedAccounts(connection, profile);
            seedSkins(connection, dialect, profile);
            seedUserConfigs(connection, profile);
            seedLoginThrottle(connection, profile);
            seedSkinLibrary(connection, dialect, profile);
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;
        } finally {
            try {
                connection.setAutoCommit(autoCommit);
            } catch (SQLException ignored) {
                // 连接即将关闭
            }
        }
    }

    private static void seedAccounts(Connection connection, Profile profile) throws SQLException {
        String sql = "INSERT INTO account (id, account, email, nick_name, password, salt, algorithm, pepper_version, avatar, "
                + "mc_uuid, premium_uuid, premium_name, bedrock_xuid, bedrock_name, properties, qq_account, registration_time, "
                + "bind_qq_account_time, last_login_ip, last_change_nick_name_time, previous_name) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int pending = 0;
            for (int i = 0; i < profile.total(); i++) {
                ps.setLong(1, i + 1L);
                ps.setString(2, accountName(i));
                ps.setString(3, email(i));
                ps.setString(4, nickName(i));
                ps.setString(5, "synthetic-password-hash-" + accountName(i));
                ps.setString(6, "salt-" + i);
                ps.setString(7, "ARGON2ID");
                if (i % 2 == 0) ps.setInt(8, 1);
                else ps.setNull(8, Types.INTEGER);
                setNullableString(ps, 9, null);
                ps.setString(10, mcUuid(i));
                setNullableString(ps, 11, null);
                setNullableString(ps, 12, null);
                setNullableString(ps, 13, null);
                setNullableString(ps, 14, null);
                setNullableString(ps, 15, profile.hasAccountProperties(i) ? accountProperties(i) : null);
                ps.setNull(16, Types.BIGINT);
                ps.setLong(17, REGISTRATION_BASE + i * 1000L);
                ps.setNull(18, Types.BIGINT);
                setNullableString(ps, 19, rawLastLoginIp(i));
                ps.setNull(20, Types.BIGINT);
                setNullableString(ps, 21, null);
                ps.addBatch();
                if (++pending == 300) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) ps.executeBatch();
        }
    }

    private static void seedSkins(Connection connection, DatabaseDialect dialect, Profile profile) throws SQLException {
        String sql = "INSERT INTO skin (id, mc_uuid, skin_uuid, skin_img, avatar) VALUES (?, ?, ?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int pending = 0;
            for (int i = 0; i < profile.total(); i++) {
                if (!profile.hasSkinRow(i)) continue;
                ps.setLong(1, i + 1L);
                ps.setString(2, mcUuid(i));
                ps.setString(3, skinUuid(i));
                ps.setBytes(4, skinImage(i));
                byte[] avatar = skinAvatar(i);
                if (avatar == null) ps.setNull(5, dialect == DatabaseDialect.MYSQL ? Types.BLOB : Types.VARBINARY);
                else ps.setBytes(5, avatar);
                ps.addBatch();
                if (++pending == 300) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) ps.executeBatch();
        }
    }

    private static void seedUserConfigs(Connection connection, Profile profile) throws SQLException {
        String sql = "INSERT INTO user_config (id, account, auto_login_java, auto_login_bedrock, update_time) VALUES (?, ?, ?, ?, ?)";
        int rows = Math.min(profile.total(), 20);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < rows; i++) {
                ps.setLong(1, i + 1L);
                ps.setString(2, accountName(i));
                ps.setBoolean(3, i % 4 != 0);
                ps.setBoolean(4, i % 3 != 0);
                ps.setLong(5, REGISTRATION_BASE + 100_000L + i * 1000L);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void seedLoginThrottle(Connection connection, Profile profile) throws SQLException {
        String sql = "INSERT INTO login_throttle (account, window_start, fail_count, challenge_required, challenge_sent_at, "
                + "send_count, send_window_start, verified_until, with_code_fail_count, locked_until, last_fail_ip, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        int rows = Math.min(profile.total(), 10);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < rows; i++) {
                ps.setString(1, accountName(i));
                ps.setLong(2, REGISTRATION_BASE + 200_000L + i * 1000L);
                ps.setInt(3, i % 4);
                ps.setBoolean(4, i % 2 == 1);
                setNullableLong(ps, 5, i % 2 == 1 ? REGISTRATION_BASE + 200_500L + i : null);
                ps.setInt(6, i);
                setNullableLong(ps, 7, i % 3 == 0 ? null : REGISTRATION_BASE + 200_000L);
                setNullableLong(ps, 8, null);
                ps.setInt(9, i % 2);
                setNullableLong(ps, 10, i % 5 == 0 ? REGISTRATION_BASE + 300_000L + i : null);
                ps.setString(11, i % 2 == 0 ? "203.0.113.200" : "2001:db8::ff");
                ps.setLong(12, REGISTRATION_BASE + 400_000L + i);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void seedSkinLibrary(Connection connection, DatabaseDialect dialect, Profile profile) throws SQLException {
        String sql = "INSERT INTO skin_library (id, account, skin_uuid, file_hash, variant, skin_img, avatar, properties, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        int rows = Math.min(profile.total(), 5);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < rows; i++) {
                ps.setLong(1, i + 1L);
                ps.setString(2, accountName(i));
                ps.setString(3, librarySkinUuid(i));
                ps.setString(4, String.format(Locale.ROOT, "%64s", Integer.toHexString(i + 1)).replace(' ', '0'));
                ps.setString(5, i % 2 == 0 ? "CLASSIC" : "SLIM");
                ps.setBytes(6, ("synthetic-library-skin-bytes-" + i).getBytes(StandardCharsets.UTF_8));
                if (i % 2 == 0) ps.setBytes(7, ("synthetic-library-avatar-bytes-" + i).getBytes(StandardCharsets.UTF_8));
                else ps.setNull(7, dialect == DatabaseDialect.MYSQL ? Types.BLOB : Types.VARBINARY);
                ps.setString(8, "{\"value\":\"library-" + i + "\",\"signature\":\"libsig-" + i + "\"}");
                ps.setLong(9, REGISTRATION_BASE + 500_000L + i * 1000L);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) ps.setNull(index, Types.VARCHAR);
        else ps.setString(index, value);
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) ps.setNull(index, Types.BIGINT);
        else ps.setLong(index, value);
    }
}
