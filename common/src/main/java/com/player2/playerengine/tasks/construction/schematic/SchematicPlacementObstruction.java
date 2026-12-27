package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.movement.RunAwayFromPositionTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.animal.Chicken;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** One operation's bounded collision wait and nudge reservation; never a placement receipt. */
final class SchematicPlacementObstruction {
    static final long MAX_WAIT_MS = 60_000L;
    static final long NUDGE_GRACE_MS = 5_000L;
    static final String TOKEN_PREFIX = "placement_obstruction:";
    static final String NUDGE_RESERVED = "placement_nudge_reserved";
    static final String TIMEOUT = "placement_entity_obstructed";
    static final String PERSISTENCE_FAILURE = "placement_obstruction_persist_failed";

    private long waitedMs;
    private long blockedSinceMs = -1L;
    private boolean nudgeReserved;
    private java.util.concurrent.CompletableFuture<Boolean> pendingPublication;
    private java.util.UUID pendingNudgeTarget;
    private boolean publicationRejected;
    private boolean paused;
    private boolean cancelled;
    private Task selfMovement;

    record Recovery(boolean waiting, String reason, Task movement) {
        static final Recovery CLEAR = new Recovery(false, "pending", null);
        boolean timedOut() { return TIMEOUT.equals(reason); }
        boolean failed() { return timedOut() || PERSISTENCE_FAILURE.equals(reason); }
    }

    Recovery tick(PlayerEngineController controller, BlockPos target, BlockState desired,
                  boolean allowNudge, java.util.function.Supplier<java.util.concurrent.CompletionStage<Boolean>> publish,
                  BooleanSupplier permitsEffects) {
        if (cancelled || paused) return new Recovery(true, "placement_entity_wait", null);
        if (!acknowledgePersistence()) return publicationWait();
        List<Entity> blockers = blockers(controller.getWorld(), controller.getEntity(), target, desired);
        Task movement = continueSelfMovement(blockers.contains(controller.getEntity()),
                () -> new RunAwayFromPositionTask(2.0D,
                        VanillaPlacementRecipeResolver.footprint(target, desired).toArray(BlockPos[]::new)));
        long now = System.currentTimeMillis();
        if (observe(!blockers.isEmpty(), now)) {
            beginPublication(publish);
            if (!acknowledgePersistence()) return publicationWait();
        }
        if (blockers.isEmpty() && movement == null) {
            pendingNudgeTarget = null;
            return Recovery.CLEAR;
        }
        if (expired(now)) {
            pendingNudgeTarget = null;
            return new Recovery(true, TIMEOUT, null);
        }
        if (allowNudge && nudgeDue(now)) {
            for (Entity blocker : blockers) {
                if (blocker instanceof LivingEntity animal && safeNudgeTarget(controller, animal)) {
                    reserveNudge(animal.getUUID(), publish);
                    break;
                }
            }
        }
        if (!acknowledgePersistence()) return publicationWait();
        consumeNudge(now, permitsEffects.getAsBoolean(),
                id -> blockers.stream().anyMatch(entity -> entity.getUUID().equals(id)
                        && entity instanceof LivingEntity animal && safeNudgeTarget(controller, animal)),
                id -> blockers.stream().filter(entity -> entity.getUUID().equals(id))
                        .filter(LivingEntity.class::isInstance).map(LivingEntity.class::cast)
                        .findFirst().ifPresent(animal -> nudge(controller.getEntity(), animal)));

        return new Recovery(true, "placement_entity_wait", movement);
    }

    /** A collision can clear before the two-block goal; retain that same evacuation until done. */
    Task continueSelfMovement(boolean selfBlocking, java.util.function.Supplier<Task> create) {
        if (cancelled || paused) return null;
        if (selfMovement != null && selfMovement.isActive() && selfMovement.isFinished()) {
            selfMovement = null;
        }
        if ((selfMovement == null && selfBlocking)
                || (selfMovement != null && selfMovement.stopped())) {
            selfMovement = create.get();
        }
        return selfMovement;
    }

    private Recovery publicationWait() {
        return new Recovery(true, publicationRejected ? PERSISTENCE_FAILURE
                : "placement_obstruction_checkpoint_pending", null);
    }

    private void beginPublication(
            java.util.function.Supplier<java.util.concurrent.CompletionStage<Boolean>> publish) {
        try {
            pendingPublication = java.util.Objects.requireNonNull(publish.get(), "checkpoint publication")
                    .toCompletableFuture();
        } catch (RuntimeException rejected) {
            publicationRejected = true;
            pendingNudgeTarget = null;
        }
    }

    boolean acknowledgePersistence() {
        if (publicationRejected || cancelled) return false;
        if (pendingPublication == null) return true;
        if (!pendingPublication.isDone()) return false;
        boolean accepted;
        try {
            accepted = Boolean.TRUE.equals(pendingPublication.join());
        } catch (RuntimeException rejected) {
            accepted = false;
        }
        pendingPublication = null;
        if (!accepted) {
            publicationRejected = true;
            pendingNudgeTarget = null;
        }
        return accepted;
    }

    boolean waiting() { return blockedSinceMs >= 0L; }
    boolean hasState() { return waiting() || waitedMs > 0L || nudgeReserved; }
    void pause() { paused = true; }
    void resume() { if (!cancelled) paused = false; }
    void cancel() { cancelled = true; pendingNudgeTarget = null; selfMovement = null; }

    static void validateCheckpoint(List<String> tokens, long hardDeadlineMs) {
        SchematicPlacementObstruction state = new SchematicPlacementObstruction();
        state.restore(tokens);
        if (state.blockedSinceMs > hardDeadlineMs) {
            throw new IllegalArgumentException("placement obstruction starts beyond the operation deadline");
        }
    }

    /** Reservation is durable state; its candidate continuation belongs only to this live object. */
    boolean reserveNudge(java.util.UUID candidate,
                         java.util.function.Supplier<java.util.concurrent.CompletionStage<Boolean>> publish) {
        if (nudgeReserved || cancelled) return false;
        nudgeReserved = true;
        pendingNudgeTarget = java.util.Objects.requireNonNull(candidate, "nudge candidate");
        beginPublication(publish);
        return true;
    }

    /** Called only by the server tick, after durable acknowledgement and fresh world checks. */
    boolean consumeNudge(long now, boolean permitted, java.util.function.Predicate<java.util.UUID> eligible,
                         java.util.function.Consumer<java.util.UUID> effect) {
        if (cancelled || paused || expired(now) || !permitted || !acknowledgePersistence()
                || pendingNudgeTarget == null) return false;
        java.util.UUID target = pendingNudgeTarget;
        pendingNudgeTarget = null;
        if (!eligible.test(target)) return false;
        effect.accept(target);
        return true;
    }

    static boolean supportedPassiveType(Class<?> type) {
        // Exact vanilla classes exclude neutral animals, hostile variants and custom hurt overrides.
        return type == Sheep.class || type == Cow.class || type == Pig.class || type == Chicken.class;
    }

    static boolean safeNudgeHealth(float health) {
        return Float.isFinite(health) && health > 2.0F;
    }

    private static boolean safeNudgeTarget(PlayerEngineController controller, LivingEntity animal) {
        LivingEntity placer = controller.getEntity();
        if (!supportedPassiveType(animal.getClass()) || !animal.isAlive()
                || !safeNudgeHealth(animal.getHealth()) || animal.isOnFire()
                || !animal.onGround() || animal.fallDistance > 0.0F
                || placer.distanceToSqr(animal) > 9.0D || !placer.hasLineOfSight(animal)) return false;
        Level level = controller.getWorld();
        BlockPos feet = animal.blockPosition();
        // Native hurt adds its own small knockback. Refuse nearby drops, fluids and damage blocks.
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                BlockPos floor = feet.offset(x, -1, z);
                if (!ChunkReadiness.isReady(level, floor) || !ChunkReadiness.isReady(level, floor.above(2))) return false;
                BlockState support = level.getBlockState(floor);
                if (!support.isFaceSturdy(level, floor, Direction.UP) || dangerous(support)) return false;
                if (dangerous(level.getBlockState(floor.above()))
                        || dangerous(level.getBlockState(floor.above(2)))) return false;
            }
        }
        return true;
    }

    static boolean dangerous(BlockState state) {
        return !state.getFluidState().isEmpty() || state.is(BlockTags.FIRE)
                || state.is(Blocks.CACTUS) || state.is(Blocks.MAGMA_BLOCK)
                || state.is(Blocks.CAMPFIRE) || state.is(Blocks.SOUL_CAMPFIRE)
                || state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.WITHER_ROSE)
                || state.is(Blocks.POWDER_SNOW);
    }

    private static void nudge(LivingEntity placer, LivingEntity animal) {
        ItemStack original = placer.getItemInHand(InteractionHand.MAIN_HAND);
        try {
            placer.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            if (!placer.getItemInHand(InteractionHand.MAIN_HAND).isEmpty()) return;
            // The normal NPC attack path uses attributes/enchantments; this explicit one-point
            // hit cannot inherit weapon damage. Vanilla hurt owns knockback and passive panic.
            animal.hurt(placer.damageSources().mobAttack(placer), 1.0F);
            placer.swing(InteractionHand.MAIN_HAND);
        } catch (RuntimeException unavailable) {
            // An uncertain effect spends the one durable reservation; no retry or weapon escalation.
        } finally {
            placer.setItemInHand(InteractionHand.MAIN_HAND, original);
        }
    }

    /** The timer accumulates only obstructed intervals, including a suspended open interval. */
    boolean observe(boolean blocked, long now) {
        blocked |= selfMovement != null;
        if (blocked && blockedSinceMs < 0L) {
            blockedSinceMs = now;
            return true;
        }
        if (!blocked && blockedSinceMs >= 0L) {
            waitedMs = elapsed(now);
            blockedSinceMs = -1L;
            return true;
        }
        return false;
    }

    long elapsed(long now) {
        return Math.min(MAX_WAIT_MS, waitedMs + (blockedSinceMs < 0L
                ? 0L : Math.min(MAX_WAIT_MS, Math.max(0L, now - blockedSinceMs))));
    }

    boolean expired(long now) { return elapsed(now) >= MAX_WAIT_MS; }
    boolean nudgeReserved() { return nudgeReserved; }
    boolean nudgeDue(long now) { return !nudgeReserved && elapsed(now) >= NUDGE_GRACE_MS && !expired(now); }

    String checkpointToken() {
        return TOKEN_PREFIX + waitedMs + ":" + blockedSinceMs + ":" + nudgeReserved;
    }

    void restore(List<String> tokens) {
        List<String> matching = tokens.stream().filter(token -> token.startsWith(TOKEN_PREFIX)).toList();
        if (matching.isEmpty()) return;
        if (matching.size() != 1) throw new IllegalArgumentException("duplicate placement obstruction state");
        String[] fields = matching.get(0).substring(TOKEN_PREFIX.length()).split(":", -1);
        if (fields.length != 3 || !(fields[2].equals("true") || fields[2].equals("false"))) {
            throw new IllegalArgumentException("invalid placement obstruction state");
        }
        long waited = Long.parseLong(fields[0]);
        long since = Long.parseLong(fields[1]);
        if (waited < 0L || waited > MAX_WAIT_MS || since < -1L) {
            throw new IllegalArgumentException("placement obstruction budget out of bounds");
        }
        waitedMs = waited;
        blockedSinceMs = since;
        nudgeReserved = Boolean.parseBoolean(fields[2]);
        pendingPublication = null;
        pendingNudgeTarget = null;
        publicationRejected = false;
        paused = false;
        cancelled = false;
        selfMovement = null;
    }

    static List<Entity> blockers(Level level, LivingEntity placer, BlockPos target, BlockState desired) {
        CollisionContext context = placer instanceof Player ? CollisionContext.of(placer) : CollisionContext.empty();
        LinkedHashSet<Entity> blockers = new LinkedHashSet<>();
        for (BlockPos position : VanillaPlacementRecipeResolver.footprint(target, desired)) {
            if (!ChunkReadiness.isReady(level, position)) throw new IllegalStateException("placement footprint unloaded");
            BlockState state = footprintState(target, desired, position);
            VoxelShape shape = state.getCollisionShape(level, position, context)
                    .move(position.getX(), position.getY(), position.getZ());
            if (shape.isEmpty()) continue;
            for (Entity entity : level.getEntities(null, shape.bounds())) {
                if (intersects(shape, entity.getBoundingBox(), entity.isRemoved(),
                        entity.blocksBuilding, entity.isSpectator())) blockers.add(entity);
            }
        }
        return List.copyOf(blockers);
    }

    static boolean intersects(VoxelShape shape, AABB bounds, boolean removed,
                              boolean blocksBuilding, boolean spectator) {
        return !removed && blocksBuilding && !spectator
                && Shapes.joinIsNotEmpty(shape, Shapes.create(bounds), BooleanOp.AND);
    }

    static BlockState footprintState(BlockPos target, BlockState desired, BlockPos position) {
        if (position.equals(target)) return desired;
        if (desired.getBlock() instanceof BedBlock) {
            return desired.setValue(BedBlock.PART,
                    desired.getValue(BedBlock.PART) == BedPart.FOOT ? BedPart.HEAD : BedPart.FOOT);
        }
        if (desired.getBlock() instanceof DoorBlock) {
            return desired.setValue(DoorBlock.HALF, position.getY() > target.getY()
                    ? DoubleBlockHalf.UPPER : DoubleBlockHalf.LOWER);
        }
        if (desired.getBlock() instanceof DoublePlantBlock) {
            return desired.setValue(DoublePlantBlock.HALF, position.getY() > target.getY()
                    ? DoubleBlockHalf.UPPER : DoubleBlockHalf.LOWER);
        }
        return desired;
    }
}