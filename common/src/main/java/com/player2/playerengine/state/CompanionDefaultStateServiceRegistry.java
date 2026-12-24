package com.player2.playerengine.state;

import com.player2.playerengine.autonomy.AutonomyService;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Exactly one state service per live MinecraftServer/save root; dimensions share the instance. */
public final class CompanionDefaultStateServiceRegistry {
    private static final Map<MinecraftServer, CompanionDefaultStateService> SERVICES =
            new IdentityHashMap<>();

    private CompanionDefaultStateServiceRegistry() {}

    public static synchronized CompanionDefaultStateService forServer(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        CompanionDefaultStateService existing = SERVICES.get(server);
        if (existing != null && !existing.isClosed()) return existing;
        CompanionDefaultStateService created = new CompanionDefaultStateService(
                server.getWorldPath(LevelResource.ROOT),
                (ownerUuid, characterId) -> AutonomyService.effective(server, ownerUuid, characterId.value()));
        SERVICES.put(server, created);
        return created;
    }

    public static synchronized void shutdown(MinecraftServer server) {
        if (server == null) return;
        CompanionDefaultStateService service = SERVICES.remove(server);
        if (service != null) service.close();
    }

    static synchronized int serviceCountForSelfTest() { return SERVICES.size(); }
}
