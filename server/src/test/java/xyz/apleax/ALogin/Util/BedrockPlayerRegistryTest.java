package xyz.apleax.ALogin.Util;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BedrockPlayerRegistry} 的标记、查询与移除
 */
class BedrockPlayerRegistryTest {

    @Test
    void unmarkedUuidNotContained() {
        assertFalse(new BedrockPlayerRegistry().contains(UUID.randomUUID()));
    }

    @Test
    void markedUuidContained() {
        BedrockPlayerRegistry registry = new BedrockPlayerRegistry();
        UUID uuid = UUID.randomUUID();

        registry.mark(uuid);

        assertTrue(registry.contains(uuid));
    }

    @Test
    void removedUuidNotContained() {
        BedrockPlayerRegistry registry = new BedrockPlayerRegistry();
        UUID uuid = UUID.randomUUID();
        registry.mark(uuid);

        registry.remove(uuid);

        assertFalse(registry.contains(uuid));
    }

    @Test
    void repeatedMarkRemovedBySingleRemove() {
        BedrockPlayerRegistry registry = new BedrockPlayerRegistry();
        UUID uuid = UUID.randomUUID();
        registry.mark(uuid);
        registry.mark(uuid);

        registry.remove(uuid);

        assertFalse(registry.contains(uuid));
    }

    @Test
    void concurrentMarksAllVisible() throws Exception {
        BedrockPlayerRegistry registry = new BedrockPlayerRegistry();
        List<UUID> uuids = IntStream.range(0, 1_000)
                .mapToObj(_ -> UUID.randomUUID())
                .toList();
        List<Callable<Void>> tasks = uuids.stream()
                .map(uuid -> (Callable<Void>) () -> {
                    registry.mark(uuid);
                    return null;
                })
                .toList();

        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            executor.invokeAll(tasks);
        }

        uuids.forEach(uuid -> assertTrue(registry.contains(uuid)));
    }
}
