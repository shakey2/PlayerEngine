package com.player2.playerengine.enchanting.session;

import com.player2.playerengine.enchanting.EnchantingOffer;
import com.player2.playerengine.enchanting.EnchantingOfferRow;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Pattern;
import net.minecraft.network.chat.Component;

/**
 * The bounded, dual-audience vocabulary for the enchanting session.
 *
 * <p>Player text is always a translation key.  Model text is deliberately a
 * separate, curated English template and never contains a component, an
 * exception, a log line, NBT, or an unbounded value.</p>
 */
public final class EnchantingOutcome {
    public static final int OFFER_MODEL_MAX_UTF8_BYTES = 1024;
    public static final int OUTCOME_MODEL_MAX_UTF8_BYTES = 512;
    public static final int CLUE_RESOURCE_ID_MAX_ASCII_CHARS = 128;
    public static final Pattern OFFER_TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_-]{22}");

    private EnchantingOutcome() {
    }

    public enum Kind {
        PREVIEW_READY,
        NO_TABLE,
        TABLE_CHANGED,
        NO_ITEM,
        NO_ROWS,
        STATE_UNAVAILABLE,
        DISPATCH_FAILED,
        BUSY,
        OFFER_EXPIRED,
        OFFER_INVALID,
        CHOOSE_SYNTAX_INVALID,
        ROW_UNAVAILABLE,
        INSUFFICIENT_LEVEL,
        INSUFFICIENT_FUEL,
        NO_RESULT_SPACE,
        ITEM_REJECTED,
        RESUMED,
        CANCELLED,
        RECOVERY_PENDING,
        COMMITTED,
        COMMITTED_VISUAL_DEGRADED
    }

    /** Independent bounded output pair; neither representation is derived from the other. */
    public record Message(Kind kind, Component player, String model) {
        public Message {
            kind = Objects.requireNonNull(kind, "kind");
            player = Objects.requireNonNull(player, "player");
            model = boundedModel(model);
        }
    }

    public static Message message(Kind kind) {
        return message(kind, 0, 0, 0);
    }

    public static Message message(Kind kind, int row) {
        return message(kind, row, 0, 0);
    }

    public static Message message(Kind kind, int row, int required) {
        return message(kind, row, required, row);
    }

    /**
     * Builds a terminal outcome using only frozen bounded integers.  The row is
     * validated before it can become either player or model text.
     */
    public static Message message(Kind kind, int row, int required, int charge) {
        Objects.requireNonNull(kind, "kind");
        if (row < 0 || row > 3 || required < 0 || charge < 0 || charge > 3) {
            throw new IllegalArgumentException("outcome arguments are outside the bounded contract");
        }
        String key;
        String model;
        Object[] playerArgs;
        switch (kind) {
            case PREVIEW_READY -> {
                key = "message.playerengine.enchant.preview.ready";
                model = "Enchanting preview is ready; the bounded three-row offer was delivered.";
                playerArgs = new Object[0];
            }
            case NO_TABLE -> {
                key = "message.playerengine.enchant.no_table";
                model = "Enchanting preview failed: no reachable enchanting table.";
                playerArgs = new Object[0];
            }
            case TABLE_CHANGED -> {
                key = "message.playerengine.enchant.table_changed";
                model = "Enchanting failed: the frozen table changed or became unreachable; nothing was spent. Run enchant_preview again.";
                playerArgs = new Object[0];
            }
            case NO_ITEM -> {
                key = "message.playerengine.enchant.no_item";
                model = "Enchanting preview failed: the exact main-hand item is missing, changed, or not enchantable.";
                playerArgs = new Object[0];
            }
            case NO_ROWS -> {
                key = "message.playerengine.enchant.no_rows";
                model = "Enchanting preview completed: all three table rows are unavailable for the exact main-hand item.";
                playerArgs = new Object[0];
            }
            case STATE_UNAVAILABLE -> {
                key = "message.playerengine.enchant.state_unavailable";
                model = "Enchanting failed: companion experience or inventory state is unavailable; nothing was spent.";
                playerArgs = new Object[0];
            }
            case DISPATCH_FAILED -> {
                key = "message.playerengine.enchant.dispatch_failed";
                model = "Enchanting offer delivery failed before dispatch; no offer remains active.";
                playerArgs = new Object[0];
            }
            case BUSY -> {
                key = "message.playerengine.enchant.busy";
                model = "Enchanting rejected: another choice is being applied or durably recovered.";
                playerArgs = new Object[0];
            }
            case OFFER_EXPIRED -> {
                key = "message.playerengine.enchant.offer_expired";
                model = "Enchanting choice rejected: the 6000-server-tick (about five-minute) offer expired. Run enchant_preview again.";
                playerArgs = new Object[0];
            }
            case OFFER_INVALID -> {
                key = "message.playerengine.enchant.offer_invalid";
                model = "Enchanting choice rejected: the token is not current or the exact item in its frozen slot, table context, enchantment seed, registry/reload state, companion body, or server no longer matches. Run enchant_preview again.";
                playerArgs = new Object[0];
            }
            case CHOOSE_SYNTAX_INVALID -> {
                key = "message.playerengine.enchant.choose_syntax_invalid";
                model = "Enchanting choice syntax is invalid. Use enchant_choose <offer_token> <row_1_to_3> and copy the exact token from the current enchanting offer.";
                playerArgs = new Object[0];
            }
            case ROW_UNAVAILABLE -> {
                requireRow(row);
                key = "message.playerengine.enchant.row_unavailable";
                model = "Enchanting choice rejected: no enchantment offer was generated for row " + row
                        + "; this is not an XP or Lapis Lazuli shortage, and nothing was spent.";
                playerArgs = new Object[]{row};
            }
            case INSUFFICIENT_LEVEL -> {
                requireRow(row);
                key = "message.playerengine.enchant.insufficient_level";
                model = "Enchanting choice rejected: row " + row + " requires companion level " + required + "; nothing was spent.";
                playerArgs = new Object[]{required, row};
            }
            case INSUFFICIENT_FUEL -> {
                requireRow(row);
                key = "message.playerengine.enchant.insufficient_fuel";
                model = "Enchanting choice rejected: row " + row + " requires " + charge + " Lapis Lazuli; nothing was spent.";
                playerArgs = new Object[]{charge, row};
            }
            case NO_RESULT_SPACE -> {
                key = "message.playerengine.enchant.no_result_space";
                model = "Enchanting choice rejected: the companion inventory has no legal final slot for one result; nothing was spent.";
                playerArgs = new Object[0];
            }
            case ITEM_REJECTED -> {
                key = "message.playerengine.enchant.item_rejected";
                model = "Enchanting choice failed: the item application hook rejected or returned an invalid result; nothing was spent.";
                playerArgs = new Object[0];
            }
            case RESUMED -> {
                key = "message.playerengine.enchant.resumed";
                model = "Enchanting was temporarily interrupted and resumed against the same offer.";
                playerArgs = new Object[0];
            }
            case CANCELLED -> {
                key = "message.playerengine.enchant.cancelled";
                model = "Enchanting was cancelled before commit; nothing was spent.";
                playerArgs = new Object[0];
            }
            case RECOVERY_PENDING -> {
                key = "message.playerengine.enchant.recovery_pending";
                model = "Enchanting is durably committed and Player2NPC recovery is completing the saved after-state.";
                playerArgs = new Object[0];
            }
            case COMMITTED -> {
                requireRow(row);
                key = "message.playerengine.enchant.committed";
                model = "Enchanting committed: row " + row + "; spent " + charge + " levels and " + charge + " Lapis Lazuli; enchanted one item.";
                playerArgs = new Object[]{row};
            }
            case COMMITTED_VISUAL_DEGRADED -> {
                key = "message.playerengine.enchant.committed_visual_degraded";
                model = "Enchanting committed, but presentation degraded: table animation or sound may be missing.";
                playerArgs = new Object[0];
            }
            default -> throw new AssertionError(kind);
        }
        return new Message(kind, Component.translatable(key, playerArgs), model);
    }

    /**
     * Formats the exact bounded offer block. Hidden candidate/result lists and
     * all item data stay server-side.
     */
    public static String offerPayload(String token, EnchantingOffer offer, java.util.UUID receiptId) {
        Objects.requireNonNull(offer, "offer");
        if (token == null || !OFFER_TOKEN_PATTERN.matcher(token).matches()) {
            throw new IllegalArgumentException("offer token must be exactly 22 base64url characters");
        }
        Objects.requireNonNull(receiptId, "receiptId");
        StringBuilder text = new StringBuilder(1024);
        text.append("Offer ").append(token).append("; exact frozen-slot item.\n")
                .append("Fuel=Lapis Lazuli.\n")
                .append("TTL=6000 server ticks (~5 min) post-publish; gestures/slot drift don't expire; item stays there.\n");
        for (EnchantingOfferRow row : offer.rows()) {
            String clue = sanitizeClue(row.clueResourceId());
            if (!row.generated()) {
                text.append(row.row()).append(": no offer was generated; claimable=no\n");
                continue;
            }
            int level = offer.previewExperienceLevel();
            int fuel = offer.previewFuelUnits();
            int requiredLevel = Math.max(row.displayedMinimum(), row.charge());
            text.append(row.row())
                    .append(": need=").append(requiredLevel)
                    .append("; pay=").append(row.charge()).append("lvl+")
                    .append(row.charge()).append("lapis; clue=")
                    .append(clue).append(' ').append(row.clueLevel())
                    .append("; have=").append(level).append("lvl ")
                    .append(level >= requiredLevel ? "ok" : "missing")
                    .append(',').append(fuel).append("fuel ")
                    .append(fuel >= row.charge() ? "ok" : "missing")
                    .append("; claimable=yes\n");
        }
        text.append("Choose: enchant_choose ").append(token)
                .append(" <row_1_to_3>; copy token; resources rechecked on apply.");
        return boundedOffer(text.toString());
    }

    private static String sanitizeClue(String value) {
        if (value == null || value.length() > CLUE_RESOURCE_ID_MAX_ASCII_CHARS) return "unavailable";
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7e) return "unavailable";
        }
        return value;
    }

    public static String boundedOffer(String value) {
        Objects.requireNonNull(value, "offer");
        if (utf8Length(value) > OFFER_MODEL_MAX_UTF8_BYTES) {
            throw new IllegalArgumentException("offer exceeds 1024 UTF-8 bytes");
        }
        return value;
    }

    public static String boundedModel(String value) {
        Objects.requireNonNull(value, "model");
        if (utf8Length(value) > OUTCOME_MODEL_MAX_UTF8_BYTES) {
            throw new IllegalArgumentException("outcome exceeds 512 UTF-8 bytes");
        }
        return value;
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static void requireRow(int row) {
        if (row < 1 || row > 3) throw new IllegalArgumentException("row must be 1..3");
    }
}
