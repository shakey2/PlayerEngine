package com.player2.playerengine.enchanting.visual;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.EnchantmentTableBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Client visual bridge plus narrow once-only presentation hooks. */
public final class EnchantingBookAnimationBridge {
    private EnchantingBookAnimationBridge() {
    }

    public enum AnimationResult {
        HANDLED,
        VANILLA_PLAYER_PRECEDENCE,
        VANILLA_NO_LEASE,
        VANILLA_INVALID
    }

    public enum PresentationPhase {
        COMMITTED,
        RECOVERY
    }

    public enum PresentationInvocationResult {
        PERFORMED,
        ALREADY_PERFORMED,
        REJECTED_PHASE,
        FAILED
    }

    /** Pure precedence seam used by deterministic tests and the client mixin. */
    public static boolean shouldAnimateLease(boolean realPlayerNearby, boolean validLease) {
        return !realPlayerNearby && validLease;
    }

    /**
     * Injected at the head of 1.21.1's static bookAnimationTick.  False means
     * the native method must continue untouched.
     */
    public static AnimationResult animate(
            Level level,
            BlockPos tablePosition,
            BlockState state,
            EnchantmentTableBlockEntity tableEntity,
            RandomSource nativeRandom) {
        try {
            if (!(level instanceof ClientLevel clientLevel)
                    || tablePosition == null
                    || tableEntity == null
                    || state == null
                    || !state.is(Blocks.ENCHANTING_TABLE)
                    || nativeRandom == null) {
                return AnimationResult.VANILLA_INVALID;
            }
            Player player = level.getNearestPlayer(
                    tablePosition.getX() + 0.5D,
                    tablePosition.getY() + 0.5D,
                    tablePosition.getZ() + 0.5D,
                    3.0D,
                    false);
            if (player != null) {
                return AnimationResult.VANILLA_PLAYER_PRECEDENCE;
            }
            Optional<EnchantingActivityClientState.ClientLease> lease =
                    EnchantingActivityClientState.forLevel(clientLevel).exactLiveLease(
                            clientLevel,
                            tableEntity,
                            tablePosition,
                            clientLevel.getGameTime());
            if (lease.isEmpty()) {
                return AnimationResult.VANILLA_NO_LEASE;
            }
            EntityIdMatch entity = resolveLivingEntity(clientLevel, lease.get().entityId());
            if (entity == null
                    || !shouldAnimateLease(false, true)
                    || entity.living().distanceToSqr(
                                    tablePosition.getX() + 0.5D,
                                    tablePosition.getY() + 0.5D,
                                    tablePosition.getZ() + 0.5D)
                            > EnchantingActivityClientState.NATIVE_ACTIVITY_RADIUS_SQUARED) {
                return AnimationResult.VANILLA_INVALID;
            }
            runNativeEquivalentBody(level, tablePosition, tableEntity, entity.living(), nativeRandom);
            return AnimationResult.HANDLED;
        } catch (RuntimeException ignored) {
            // Any client presentation fault leaves vanilla unchanged.
            return AnimationResult.VANILLA_INVALID;
        }
    }

    /** Exactly one preview swing; a failed attempt is terminal for this guard. */
    public static PresentationInvocationResult swingPreviewOnce(
            AtomicBoolean guard,
            Runnable swing) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(swing, "swing");
        if (!guard.compareAndSet(false, true)) {
            return PresentationInvocationResult.ALREADY_PERFORMED;
        }
        try {
            swing.run();
            return PresentationInvocationResult.PERFORMED;
        } catch (RuntimeException ignored) {
            return PresentationInvocationResult.FAILED;
        }
    }

    /**
     * Commit-only sound hook. Recovery, retry, or an already-fired guard can
     * never replay the native sound. The callback receives vanilla's pitch.
     */
    public static PresentationInvocationResult playCommitSoundOnce(
            AtomicBoolean guard,
            PresentationPhase phase,
            RandomSource presentationRandom,
            Consumer<Float> playSound) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(presentationRandom, "presentationRandom");
        Objects.requireNonNull(playSound, "playSound");
        if (phase != PresentationPhase.COMMITTED) {
            return PresentationInvocationResult.REJECTED_PHASE;
        }
        if (!guard.compareAndSet(false, true)) {
            return PresentationInvocationResult.ALREADY_PERFORMED;
        }
        float pitch = presentationRandom.nextFloat() * 0.1F + 0.9F;
        try {
            playSound.accept(pitch);
            return PresentationInvocationResult.PERFORMED;
        } catch (RuntimeException ignored) {
            return PresentationInvocationResult.FAILED;
        }
    }

    private static EntityIdMatch resolveLivingEntity(ClientLevel level, int entityId) {
        if (entityId <= 0) {
            return null;
        }
        net.minecraft.world.entity.Entity entity = level.getEntity(entityId);
        if (!(entity instanceof LivingEntity living)
                || entity.isRemoved()
                || !living.isAlive()) {
            return null;
        }
        return new EntityIdMatch(living);
    }

    /**
     * Exact 1.21.1 native-equivalent body, copied in source order from
     * decompiled-sources/1.20.1/net/minecraft/world/level/block/entity/EnchantmentTableBlockEntity.java:52-108.
     * Particles remain vanilla.
     */
    private static void runNativeEquivalentBody(
            Level level,
            BlockPos pos,
            EnchantmentTableBlockEntity table,
            LivingEntity living,
            RandomSource random) {
        table.oOpen = table.open;
        table.oRot = table.rot;
        double d = living.getX() - (pos.getX() + 0.5D);
        double e = living.getZ() - (pos.getZ() + 0.5D);
        table.tRot = (float) Mth.atan2(e, d);
        table.open += 0.1F;
        if (table.open < 0.5F || random.nextInt(40) == 0) {
            float f = table.flipT;
            do {
                table.flipT += random.nextInt(4) - random.nextInt(4);
            } while (f == table.flipT);
        }
        while (table.rot >= (float) Math.PI) {
            table.rot -= (float) (Math.PI * 2);
        }
        while (table.rot < (float) -Math.PI) {
            table.rot += (float) (Math.PI * 2);
        }
        while (table.tRot >= (float) Math.PI) {
            table.tRot -= (float) (Math.PI * 2);
        }
        while (table.tRot < (float) -Math.PI) {
            table.tRot += (float) (Math.PI * 2);
        }
        float g = table.tRot - table.rot;
        while (g >= (float) Math.PI) {
            g -= (float) (Math.PI * 2);
        }
        while (g < (float) -Math.PI) {
            g += (float) (Math.PI * 2);
        }
        table.rot += g * 0.4F;
        table.open = Mth.clamp(table.open, 0.0F, 1.0F);
        table.time++;
        table.oFlip = table.flip;
        float h = (table.flipT - table.flip) * 0.4F;
        float i = 0.2F;
        h = Mth.clamp(h, -0.2F, 0.2F);
        table.flipA = table.flipA + (h - table.flipA) * 0.9F;
        table.flip = table.flip + table.flipA;
    }

    private record EntityIdMatch(LivingEntity living) {
    }
}
