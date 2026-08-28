package com.player2.playerengine.enchanting;

import java.util.Objects;

/** One bounded, model-safe visible row; hidden result data stays server-side. */
public record EnchantingOfferRow(
        int row,
        int displayedMinimum,
        int charge,
        boolean selectable,
        String clueResourceId,
        int clueLevel,
        EnchantingHiddenDigest hiddenDigest
) {
    public EnchantingOfferRow {
        if (row < 1 || row > 3) {
            throw new IllegalArgumentException("row must be in [1,3]");
        }
        if (displayedMinimum < 0) {
            throw new IllegalArgumentException("displayedMinimum must be non-negative");
        }
        if (charge != row) {
            throw new IllegalArgumentException("charge must equal row");
        }
        clueResourceId = Objects.requireNonNull(clueResourceId, "clueResourceId");
        if (clueResourceId.length() > 128 || !isAscii(clueResourceId)) {
            throw new IllegalArgumentException("clueResourceId must be <=128 ASCII characters");
        }
        if (clueLevel < -1) {
            throw new IllegalArgumentException("clueLevel must be -1 or positive");
        }
        hiddenDigest = Objects.requireNonNull(hiddenDigest, "hiddenDigest");
        if (selectable && (clueResourceId.equals("unavailable") || clueLevel < 0)) {
            throw new IllegalArgumentException("selectable rows need a clue");
        }
    }

    public static EnchantingOfferRow unavailable(
            int row,
            int displayedMinimum,
            EnchantingHiddenDigest hiddenDigest) {
        return new EnchantingOfferRow(row, displayedMinimum, row, false, "unavailable", -1, hiddenDigest);
    }

    /** True when vanilla generated a clue for this row, regardless of current XP or lapis. */
    public boolean generated() {
        return !"unavailable".equals(clueResourceId) && clueLevel >= 0;
    }

    private static boolean isAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }
}
