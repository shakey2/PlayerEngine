package com.player2.playerengine.player2api.routing;

/**
 * What {@link ModelSuggestionResolver} returns for one pick. Frozen in part 0 so every caller codes
 * against the same type. Disk-log / operator-status data only; never a model-facing surface.
 *
 * @param routing      the routing to send (feature key, suggestion, non-patron suggestion)
 * @param presetId     the effective preset id ({@link #NONE} when no preset applied)
 * @param listIdentity the snapshot's list identity digest (R6; {@link #NONE} when unavailable)
 * @param payerLabel   who pays, for logs and status
 * @param patronColumn true when the patron column was used (confirmed fresh patron snapshot)
 * @param surgeOutcome short surge label for logs/status ({@link #UNAVAILABLE} for the unavailable pick,
 *                     {@link #ROUTING_OFF} when the payer switched model routing off)
 */
public record SuggestionPick(ChatRequestRouting routing, String presetId, String listIdentity, String payerLabel,
        boolean patronColumn, String surgeOutcome) {

    public static final String NONE = "none";
    public static final String UNAVAILABLE = "unavailable";
    public static final String ROUTING_OFF = "routing-off";

    /** Built-in data unavailable (and the part-0 stub): feature key only, no suggestion. */
    public static SuggestionPick unavailable(Player2Feature feature, String payerLabel) {
        return new SuggestionPick(ChatRequestRouting.of(feature, null, null), NONE, NONE,
                payerLabel == null ? SuggestionContext.UNIDENTIFIED_PAYER_LABEL : payerLabel, false, UNAVAILABLE);
    }

    /** The payer switched model routing off: feature key only, no suggestion. */
    public static SuggestionPick routingOff(Player2Feature feature, String payerLabel) {
        return new SuggestionPick(ChatRequestRouting.of(feature, null, null), NONE, NONE,
                payerLabel == null ? SuggestionContext.UNIDENTIFIED_PAYER_LABEL : payerLabel, false, ROUTING_OFF);
    }

    public boolean isRoutingOff() {
        return ROUTING_OFF.equals(surgeOutcome);
    }
}
