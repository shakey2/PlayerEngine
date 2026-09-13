package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticRecoveryPlanValidationSelfTest;
import com.player2.playerengine.agentic.MaterialReservationServiceSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.CashInLiveReconciliationSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.ColdStartRecoveryManagerSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.ExactCustodyTransferSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.FrozenFurnaceCustodyGateSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftCustodyTransferLineageSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.LiveTaskRecoveryBridgeSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftDurableReservationFactorySelfTest;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftChainResumeRuntimePortActiveTickSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftChainResumeRuntimePortDebitAttachmentSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.OperationLifecycleQueueSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.RecoveryStatusTransitionSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.RecoveryServerRuntimeRegistrySelfTest;
import com.player2.playerengine.agentic.resume.minecraft.RetainedTerminalClaimReleaseSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutorSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.ShutdownLifecycleSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.TerminalReceiptMarkerReconcilerSelfTest;
import com.player2.playerengine.chains.UserTaskChainSelfTest;
import com.player2.playerengine.commands.ChainTicketCommandSelfTest;
import com.player2.playerengine.commands.RecoveryPilotRuntimeSelfTest;
import com.player2.playerengine.executor.TaskStepExecutorAdapterSelfTest;
import com.player2.playerengine.player2api.ConversationHistoryRetentionSelfTest;
import com.player2.playerengine.tasks.base.TransientTaskResumeSelfTest;
import com.player2.playerengine.tasks.cooking.ExactInventoryCreditTransferSelfTest;
import com.player2.playerengine.tasks.cooking.FuelPlannerSelfTest;
import com.player2.playerengine.tasks.entity.GiveItemToPlayerTaskSelfTest;

/** Build-wired entry point for deterministic durable task-chain recovery checks. */
public final class TaskChainRecoverySelfTestSuite {

    private TaskChainRecoverySelfTestSuite() {}

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("TaskChainRecoverySelfTestSuite: all checks passed");
    }

    public static void runAll() throws Exception {
        RecoveryContractSelfTest.runAll();
        SchematicBuildRecoveryRuntimeSelfTest.runAll();
        SchematicBuildKeyedStepExecutorSelfTest.runAll();
        EllieGPSRecoveryScopeSelfTest.runAll();
        RecoveryBudgetPolicySelfTest.runAll();
        RecoveryPropertySequenceSelfTest.runAll();
        RecoveryProtocolEquivalenceSelfTest.runAll();
        RecoveryFaultMatrixSelfTest.runAll();
        PilotRecoveryStepContractsSelfTest.runAll();
        ChainTicketTransitionSelfTest.runAll();
        ChainTicketOwnershipSelfTest.runAll();
        ChainTicketStoreSelfTest.runAll();
        TicketWriteBarrierSelfTest.runAll();
        ChainResumeCoordinatorSelfTest.runAll();
        OperationLifecycleQueueSelfTest.runAll();
        ShutdownLifecycleSelfTest.runAll();
        ColdStartRecoveryManagerSelfTest.runAll();
        RecoveryServerRuntimeRegistrySelfTest.runAll();
        ClaimAllocatorSelfTest.runAll();
        DurableStepActivationIntegrationSelfTest.runAll();
        DurableClaimSnapshotAdapterSelfTest.runAll();
        RecoveryPlannerSelfTest.runAll();
        RecoveryFeedbackReceiptLedgerSelfTest.runAll();
        FurnaceExperienceSettlementRecoverySelfTest.runAll();
        TicketOutboxDispatcherSelfTest.runAll();
        ConversationHistoryRetentionSelfTest.runAll();
        RecoveryPilotAdapterSelfTest.runAll();
        CashInLiveReconciliationSelfTest.runAll();
        ExactCustodyTransferSelfTest.runAll();
        FrozenFurnaceCustodyGateSelfTest.runAll();
        LiveTaskRecoveryBridgeSelfTest.runAll();
        com.player2.playerengine.tasks.agentic.MinePathMaterialSelfTest.runAll();
        MinecraftDurableReservationFactorySelfTest.runAll();
        MinecraftChainResumeRuntimePortActiveTickSelfTest.runAll();
        MinecraftChainResumeRuntimePortDebitAttachmentSelfTest.runAll();
        RecoveryStatusTransitionSelfTest.runAll();
        RetainedTerminalClaimReleaseSelfTest.runAll();
        CustodyTransferJournalCodecSelfTest.runAll();
        MinecraftCustodyTransferLineageSelfTest.runAll();
        TerminalReceiptMarkerReconcilerSelfTest.runAll();
        MaterialReservationServiceSelfTest.runAll();
        ExactInventoryCreditTransferSelfTest.runAll();
        FuelPlannerSelfTest.runAll();
        AgenticRecoveryPlanValidationSelfTest.runAll();
        ChainTicketCommandSelfTest.runAll();
        RecoveryPilotRuntimeSelfTest.runAll();
        TaskStepExecutorAdapterSelfTest.runAll();
        TransientTaskResumeSelfTest.runAll();
        UserTaskChainSelfTest.runAll();
        GiveItemToPlayerTaskSelfTest.runAll();
    }
}
