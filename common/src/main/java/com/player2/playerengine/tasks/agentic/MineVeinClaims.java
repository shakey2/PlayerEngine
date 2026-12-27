package com.player2.playerengine.tasks.agentic;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;

/**
 * Which vein each companion works on, so that others with the same order look for another one first. Only in memory, on
 * the server thread, one per world. It ends with the job and with every pause. A claim that nobody keeps up ends by
 * itself: that covers a death and an unloaded companion. While she is still on her way to a block, one who is nearer may
 * take it over. Otherwise that one would wait beside it, perhaps in the only tunnel that leads there.
 */
final class MineVeinClaims {
    /** 10 s; a companion at work keeps its claim up on every tick. */
    static final int KEPT_TICKS = 200;
    private static final Map<Object, MineVeinClaims> WORLDS = new WeakHashMap<>();

    /** Nearer by less than this is no reason to take a block over. */
    private static final double NEARER = 0.5;

    /** @param away how far she is from her target; 0 when she digs it, so that nobody is nearer */
    private record Claim(BlockPos target, Set<BlockPos> vein, double away, long until) {
    }

    private final Map<UUID, Claim> claims = new HashMap<>();

    static MineVeinClaims of(Object world) {
        return WORLDS.computeIfAbsent(world, any -> new MineVeinClaims());
    }

    /** Replaces what she had before, and what another one had on this block. */
    void claim(UUID who, BlockPos target, Collection<BlockPos> vein, double away, long now) {
        claims.values().removeIf(claim -> claim.target().equals(target));
        claims.put(who, new Claim(target, Set.copyOf(vein), away, now + KEPT_TICKS));
    }

    void keep(UUID who, double away, long now) {
        claims.computeIfPresent(who, (id, claim) -> new Claim(claim.target(), claim.vein(), away, now + KEPT_TICKS));
    }

    void release(UUID who) {
        claims.remove(who);
    }

    /** Forgets what has ended. */
    boolean othersWork(UUID who, long now) {
        claims.values().removeIf(claim -> claim.until() <= now);
        return claims.size() > (claims.containsKey(who) ? 1 : 0);
    }

    boolean isVeinOfAnother(UUID who, BlockPos pos, long now) {
        return ofAnother(who, now, claim -> claim.vein().contains(pos));
    }

    boolean isTargetOfAnother(UUID who, BlockPos pos, long now) {
        return ofAnother(who, now, claim -> claim.target().equals(pos));
    }

    boolean mayTakeOver(UUID who, BlockPos pos, double away, long now) {
        return !ofAnother(who, now, claim -> claim.target().equals(pos) && claim.away() < away + NEARER);
    }

    private boolean ofAnother(UUID who, long now, Predicate<Claim> test) {
        for (Map.Entry<UUID, Claim> entry : claims.entrySet()) {
            if (!entry.getKey().equals(who) && entry.getValue().until() > now && test.test(entry.getValue())) return true;
        }
        return false;
    }
}
