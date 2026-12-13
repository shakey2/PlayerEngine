package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.MaterialReservationService;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;

/**
 * Light-source items a companion may place by a cold cane site's water source so the water does
 * not freeze. Every entry emits at least 14, so a block three steps from the source still lights
 * it to 11 (vanilla freezes water only at block light 9 or less).
 */
final class SugarCaneLightSupply {
    private static final List<Item> LIGHT_ITEMS = List.of(
            Items.TORCH, Items.LANTERN, Items.JACK_O_LANTERN, Items.SHROOMLIGHT,
            Items.GLOWSTONE, Items.SEA_LANTERN);

    /** Light-placement receipt: an input that was sent is not proof that a light was placed. */
    interface Receipt extends FarmMutationReceipt {
        /** Right-click inputs this child dispatched; placement is proven only by the live block. */
        int inputsSent();
    }

    private SugarCaneLightSupply() {
    }

    /** First carried light item, in preference order, or {@code null} when none is on hand. */
    static Item find(ToIntFunction<Item> freeCount) {
        for (Item item : LIGHT_ITEMS) {
            if (freeCount.applyAsInt(item) >= 1) {
                return item;
            }
        }
        return null;
    }

    /**
     * The one free-inventory count used by both the read-only preflight and the setup root:
     * carried inventory only, minus what the bound reservation authority protects.
     */
    static int freeCount(
            PlayerEngineController controller, MaterialReservationService reservations, Item item) {
        Objects.requireNonNull(controller, "controller");
        return reservations == null
                ? controller.getItemStorage().getItemCountInventoryOnly(item)
                : reservations.freeInventoryOnly(controller, item);
    }

    static boolean isLightItem(Item item) {
        return LIGHT_ITEMS.contains(item);
    }

    /** The light cell may hold one snow layer, which vanilla replaces when the light is placed. */
    static boolean isSingleSnowLayer(BlockState state) {
        return state.is(Blocks.SNOW) && state.getValue(SnowLayerBlock.LAYERS) == 1;
    }

    /** Planner-side twin of {@link #isSingleSnowLayer(BlockState)} over a frozen observation. */
    static boolean isSingleSnowLayer(FarmSiteWorldView.CellObservation facts) {
        String fingerprint = facts.stateFingerprint();
        return fingerprint.startsWith("minecraft:snow|") && fingerprint.endsWith("[layers=1]");
    }

    /** A placed light of this item, standing or wall-mounted (a wall torch maps to the torch item). */
    static boolean isPlacedLight(BlockState state, Item item) {
        return item != null && !state.isAir() && state.getBlock().asItem() == item;
    }
}
