package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.player2api.Player2PayerResolution.ApiBillingContext;
import com.player2.playerengine.player2api.utils.Player2SendBound;

/** Single bounded send with the turn's captured billing identity; never retries or resolves a payer. */
public interface DecisionTransport {
    DecisionSendResult send(ApiBillingContext billing, byte[] body, Player2SendBound bound,
                            DecisionAttemptContext ctx);
}
