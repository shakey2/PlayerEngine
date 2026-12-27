package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * Picks the suggested model (and the non-patron suggestion) for one chat request from the payer's preset,
 * the patron column and the UTC surge schedule. Deterministic, offline, one snapshot and at most one clock
 * read per pick (R6; Codex round 1 G1, round 2 R2-1). Logs one INFO line per pick (disk only, R10).
 * A payer with model routing off gets no suggestion at all, only the feature key.
 *
 * <p>Preset choice (R5, no lock): the paying player's saved preset if it is loaded; otherwise the server default
 * ({@code defaultSuggestionPreset}, factory {@code balance-a}), which also covers an unidentified payer; otherwise
 * {@code balance-a} as currently loaded. The patron column is used only for a confirmed fresh patron; the routing
 * always carries the non-patron choice for the single 402 account-switch resend. Surge routing runs last, on both
 * choices, with the same one instant.
 *
 * <p>Nothing here reaches a model surface: preset ids, list identities and payer labels go to the disk log and
 * operator status only.
 */
public final class ModelSuggestionResolver {
    private static final Logger LOGGER = LogManager.getLogger();

    private ModelSuggestionResolver() {
    }

    /** Why a preset was used, for status text (R5, R10). */
    public enum SelectionReason {
        /** The paying player's saved preset is loaded and was used. */
        PLAYER_CHOICE,
        /** The player left it on "server default" and the server default is loaded. */
        SERVER_DEFAULT,
        /** The payer could not be identified, so the server default (loaded) was used. */
        UNIDENTIFIED_PAYER,
        /** The player's saved preset is not loaded; the server default (loaded) was used. */
        PLAYER_PRESET_NOT_LOADED,
        /** The server default is not loaded either; {@code balance-a} as currently loaded was used. */
        SERVER_DEFAULT_NOT_LOADED
    }

    /**
     * Which preset was asked for, which one was used and why.
     *
     * @param requestedId     the paying player's saved preset ({@link SuggestionContext#SERVER_DEFAULT} when they
     *                        have none, or when the payer is unidentified)
     * @param serverDefaultId the server default at selection time
     * @param usedId          the loaded preset that applies
     */
    public record PresetSelection(String requestedId, String serverDefaultId, String usedId, SelectionReason reason) {
    }

    /** Production convenience: captures {@link ModelSuggestionStore#snapshot()} once, uses {@link Clock#systemUTC()}. */
    public static SuggestionPick resolve(Player2Feature feature, SuggestionContext ctx) {
        return resolve(feature, ctx, ModelSuggestionStore.snapshot(), Clock.systemUTC());
    }

    /** Reads {@code clock} exactly once (unreadable ⇒ {@code null}, no surge switch) and delegates. */
    public static SuggestionPick resolve(Player2Feature feature, SuggestionContext ctx,
            ModelSuggestionStore.SuggestionSnapshot snapshot, Clock clock) {
        return resolve(feature, ctx, snapshot, SurgeRouter.readClock(clock));
    }

    /**
     * Pure seam: everything from the one {@code snapshot} and the one {@code now} ({@code null} = clock
     * unreadable). Callers passing a literal null must cast: {@code (Instant) null}.
     */
    public static SuggestionPick resolve(Player2Feature feature, SuggestionContext ctx,
            ModelSuggestionStore.SuggestionSnapshot snapshot, @Nullable Instant now) {
        Objects.requireNonNull(feature, "feature");
        String payerLabel = ctx != null ? ctx.payerLabel() : null;
        // The payer's switch comes first: with routing off no preset is read and nothing is suggested.
        if (ctx != null && !ctx.modelRouting()) {
            LOGGER.info("Player2 suggestion pick: feature={} reason=ROUTING_OFF payer={}", feature.key(), payerLabel);
            return SuggestionPick.routingOff(feature, payerLabel);
        }
        if (ctx == null || snapshot == null || snapshot.state() != ModelSuggestionStore.State.READY) {
            return SuggestionPick.unavailable(feature, payerLabel);
        }
        PresetSelection selection = selectPreset(ctx, snapshot, serverDefaultPresetId());
        SuggestionPreset preset = selection == null ? null : snapshot.preset(selection.usedId());
        if (preset == null) {
            return SuggestionPick.unavailable(feature, payerLabel);
        }
        if (selection.reason() == SelectionReason.SERVER_DEFAULT_NOT_LOADED) {
            warnServerDefaultNotLoaded(selection.serverDefaultId(), snapshot.listIdentity());
        }

        SuggestionPreset.Choice choice = preset.choice(feature);
        // An unidentified payer always gets the non-patron choice, however the context was built.
        boolean patronColumn = ctx.payerUuid() != null && ctx.confirmedPatron();
        SurgeSchedule schedule = snapshot.schedule();
        SurgeRouter.Applied selected = SurgeRouter.evaluate(choice.select(patronColumn), schedule, ctx.surgeRouting(), now);
        // The single 402 resend after an account switch uses the non-patron choice; same instant, same schedule.
        String nonPatronSuggestion = patronColumn
                ? SurgeRouter.apply(choice.nonPatron(), schedule, ctx.surgeRouting(), now)
                : selected.suggestion();
        ChatRequestRouting routing = ChatRequestRouting.of(feature, selected.suggestion(), nonPatronSuggestion);
        SuggestionPick pick = new SuggestionPick(routing, preset.id(), snapshot.listIdentity(), payerLabel,
                patronColumn, selected.outcome());
        LOGGER.info("Player2 suggestion pick: feature={} preset={} asked={} reason={} list={} payer={} column={}"
                        + " suggested={} nonPatron={} surge={}",
                feature.key(), preset.id(), selection.requestedId(), selection.reason(), snapshot.listIdentity(),
                payerLabel, patronColumn ? "patron" : "non-patron", selected.suggestion(), nonPatronSuggestion,
                selected.outcome());
        return pick;
    }

    /**
     * R5: the paying player's saved preset if loaded, else the server default if loaded, else {@code balance-a} as
     * loaded. Returns {@code null} only when none of those is loaded (cannot happen for a READY snapshot).
     * Used by {@code suggestions status} to say what was asked for, what is used and why.
     */
    public static @Nullable PresetSelection selectPreset(SuggestionContext ctx,
            ModelSuggestionStore.SuggestionSnapshot snapshot, String serverDefaultId) {
        String requested = SuggestionContext.SERVER_DEFAULT;
        if (ctx.payerUuid() != null && ctx.savedPresetId() != null && !ctx.savedPresetId().isBlank()) {
            requested = ctx.savedPresetId();
        }
        boolean wantsServerDefault = SuggestionContext.SERVER_DEFAULT.equals(requested);
        if (!wantsServerDefault && snapshot.isLoaded(requested)) {
            return new PresetSelection(requested, serverDefaultId, requested, SelectionReason.PLAYER_CHOICE);
        }
        if (snapshot.isLoaded(serverDefaultId)) {
            SelectionReason reason = !wantsServerDefault ? SelectionReason.PLAYER_PRESET_NOT_LOADED
                    : ctx.payerUuid() == null ? SelectionReason.UNIDENTIFIED_PAYER : SelectionReason.SERVER_DEFAULT;
            return new PresetSelection(requested, serverDefaultId, serverDefaultId, reason);
        }
        if (snapshot.isLoaded(ModelSuggestionStore.FALLBACK_PRESET_ID)) {
            return new PresetSelection(requested, serverDefaultId, ModelSuggestionStore.FALLBACK_PRESET_ID,
                    SelectionReason.SERVER_DEFAULT_NOT_LOADED);
        }
        return null;
    }

    private static volatile String lastServerDefaultWarning = "";

    /** One WARN per (missing server default, list identity), so managers see it without a line per request. */
    private static void warnServerDefaultNotLoaded(String serverDefaultId, String listIdentity) {
        String key = serverDefaultId.length() > 64 ? serverDefaultId.substring(0, 64) : serverDefaultId;
        key = key + "@" + listIdentity;
        if (!key.equals(lastServerDefaultWarning)) {
            lastServerDefaultWarning = key;
            LOGGER.warn("Player2 suggestions: the server default preset '{}' is not loaded; using '{}' as loaded.",
                    key.substring(0, key.lastIndexOf('@')), ModelSuggestionStore.FALLBACK_PRESET_ID);
        }
    }

    /** The server's {@code defaultSuggestionPreset} as saved (factory {@code balance-a}); never validated here. */
    public static String serverDefaultPresetId() {
        String value = Player2ServerConfigHolder.get().getDefaultSuggestionPreset();
        return value == null || value.isBlank() ? ModelSuggestionStore.FALLBACK_PRESET_ID : value;
    }
}
