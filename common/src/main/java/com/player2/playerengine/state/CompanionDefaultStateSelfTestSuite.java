package com.player2.playerengine.state;

import com.player2.playerengine.chains.DefaultStateChainSelfTest;
import com.player2.playerengine.commands.SetDefaultStateCommandSelfTest;
import com.player2.playerengine.tasks.state.HeroStateExecutorSelfTest;

/** Single build-wired entry point for non-overlapping default-state contract checks. */
public final class CompanionDefaultStateSelfTestSuite {
    private CompanionDefaultStateSelfTestSuite() {}

    public static void main(String[] args) throws Exception {
        CompanionDefaultStateStoreSelfTest.runAll();
        CompanionDefaultStateServiceSelfTest.runAll();
        DefaultStateChainSelfTest.runAll();
        CompanionStopLifecycleSelfTest.runAll();
        SetDefaultStateCommandSelfTest.runAll();
        com.player2.playerengine.commands.PickupDropsCommandSelfTest.runAll();
        com.player2.playerengine.tasks.agentic.GatherLooseItemsTerminalReconcileSelfTest.runAll();
        HeroStateExecutorSelfTest.runAll();
        HeroGuardStatusProjectionSelfTest.runAll();
        System.out.println("CompanionDefaultStateSelfTestSuite: all checks passed");
    }
}
