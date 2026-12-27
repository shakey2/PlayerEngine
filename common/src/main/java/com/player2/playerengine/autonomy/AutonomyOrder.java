package com.player2.playerengine.autonomy;

import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.HeroGuardTether;

/** anchor is set for HERO only. */
public record AutonomyOrder(CompanionDefaultState state, String flipId, HeroGuardTether anchor) {}
