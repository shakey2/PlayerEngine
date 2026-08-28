package com.player2.playerengine.retrieval.locale;

import java.util.Set;

/** Stable config and persistence tokens shared by the later owner-setting lane. */
public final class CommandLocaleSettingsTokens {
    public static final String LOCALIZED_ALIASES_ENABLED = "localizedCommandAliasesEnabled";
    public static final String OWNER_COMMAND_LANGUAGE = "commandLanguage";
    public static final String DEFAULT_COMMAND_LANGUAGE = SupportedCommandLocales.FOLLOW_MINECRAFT;

    private CommandLocaleSettingsTokens() {}

    public static Set<String> ownerLanguageValues() {
        return SupportedCommandLocales.ownerValues();
    }

    public static String requireOwnerLanguage(String value) {
        return SupportedCommandLocales.requireOwnerValue(value);
    }
}
