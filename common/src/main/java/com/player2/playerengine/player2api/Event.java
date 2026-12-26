package com.player2.playerengine.player2api;

import java.util.UUID;
import org.jetbrains.annotations.Nullable;

public sealed interface Event // tagged union basically of the below events
        permits Event.UserMessage, Event.CharacterMessage, Event.InfoMessage {
    int MAX_DISPATCH_ORIGIN_USERNAME_LENGTH = 64;

    String message();

    public String getConversationHistoryString();

    public record UserMessage(
            String message,
            String userName,
            boolean fromVoice,
            @Nullable UUID authenticatedUserUuid) implements Event {
        public UserMessage(String message, String userName) {
            this(message, userName, false, null);
        }

        public UserMessage(String message, String userName, boolean fromVoice) {
            this(message, userName, fromVoice, null);
        }

        public UserMessage withMessage(String replacement) {
            return new UserMessage(replacement, userName, fromVoice, authenticatedUserUuid);
        }

        public String getConversationHistoryString() {
            return String.format("User Message: [%s]: %s", userName, message);
        }

        public String toString() {
            if (fromVoice) {
                return String.format("UserMessage(userName='%s', message='%s', fromVoice=true)", userName, message);
            }
            return String.format("UserMessage(userName='%s', message='%s')", userName, message);
        }
    }

    /**
     * Model-facing informational event. The optional origin is runtime-only scheduling metadata. The
     * controlled-summary-failure bit is code-owned retention provenance: it is persisted only as private
     * history metadata and is stripped from every Player2 request. Neither field enters model text or
     * diagnostic content. The one-argument constructor retains the legacy untagged behavior.
     * {@code commandRequester} (M1) is the player whose turn issued the command this feedback reports, kept
     * apart from the relay/billing origin; null when no player asked. Runtime-only, tagged messages only.
     * {@code request} is the number of the player's request this message belongs to, 0 when nobody asked.
     * Runtime-only; it is in no text for the model or the player.
     */
    public record InfoMessage(
            String message,
            boolean dispatchOriginTagged,
            @Nullable String dispatchOriginUsername,
            boolean controlledSummaryFailure,
            @Nullable String commandRequester,
            long request) implements Event {
        public InfoMessage(
                String message,
                boolean dispatchOriginTagged,
                @Nullable String dispatchOriginUsername,
                boolean controlledSummaryFailure,
                @Nullable String commandRequester) {
            this(message, dispatchOriginTagged, dispatchOriginUsername, controlledSummaryFailure,
                    commandRequester, 0L);
        }

        public InfoMessage(String message) {
            this(message, false, null, false, null);
        }

        public InfoMessage(
                String message,
                boolean dispatchOriginTagged,
                @Nullable String dispatchOriginUsername,
                boolean controlledSummaryFailure) {
            this(message, dispatchOriginTagged, dispatchOriginUsername, controlledSummaryFailure, null);
        }

        public InfoMessage(
                String message,
                boolean dispatchOriginTagged,
                @Nullable String dispatchOriginUsername) {
            this(message, dispatchOriginTagged, dispatchOriginUsername, false);
        }

        public InfoMessage {
            if (dispatchOriginUsername != null
                    && dispatchOriginUsername.length() > MAX_DISPATCH_ORIGIN_USERNAME_LENGTH) {
                throw new IllegalArgumentException("dispatch origin username exceeds 64 Java characters");
            }
            if (dispatchOriginUsername != null && dispatchOriginUsername.isBlank()) {
                dispatchOriginUsername = null;
            }
            if (!dispatchOriginTagged && dispatchOriginUsername != null) {
                throw new IllegalArgumentException("an untagged InfoMessage cannot carry an origin");
            }
            if (commandRequester != null && commandRequester.length() > MAX_DISPATCH_ORIGIN_USERNAME_LENGTH) {
                throw new IllegalArgumentException("command requester exceeds 64 Java characters");
            }
            if (commandRequester != null && commandRequester.isBlank()) {
                commandRequester = null;
            }
            if (!dispatchOriginTagged && commandRequester != null) {
                throw new IllegalArgumentException("an untagged InfoMessage cannot carry a command requester");
            }
        }

        public static InfoMessage originTagged(String message, @Nullable String dispatchOriginUsername) {
            return new InfoMessage(message, true, dispatchOriginUsername, false);
        }

        /** Command feedback: relay/billing origin plus the separate requester of the reported command (M1). */
        public static InfoMessage commandFeedbackTagged(String message, @Nullable String dispatchOriginUsername,
                @Nullable String commandRequester) {
            return new InfoMessage(message, true, dispatchOriginUsername, false, commandRequester);
        }

        public static InfoMessage controlledFailure(String message) {
            return new InfoMessage(message, false, null, true);
        }

        public static InfoMessage controlledFailureOriginTagged(
                String message,
                @Nullable String dispatchOriginUsername) {
            return new InfoMessage(message, true, dispatchOriginUsername, true);
        }

        public static InfoMessage controlledFailureOriginTagged(
                String message,
                @Nullable String dispatchOriginUsername,
                @Nullable String commandRequester) {
            return new InfoMessage(message, true, dispatchOriginUsername, true, commandRequester);
        }

        public String getConversationHistoryString() {
            return String.format("Info: %s", message);
        }

        public String toString() {
            return getConversationHistoryString();
        }
    }

    public record CharacterMessage(String message, String command, AgentConversationData sendingCharacterData,
            @Nullable String originatingUserName,
            int autonomyHop)
            implements Event {
        public CharacterMessage(String message, String command, AgentConversationData sendingCharacterData,
                @Nullable String originatingUserName) {
            // -1: from a player's conversation; an autonomy turn's line has hop 0.
            this(message, command, sendingCharacterData, originatingUserName, -1);
        }

        public CharacterMessage(String message, String command, AgentConversationData sendingCharacterData) {
            this(message, command, sendingCharacterData, null);
        }

        /** The speaker for the model, marked as a companion and with its id: a player can have the same name. */
        public String speaker() {
            return com.player2.playerengine.util.helpers.CompanionIds.label(sendingCharacterData.getName(),
                    sendingCharacterData.getUUID());
        }

        public String getConversationHistoryString() {
            return String.format("Other AI Message: [%s]: %s", speaker(), message);
        }

        public String toString() {
            return String.format("CharacterMessage(name='%s', message='%s', command='%s', originatingUser=%s)",
                    sendingCharacterData.getName(), message, command, originatingUserName);
        }

    }
}
