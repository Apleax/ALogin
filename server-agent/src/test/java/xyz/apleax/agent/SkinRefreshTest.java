package xyz.apleax.agent;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * skin-refresh 数据校验与脱敏
 *
 * @author Apleax
 */
class SkinRefreshTest {
    private static final UUID UUID_VALUE = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5");

    private static Map<String, Object> data(Object uuid, Object value, Object signature) {
        Map<String, Object> data = new HashMap<>();
        data.put("playerUuid", uuid);
        data.put("value", value);
        data.put("signature", signature);
        return data;
    }

    @Test
    void parsesValidFields() {
        SkinRefresh refresh = SkinRefresh.fromData(data(UUID_VALUE.toString(), "value-abc", "signature-def"));

        assertNotNull(refresh);
        assertEquals(UUID_VALUE, refresh.playerUuid());
        assertEquals("value-abc", refresh.value());
        assertEquals("signature-def", refresh.signature());
    }

    @Test
    void acceptsUppercaseUuid() {
        SkinRefresh refresh = SkinRefresh.fromData(data(UUID_VALUE.toString().toUpperCase(), "v", "s"));

        assertNotNull(refresh);
        assertEquals(UUID_VALUE, refresh.playerUuid());
    }

    @Test
    void acceptsFieldsAtLengthBoundaries() {
        SkinRefresh refresh = SkinRefresh.fromData(data(UUID_VALUE.toString(),
                "v".repeat(SkinRefresh.MAX_VALUE_LENGTH), "s".repeat(SkinRefresh.MAX_SIGNATURE_LENGTH)));

        assertNotNull(refresh);
        assertEquals(SkinRefresh.MAX_VALUE_LENGTH, refresh.value().length());
        assertEquals(SkinRefresh.MAX_SIGNATURE_LENGTH, refresh.signature().length());
    }

    @Test
    void rejectsMissingFields() {
        assertNull(SkinRefresh.fromData(null));
        assertNull(SkinRefresh.fromData("not-a-map"));
        assertNull(SkinRefresh.fromData(List.of("not-a-map")));
        assertNull(SkinRefresh.fromData(Map.of()));
        for (String missing : List.of("playerUuid", "value", "signature")) {
            Map<String, Object> data = data(UUID_VALUE.toString(), "value-abc", "signature-def");
            data.remove(missing);
            data.put(missing, null);
            assertNull(SkinRefresh.fromData(data), "present but null: " + missing);
            data.remove(missing);
            assertNull(SkinRefresh.fromData(data), "absent: " + missing);
        }
    }

    @Test
    void rejectsNonStringFields() {
        assertNull(SkinRefresh.fromData(data(UUID_VALUE, "value-abc", "signature-def")));
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(), 12345, "signature-def")));
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(), "value-abc", 12345)));
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(), Map.of("v", 1), "signature-def")));
    }

    @Test
    void rejectsInvalidUuid() {
        for (String uuid : List.of("", "   ", "not-a-uuid", "069a79f444e94726a5befca90e38aaf5", "1-2-3-4-5",
                "069a79f4-44e9-4726-a5be-fca90e38aaf5-00")) {
            assertNull(SkinRefresh.fromData(data(uuid, "value-abc", "signature-def")), "uuid: " + uuid);
        }
    }

    @Test
    void rejectsBlankFields() {
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(), "", "signature-def")));
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(), "   ", "signature-def")));
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(), "value-abc", "")));
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(), "value-abc", "\t\n")));
    }

    @Test
    void rejectsOversizedFields() {
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(),
                "v".repeat(SkinRefresh.MAX_VALUE_LENGTH + 1), "signature-def")));
        assertNull(SkinRefresh.fromData(data(UUID_VALUE.toString(), "value-abc",
                "s".repeat(SkinRefresh.MAX_SIGNATURE_LENGTH + 1))));
    }

    @Test
    void constructorEnforcesValidation() {
        assertThrows(NullPointerException.class, () -> new SkinRefresh(null, "v", "s"));
        assertThrows(IllegalArgumentException.class, () -> new SkinRefresh(UUID_VALUE, "", "s"));
        assertThrows(IllegalArgumentException.class, () -> new SkinRefresh(UUID_VALUE, "v", " "));
        assertThrows(IllegalArgumentException.class, () -> new SkinRefresh(UUID_VALUE,
                "v".repeat(SkinRefresh.MAX_VALUE_LENGTH + 1), "s"));
        assertThrows(IllegalArgumentException.class, () -> new SkinRefresh(UUID_VALUE, "v",
                "s".repeat(SkinRefresh.MAX_SIGNATURE_LENGTH + 1)));
    }

    @Test
    void toStringRedactsTextureData() {
        SkinRefresh refresh = new SkinRefresh(UUID_VALUE, "secret-value-xyz", "secret-signature-xyz");

        String text = refresh.toString();

        assertTrue(text.contains(UUID_VALUE.toString()));
        assertFalse(text.contains("secret-value-xyz"));
        assertFalse(text.contains("secret-signature-xyz"));
    }
}
