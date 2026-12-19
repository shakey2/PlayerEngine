package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.player2api.Player2PayerResolution.ApiBillingContext;
import com.player2.playerengine.player2api.Player2RelayCapabilities;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.utils.LocalAPIDiscovery;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Normative payer matrix (eligibility check 8): a decision is sent only for the account the turn's own chat call is
 * billed to, and only when the mod can tell who that account is. Pure over {@link Input}; {@link #inputFor} derives
 * the input from the turn's captured {@link ApiBillingContext} and never resolves a payer itself.
 */
public final class DecisionPayerMatrix {
    private DecisionPayerMatrix() {
    }

    /** Which hop sends an eligible decision. */
    public enum Route { DIRECT, RELAY }

    /**
     * @param hasBillingKey             {@code billing.billingKey() != null}
     * @param storedToken               {@code billing.useStoredToken()} (absent owner billed by a stored token)
     * @param dedicatedClientProxy      server config: requests are sent from the payer's own client
     * @param relayCapabilityAnnounced  the payer's client announced the bounded-send capability
     * @param localAppRunning           a local Player2 app answers on the sending (server) JVM's machine
     * @param dedicatedServer           {@code server.isDedicatedServer()}
     * @param payerIsSingleplayerOwner  {@code server.isSingleplayerOwner(payer profile)}, the assumed app holder
     */
    public record Input(boolean hasBillingKey, boolean storedToken, boolean dedicatedClientProxy,
                        boolean relayCapabilityAnnounced, boolean localAppRunning, boolean dedicatedServer,
                        boolean payerIsSingleplayerOwner) {
    }

    /** {@code skip == null} means eligible on {@code route}. */
    public record Verdict(@Nullable DecisionOutcome skip, @Nullable Route route) {
        static Verdict eligible(Route route) {
            return new Verdict(null, route);
        }

        static Verdict skip(DecisionOutcome reason) {
            return new Verdict(reason, null);
        }

        public boolean eligible() {
            return skip == null;
        }
    }

    /** The five derived steps of plan §3.2, in order (rows M1-M13). */
    public static Verdict evaluate(Input in) {
        if (!in.hasBillingKey()) {
            return Verdict.skip(DecisionOutcome.NO_PAYER);                 // M12
        }
        if (in.storedToken()) {
            return Verdict.skip(DecisionOutcome.PAYER_ABSENT);             // M9
        }
        if (in.dedicatedClientProxy()) {
            return in.relayCapabilityAnnounced()
                    ? Verdict.eligible(Route.RELAY)                        // M10, M11
                    : Verdict.skip(DecisionOutcome.RELAY_LEGACY_CLIENT);   // M13
        }
        if (in.localAppRunning()) {
            if (in.dedicatedServer()) {
                return Verdict.skip(DecisionOutcome.PAYER_UNCONFIRMED);    // M8
            }
            return in.payerIsSingleplayerOwner()
                    ? Verdict.eligible(Route.DIRECT)                       // M1, M4 with A = host
                    : Verdict.skip(DecisionOutcome.PAYER_UNCONFIRMED);     // M2, M4 otherwise
        }
        return Verdict.eligible(Route.DIRECT);                             // M3, M5, M6, M7
    }

    /** Production input: server proxy flag, announced relay capabilities and local-app discovery on this JVM. */
    public static Input inputFor(@Nullable ApiBillingContext billing) {
        return inputFor(billing, Player2ServerConfigHolder.get().isDedicatedClientProxy(),
                Player2RelayCapabilities::supportsBoundedDecisions, LocalAPIDiscovery::isLocalAppRunning);
    }

    /**
     * Matrix input for the turn's captured billing. Only the online payer's own server is consulted; with no online
     * payer the server flags are irrelevant because steps 1-2 already decide.
     *
     * @param relayCapability {@code Player2RelayCapabilities#supportsBoundedDecisions} (read only on the proxy path)
     * @param localAppRunning {@code LocalAPIDiscovery::isLocalAppRunning} (read only off the proxy path)
     */
    public static Input inputFor(@Nullable ApiBillingContext billing, boolean dedicatedClientProxy,
            Predicate<UUID> relayCapability, BooleanSupplier localAppRunning) {
        boolean hasKey = billing != null && billing.billingKey() != null;
        boolean stored = billing != null && billing.useStoredToken();
        ServerPlayer payer = billing != null ? billing.onlinePayer() : null;
        if (!hasKey || stored || payer == null) {
            return new Input(hasKey, stored, dedicatedClientProxy, false, false, false, false);
        }
        if (dedicatedClientProxy) {
            return new Input(true, false, true, relayCapability.test(payer.getUUID()), false, false, false);
        }
        boolean localApp = localAppRunning.getAsBoolean();
        MinecraftServer server = payer.server;
        boolean dedicated = server == null || server.isDedicatedServer();
        boolean owner = localApp && !dedicated && server.isSingleplayerOwner(payer.getGameProfile());
        return new Input(true, false, false, false, localApp, dedicated, owner);
    }
}
