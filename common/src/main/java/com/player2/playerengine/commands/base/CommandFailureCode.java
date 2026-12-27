package com.player2.playerengine.commands.base;

import com.player2.playerengine.containeraccess.StorageAccessCode;

import java.util.Collection;

/** Fixed, typed reason codes used by task outcome telemetry. */
public enum CommandFailureCode {
    INVALID_ARGUMENT("invalid_argument"),
    UNKNOWN_COMMAND("unknown_command"),
    NO_SUITABLE_SITE("no_suitable_site"),
    TIMEOUT("timeout"),
    REJECTED("rejected"),
    OTHER("other");

    private final String wire;

    CommandFailureCode(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    /**
     * Maps the command's typed storage result without inspecting its message text. The four pre-work argument
     * checks (bad shape, unknown item, bad count, bad slot) are {@code invalid_argument}; every runtime,
     * environment and state code stays {@code other}.
     */
    public static CommandFailureCode fromStorageAccessCode(StorageAccessCode code) {
        if (code == null) {
            return OTHER;
        }
        return switch (code) {
            case INVALID_ARGUMENT, INVALID_ITEM_NAME, INVALID_COUNT, INVALID_SLOT -> INVALID_ARGUMENT;
            default -> OTHER;
        };
    }

    /** {@link #fromStorageAccessCode} over a failure list: any argument code makes the whole failure one. */
    public static CommandFailureCode fromStorageAccessCodes(Collection<StorageAccessCode> codes) {
        return codes.stream().anyMatch(code -> fromStorageAccessCode(code) == INVALID_ARGUMENT)
                ? INVALID_ARGUMENT : OTHER;
    }
}
