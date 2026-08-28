package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.containeraccess.StorageAccessCode;

/** Framework-free checks for custody observer handling of unloaded container context. */
public final class MinecraftContainerCustodyObserverSelfTest {

    private MinecraftContainerCustodyObserverSelfTest() {
    }

    public static void runAll() {
        unloadedContainerRemainsWaitingContext();
        missingContainerRemainsIdentityMismatch();
        unexpectedResolverFailureRemainsUnavailable();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("MinecraftContainerCustodyObserverSelfTest: all checks passed");
    }

    private static void unloadedContainerRemainsWaitingContext() {
        require(
                MinecraftContainerCustodyObserver.ResolutionDisposition.WAITING_CONTEXT
                        == MinecraftContainerCustodyObserver.resolutionDisposition(
                                StorageAccessCode.CONTAINER_UNREACHABLE),
                "unloaded canonical or secondary chest remains waiting context");
    }

    private static void missingContainerRemainsIdentityMismatch() {
        require(
                MinecraftContainerCustodyObserver.ResolutionDisposition.MISMATCH
                        == MinecraftContainerCustodyObserver.resolutionDisposition(
                                StorageAccessCode.CONTAINER_MISSING),
                "missing container remains an identity mismatch");
        require(
                MinecraftContainerCustodyObserver.ResolutionDisposition.MISMATCH
                        == MinecraftContainerCustodyObserver.resolutionDisposition(
                                StorageAccessCode.CONTAINER_UNSUPPORTED),
                "unsupported container remains an identity mismatch");
    }

    private static void unexpectedResolverFailureRemainsUnavailable() {
        require(
                MinecraftContainerCustodyObserver.ResolutionDisposition.UNAVAILABLE
                        == MinecraftContainerCustodyObserver.resolutionDisposition(
                                StorageAccessCode.INVALID_ARGUMENT),
                "unexpected resolver code remains unavailable");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
