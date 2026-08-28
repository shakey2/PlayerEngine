package com.player2.playerengine.agentic.elliegps;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.AiConversationFeedback;
import java.util.EnumSet;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.network.chat.Component;

/** Reports typed non-command EllieGPS route failures to the player and model exactly once. */
public final class EllieGPSRouteFailureReporter {
    private static final Map<PlayerEngineController, EnumSet<EllieGPSRouter.RouteReason>> REPORTED =
            new WeakHashMap<>();
    private static final int MAX_MODEL_PHRASE_CHARS = 256;

    private EllieGPSRouteFailureReporter() {
    }

    public static void reportOnce(
            PlayerEngineController controller, EllieGPSRouter.RouteResult route) {
        if (controller == null || route == null || route.available() || route.reason() == null) {
            return;
        }
        synchronized (REPORTED) {
            EnumSet<EllieGPSRouter.RouteReason> reasons = REPORTED.computeIfAbsent(
                    controller, ignored -> EnumSet.noneOf(EllieGPSRouter.RouteReason.class));
            if (!reasons.add(route.reason())) return;
        }
        String playerKey = route.playerTranslationKey();
        String modelPhrase = route.modelPhrase();
        if (playerKey == null || playerKey.isBlank()
                || modelPhrase == null || modelPhrase.isBlank()) return;
        if (modelPhrase.length() > MAX_MODEL_PHRASE_CHARS) {
            modelPhrase = modelPhrase.substring(0, MAX_MODEL_PHRASE_CHARS);
        }
        controller.reportAgenticProgress(Component.translatable(playerKey), true);
        AiConversationFeedback.enqueueInfo(controller, modelPhrase);
    }
}
