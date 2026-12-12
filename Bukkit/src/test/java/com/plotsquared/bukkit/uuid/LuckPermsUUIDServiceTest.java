package com.plotsquared.bukkit.uuid;

import com.plotsquared.core.uuid.CacheUUIDService;
import com.plotsquared.core.uuid.UUIDMapping;
import com.plotsquared.core.uuid.UUIDPipeline;
import com.plotsquared.core.uuid.UUIDService;
import net.luckperms.api.model.user.UserManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LuckPermsUUIDServiceTest {

    private final UUIDMapping known = new UUIDMapping(UUID.randomUUID(), "Known");
    private final UUIDMapping missing = new UUIDMapping(UUID.randomUUID(), "Missing");

    private final UserManager users = (UserManager) Proxy.newProxyInstance(
            UserManager.class.getClassLoader(), new Class<?>[]{UserManager.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "lookupUniqueId" -> CompletableFuture.completedFuture(
                        known.username().equals(args[0]) ? known.uuid() : null);
                case "lookupUsername" -> CompletableFuture.completedFuture(
                        known.uuid().equals(args[0]) ? known.username() : null);
                default -> throw new AssertionError(method);
            });

    private UUIDPipeline pipeline() {
        CacheUUIDService cache = new CacheUUIDService(10);
        UUIDPipeline pipeline = new UUIDPipeline(Runnable::run) {
            @Override
            public void consume(List<UUIDMapping> mappings) {
                // Run the cache consumer inline without a Paper scheduler.
                cache.accept(mappings);
            }
        };
        pipeline.registerService(cache);
        pipeline.registerService(new LuckPermsUUIDService(() -> users));
        return pipeline;
    }

    @Test
    void onlyMissesReachFallbackInBothDirections() {
        UUIDPipeline pipeline = pipeline();
        pipeline.registerService(new UUIDService() {
            @Override
            public List<UUIDMapping> getNames(List<UUID> ids) {
                assertEquals(List.of(missing.uuid()), ids);
                return List.of(missing);
            }

            @Override
            public List<UUIDMapping> getUUIDs(List<String> names) {
                assertEquals(List.of(missing.username()), names);
                return List.of(missing);
            }
        });
        assertEquals(List.of(known, missing), pipeline.getUUIDs(List.of("Known", "Missing")).join());
        assertEquals(List.of(known, missing), pipeline.getNames(List.of(known.uuid(), missing.uuid())).join());
    }

    @Test
    void cacheServesSubsequentLookups() {
        UUIDPipeline pipeline = pipeline();
        assertEquals(List.of(known), pipeline.getUUIDs(List.of("Known")).join());
        assertEquals(known, pipeline.getImmediately(known.uuid()));
        assertEquals(known, pipeline.getImmediately("Known"));
    }

    @Test
    void unavailableProviderLeavesRequestsUnresolved() {
        LuckPermsUUIDService service = new LuckPermsUUIDService(() -> null);
        assertTrue(service.getUUIDs(List.of("Known")).isEmpty());
        assertTrue(service.getNames(List.of(known.uuid())).isEmpty());
    }
}
