package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.player2api.JoulesCache;
import com.player2.playerengine.player2api.Player2NpcInitiatorUuidResolve;
import com.player2.playerengine.player2api.Player2NpcOwnerSettingsReader;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2PayerMode;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.UUID;
import java.util.function.BiFunction;

/**
 * Payer inputs for one suggestion pick. Carries payer data only: it never looks up presets and there is no
 * preset lock (the paying player's preset always applies). Built once per request from the captured
 * billing and the Joules snapshot that {@link JoulesCache#maybeRefresh} returned for that billing.
 *
 * <p>{@link #from(Path, Player2PayerResolution.ApiBillingContext, JoulesCache.JoulesSnapshot, BudgetThresholds)}
 * reads the payer's two routing settings with the Path-based
 * {@link Player2NpcOwnerSettingsReader#routingSettings(Path, UUID)} (by UUID, never by a name lookup). With no
 * payer UUID or no world root the defaults apply without touching any server; an unreadable settings file also gives
 * the defaults, flagged {@code settingsUnreadable}, with model routing off, and is never rewritten. A stored-token
 * payer without a UUID is looked up by name in the server's name list for the routing switch only.
 *
 * @param payerUuid          the payer's UUID ({@code billing.payerUuid()}), or {@code null} when unidentified
 * @param payerLabel         who pays, for logs and status (never a model surface)
 * @param payerMode          the server payer mode at capture time
 * @param confirmedPatron    {@link JoulesCache#isConfirmedPatron} for the captured snapshot; always {@code false}
 *                           for an unidentified payer, who gets the non-patron choice even when the snapshot of the
 *                           stored token's account shows a patron
 * @param savedPresetId      the payer's saved {@code suggestionPreset} as read ({@link #SERVER_DEFAULT} when
 *                           unidentified, no world root, missing or unreadable)
 * @param surgeRouting       the payer's saved {@code surgeRouting} as read ({@code true} by default)
 * @param settingsUnreadable true when the payer's settings file exists but could not be read
 * @param modelRouting       the payer's {@code modelRouting} switch ({@code true} = routing on)
 */
public record SuggestionContext(@Nullable UUID payerUuid, String payerLabel, Player2PayerMode payerMode,
        boolean confirmedPatron, String savedPresetId, boolean surgeRouting, boolean settingsUnreadable,
        boolean modelRouting) {

    /** Player setting key in {@code owners/<uuid>/user-settings.json} (plain key). */
    public static final String KEY_SUGGESTION_PRESET = "suggestionPreset";
    /** Player setting key in {@code owners/<uuid>/user-settings.json} (plain key). */
    public static final String KEY_SURGE_ROUTING = "surgeRouting";
    /** Reserved player-side value meaning "use the server's {@code defaultSuggestionPreset}". */
    public static final String SERVER_DEFAULT = "server_default";
    /** Label used when the payer can't be identified. */
    public static final String UNIDENTIFIED_PAYER_LABEL = "unidentified";

    /**
     * The payer's two routing settings as read from disk. Workstream C's
     * {@code Player2NpcOwnerSettingsReader.routingSettings(Path, UUID)} returns this type.
     *
     * @param suggestionPreset missing, blank or not a string ⇒ {@link #SERVER_DEFAULT}; any other string as written
     * @param surgeRouting     missing or invalid ⇒ {@code true}
     * @param unreadable       malformed/unreadable file ⇒ defaults with {@code true} and routing off (file never
     *                         rewritten)
     * @param modelRouting     the {@code modelRouting} switch ({@code true} = routing on)
     */
    public record RoutingSettings(String suggestionPreset, boolean surgeRouting, boolean unreadable,
            boolean modelRouting) {
        public static RoutingSettings defaults() {
            return new RoutingSettings(SERVER_DEFAULT, true, false, true);
        }

        public static RoutingSettings unreadableDefaults() {
            // Whether the player had routing off can't be known, so nothing is suggested.
            return new RoutingSettings(SERVER_DEFAULT, true, true, false);
        }
    }

    /** Production entry point; {@code worldRoot} comes from {@code Player2APIService#settingsWorldRoot}. */
    public static SuggestionContext from(@Nullable Path worldRoot, Player2PayerResolution.ApiBillingContext billing,
            @Nullable JoulesCache.JoulesSnapshot joulesSnap, BudgetThresholds thresholds) {
        return from(worldRoot, billing, joulesSnap, thresholds,
                (root, uuid) -> Player2NpcOwnerSettingsReader.routingSettings(root, uuid));
    }

    /**
     * Test seam: same as {@link #from(Path, Player2PayerResolution.ApiBillingContext, JoulesCache.JoulesSnapshot,
     * BudgetThresholds)} with an explicit settings reader. The reader is called only when {@code worldRoot} is
     * non-null and the payer is identified, or is a stored sign-in whose name the server's name list knows; a reader
     * exception gives {@link RoutingSettings#unreadableDefaults()}.
     */
    public static SuggestionContext from(@Nullable Path worldRoot, Player2PayerResolution.ApiBillingContext billing,
            @Nullable JoulesCache.JoulesSnapshot joulesSnap, BudgetThresholds thresholds,
            BiFunction<Path, UUID, RoutingSettings> settingsReader) {
        UUID payerUuid = billing != null ? billing.payerUuid() : null;
        RoutingSettings settings = RoutingSettings.defaults();
        if (payerUuid != null && worldRoot != null && settingsReader != null) {
            settings = read(settingsReader, worldRoot, payerUuid);
        }
        boolean modelRouting = settings.modelRouting();
        // A saved sign-in without a UUID: only its routing switch is looked up. The payer stays unidentified, so the
        // preset and price column don't change. A name the server never saw has no switch here.
        if (payerUuid == null && billing != null && billing.useStoredToken() && worldRoot != null
                && settingsReader != null) {
            UUID named = Player2NpcInitiatorUuidResolve.lookupUuidFromServerUsernameCache(worldRoot,
                    billing.storedTokenUsername());
            if (named != null) {
                modelRouting = read(settingsReader, worldRoot, named).modelRouting();
            }
        }
        String savedPreset = settings.suggestionPreset() == null || settings.suggestionPreset().isBlank()
                ? SERVER_DEFAULT : settings.suggestionPreset();
        // An unidentified payer gets the non-patron choice, even when the stored token's account is a fresh patron.
        boolean patron = payerUuid != null && JoulesCache.isConfirmedPatron(joulesSnap, thresholds);
        return new SuggestionContext(payerUuid, payerLabel(billing), Player2ServerConfigHolder.get().getPayerMode(),
                patron, savedPreset, settings.surgeRouting(),
                settings.unreadable(), modelRouting);
    }

    /** One settings read: no answer means the defaults, a failing reader the unreadable defaults. */
    private static RoutingSettings read(BiFunction<Path, UUID, RoutingSettings> settingsReader, Path worldRoot,
            UUID owner) {
        try {
            RoutingSettings read = settingsReader.apply(worldRoot, owner);
            return read != null ? read : RoutingSettings.defaults();
        } catch (RuntimeException e) {
            return RoutingSettings.unreadableDefaults();
        }
    }

    /** Log/status label for the payer: online player name, {@code token:<username>}, or {@link #UNIDENTIFIED_PAYER_LABEL}. */
    public static String payerLabel(@Nullable Player2PayerResolution.ApiBillingContext billing) {
        if (billing == null) {
            return UNIDENTIFIED_PAYER_LABEL;
        }
        if (billing.onlinePayer() != null) {
            return billing.onlinePayer().getName().getString();
        }
        if (billing.useStoredToken()) {
            return "token:" + billing.storedTokenUsername();
        }
        return UNIDENTIFIED_PAYER_LABEL;
    }
}
