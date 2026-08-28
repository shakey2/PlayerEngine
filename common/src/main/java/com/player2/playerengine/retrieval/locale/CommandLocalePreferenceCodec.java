package com.player2.playerengine.retrieval.locale;

/** Strict persisted owner command-language value codec; invalid data remains invalid, never guessed. */
public final class CommandLocalePreferenceCodec {
    private CommandLocalePreferenceCodec() {}

    public static String decode(String persisted) {
        try { return CommandLocaleSettingsTokens.requireOwnerLanguage(persisted); }
        catch (RuntimeException invalid) { return null; }
    }

    public static String encode(String value) {
        return CommandLocaleSettingsTokens.requireOwnerLanguage(value);
    }

    public static String defaultValue() { return CommandLocaleSettingsTokens.DEFAULT_COMMAND_LANGUAGE; }
}
