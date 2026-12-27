package com.player2.playerengine.gate;

import com.player2.playerengine.memory.AuxiliaryWork;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The public work gate (mod backlog M12): with nothing installed (every public build) each hook allows the work and
 * does nothing, exactly as the engine behaved with no capture running; an installed feature is consulted by every
 * hook, and the memory work tracker follows it. The staging-only capture self-tests drive the real chat, model,
 * command and memory paths through this gate.
 */
public final class CompanionWorkGateSelfTest {
    private CompanionWorkGateSelfTest() {
    }

    public static void main(String[] args) {
        defaultsAllowEverything();
        installedHooksAreConsulted();
        auxiliaryWorkFollowsTheGate();
        publicBuildHasNoStagingEntry();
        System.out.println("CompanionWorkGateSelfTest: all checks passed");
    }

    private static void defaultsAllowEverything() {
        CompanionWorkGate.install(null);
        check(CompanionWorkGate.isDefault(), "defaults in place");
        check(CompanionWorkGate.allowsOrdinaryWork((com.player2.playerengine.player2api.AgentConversationData) null),
                "ordinary work allowed (conversation)");
        check(CompanionWorkGate.allowsOrdinaryWork((com.player2.playerengine.PlayerEngineController) null),
                "ordinary work allowed (controller)");
        check(CompanionWorkGate.allowsInFlightWork((com.player2.playerengine.player2api.AgentConversationData) null),
                "in-flight work allowed (conversation)");
        check(CompanionWorkGate.allowsInFlightWork((com.player2.playerengine.PlayerEngineController) null),
                "in-flight work allowed (controller)");
        check(!CompanionWorkGate.redispatchOnServerThread(null, () -> {
            throw new AssertionError("no hop by default");
        }), "no server-thread hop (message)");
        check(!CompanionWorkGate.redispatchOnServerThread(null, List.of(), () -> {
            throw new AssertionError("no hop by default");
        }), "no server-thread hop (routed)");
        check(!CompanionWorkGate.admitsOnThisThread(), "no chat admission by default");
        check(CompanionWorkGate.admitChat(null, "x", List.of(), d -> true, List.of())
                == CompanionWorkGate.ChatAdmission.DELIVER, "chat delivered by default");
        CompanionWorkGate.onServerTick();
        CompanionWorkGate.onBodyRemoved(UUID.randomUUID());
    }

    private static void installedHooksAreConsulted() {
        AtomicInteger calls = new AtomicInteger();
        CompanionWorkGate.install(new CompanionWorkGate.Hooks() {
            @Override
            public boolean allowsInFlightWork(com.player2.playerengine.PlayerEngineController mod) {
                calls.incrementAndGet();
                return false;
            }

            @Override
            public boolean admitsOnThisThread() {
                calls.incrementAndGet();
                return true;
            }

            @Override
            public void onServerTick() {
                calls.incrementAndGet();
            }
        });
        try {
            check(!CompanionWorkGate.isDefault(), "hooks installed");
            check(!CompanionWorkGate.allowsInFlightWork((com.player2.playerengine.PlayerEngineController) null),
                    "installed hook answers");
            check(CompanionWorkGate.admitsOnThisThread(), "installed admission hook answers");
            CompanionWorkGate.onServerTick();
            check(calls.get() == 3, "each installed hook was called once");
            check(CompanionWorkGate.allowsOrdinaryWork((com.player2.playerengine.PlayerEngineController) null),
                    "a hook the feature leaves out keeps its allow-all default");
        } finally {
            CompanionWorkGate.install(null);
        }
    }

    private static void auxiliaryWorkFollowsTheGate() {
        // A non-null companion is needed for admission; the tracker only keeps its reference.
        com.player2.playerengine.PlayerEngineController companion = allocateController();
        CompanionWorkGate.install(null);
        AuxiliaryWork.Ticket ticket = AuxiliaryWork.admit(companion, AuxiliaryWork.Kind.EXTRACTION);
        check(ticket != null, "work admitted with the defaults");
        check(!AuxiliaryWork.fenced(companion), "not fenced with the defaults");
        AuxiliaryWork.finish(ticket);
        check(!AuxiliaryWork.hasOpenWork(c -> c == companion), "finished work is not open");
        CompanionWorkGate.install(new CompanionWorkGate.Hooks() {
            @Override
            public boolean allowsInFlightWork(com.player2.playerengine.PlayerEngineController mod) {
                return false;
            }
        });
        try {
            check(AuxiliaryWork.admit(companion, AuxiliaryWork.Kind.REFLECTION) == null, "work fenced by a hook");
            check(AuxiliaryWork.fenced(companion), "fenced reported");
            check(!AuxiliaryWork.hasOpenWork(c -> c == companion), "fenced work is not left open");
        } finally {
            CompanionWorkGate.install(null);
        }
    }

    private static void publicBuildHasNoStagingEntry() {
        boolean present;
        try {
            Class.forName(StagingExtensions.ENTRY, false, CompanionWorkGateSelfTest.class.getClassLoader());
            present = true;
        } catch (ClassNotFoundException e) {
            present = false;
        }
        String expect = System.getProperty("companionWorkGateSelfTest.expectStaging", "false");
        check(present == Boolean.parseBoolean(expect),
                "staging entry " + (present ? "present" : "absent") + " as expected (" + expect + ")");
    }

    /** A controller instance without running its constructor (the tracker only compares references). */
    private static com.player2.playerengine.PlayerEngineController allocateController() {
        try {
            java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
            return (com.player2.playerengine.PlayerEngineController)
                    unsafe.allocateInstance(com.player2.playerengine.PlayerEngineController.class);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot allocate a controller stand-in", e);
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("CompanionWorkGateSelfTest: " + what);
        }
    }
}
