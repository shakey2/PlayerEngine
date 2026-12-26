package com.player2.playerengine.containeraccess;

import com.player2.playerengine.util.helpers.ItemHelper;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;

/** The parts of the storage commands' chat lines that the player reads; the AI and the log get {@link ScanReportFormatter}'s English. */
public final class StoragePlayerText {
    private static final String KEY = "message.playerengine.storage.";

    private StoragePlayerText() {}

    public static Component kind(ResolvedContainer rc) {
        return switch (rc == null ? ContainerKind.GENERIC : rc.kind()) {
            case CHEST -> Blocks.CHEST.getName();
            case DOUBLE_CHEST -> Component.translatable("container.chestDouble");
            case TRAPPED_CHEST, DOUBLE_TRAPPED_CHEST -> Blocks.TRAPPED_CHEST.getName();
            case BARREL -> Blocks.BARREL.getName();
            case SHULKER_BOX -> Blocks.SHULKER_BOX.getName();
            case GENERIC -> Component.translatable(KEY + "container");
        };
    }

    public static Component where(ResolvedContainer rc, BlockPos pos) {
        return pos == null ? Component.translatable(KEY + "where_unknown")
                : Component.translatable(KEY + "where", kind(rc), position(pos));
    }

    public static String position(BlockPos pos) {
        return pos.getX() + " " + pos.getY() + " " + pos.getZ();
    }

    /** The item with this id by its own name; text that is no item id stays as it was typed. */
    public static Component item(String displayId) {
        ResourceLocation id = ResourceLocation.tryParse(displayId);
        return id == null ? Component.literal(displayId)
                : BuiltInRegistries.ITEM.getOptional(id).map(ItemHelper::displayName).orElseGet(() -> Component.literal(displayId));
    }

    /** What was moved, e.g. "64 x Dirt, 30 x Oak Planks". */
    public static Component items(List<ScanReportFormatter.EntryOutcome> outcomes) {
        MutableComponent moved = Component.empty();
        for (ScanReportFormatter.EntryOutcome outcome : outcomes) {
            if (outcome.moved() <= 0) continue;
            if (!moved.getSiblings().isEmpty()) moved.append(", ");
            moved.append(Component.translatable("message.playerengine.item.count", outcome.moved(), item(outcome.displayId())));
        }
        return moved.getSiblings().isEmpty() ? Component.translatable(KEY + "nothing") : moved;
    }

    /** Why not everything was moved; {@code taking} when it was moved out of the container. */
    public static Component partialReason(StorageAccessCode code, List<ScanReportFormatter.EntryOutcome> outcomes, boolean taking) {
        if (code == StorageAccessCode.CONTAINER_CHANGED) return reason(code);
        for (ScanReportFormatter.EntryOutcome outcome : outcomes) {
            if (outcome.shortReason().isEmpty()) continue;
            return reason(outcome.shortReason().startsWith("item not allowed") ? StorageAccessCode.ITEM_NOT_ALLOWED
                    : outcome.present() > outcome.moved() ? StorageAccessCode.INSUFFICIENT_SPACE
                    : StorageAccessCode.INSUFFICIENT_ITEMS, taking);
        }
        return reason(StorageAccessCode.CONTAINER_CHANGED);
    }

    /** Names the item too, where the reason is about one; {@code taking} as above. */
    public static Component reason(ScanReportFormatter.EntryFailure failure, boolean taking) {
        Component reason = reason(failure.code(), taking);
        return switch (failure.code()) {
            case INVALID_ITEM_NAME, INSUFFICIENT_ITEMS, INSUFFICIENT_SPACE, ITEM_NOT_ALLOWED -> failure.displayId().isBlank() ? reason
                    : Component.translatable(KEY + "reason_item", reason, item(failure.displayId()));
            default -> reason;
        };
    }

    /** The room that is missing is in the companion's bag when it takes something, else in the container. */
    private static Component reason(StorageAccessCode code, boolean taking) {
        return taking && code == StorageAccessCode.INSUFFICIENT_SPACE ? Component.translatable(KEY + "reason.no_room_in_bag")
                : reason(code);
    }

    public static Component reason(StorageAccessCode code) {
        return Component.translatable(KEY + "reason." + switch (code) {
            case INVALID_ARGUMENT -> "unclear";
            case INVALID_ITEM_NAME -> "unknown_item";
            case INVALID_COUNT -> "bad_count";
            case INVALID_SLOT -> "bad_slot";
            case SLOT_EMPTY -> "slot_empty";
            case SLOT_OCCUPIED -> "slot_taken";
            case INSUFFICIENT_ITEMS -> "too_few";
            case INSUFFICIENT_SPACE -> "no_room";
            case ITEM_NOT_ALLOWED -> "not_allowed";
            case CONTAINER_MISSING -> "missing";
            case CONTAINER_TOO_FAR -> "too_far";
            case CONTAINER_UNREACHABLE -> "unreachable";
            case CONTAINER_UNSUPPORTED -> "unsupported";
            case CONTAINER_CHANGED, OK -> "changed";
        });
    }
}
