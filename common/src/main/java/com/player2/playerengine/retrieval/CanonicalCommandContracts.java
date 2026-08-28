package com.player2.playerengine.retrieval;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Strict code-readable view of the canonical command-intent resource.
 *
 * <p>The reviewed resource is the single semantic authority. Runtime seed documents receive the
 * same positive revision/hash identity from this class. The registered continuation descriptor is
 * intentionally structured and remains separate from the closed metadata-only document set; neither
 * exception set enters production locale-pack coverage.</p>
 */
public final class CanonicalCommandContracts {
    private static final String RESOURCE_PATH =
            "/data/playerengine/command_retrieval/v2/canonical-intents.json";
    private static final Set<String> ROOT_FIELDS = Set.of(
            "schemaVersion", "normalizationVersion", "canonicalCommandSetHash", "commands");
    private static final Set<String> COMMAND_FIELDS = Set.of(
            "commandId", "registrationClass", "sourceIntentRevision", "canonicalAction", "scope",
            "nonIntents", "confusableIds", "canonicalSlots", "contractSources",
            "canonicalContractHash");

    private static final Map<String, Intent> INTENTS;
    private static final Map<String, RegisteredNonRetrievable> REGISTERED_NON_RETRIEVABLE;
    private static final Map<String, String> METADATA_ONLY_DESCRIPTORS;

    static {
        LinkedHashMap<String, RegisteredNonRetrievable> registered = new LinkedHashMap<>();
        registered.put("enchant_choose", EnchantChooseDescriptor.INSTANCE);
        REGISTERED_NON_RETRIEVABLE = Collections.unmodifiableMap(registered);

        LinkedHashMap<String, String> metadataOnly = new LinkedHashMap<>();
        metadataOnly.put("explore", "SEED_METADATA_ONLY_NO_EXECUTABLE_REGISTRATION");
        metadataOnly.put("mine_block", "SEED_METADATA_ONLY_TASK_ALIAS");
        metadataOnly.put("stash", "SEED_METADATA_ONLY_NO_EXECUTABLE_REGISTRATION");
        METADATA_ONLY_DESCRIPTORS = Collections.unmodifiableMap(metadataOnly);

        LoadedContract loaded = loadResource();
        INTENTS = Collections.unmodifiableMap(loaded.intents());
        String computed = canonicalCommandSetHash();
        if (!computed.equals(loaded.declaredCommandSetHash())) {
            throw new ExceptionInInitializerError("canonical command-set hash mismatch");
        }
    }

    private CanonicalCommandContracts() {}

    public static Map<String, Intent> all() { return INTENTS; }

    public static Set<String> ids() { return INTENTS.keySet(); }

    public static Set<String> retrievableIds() { return INTENTS.keySet(); }

    /** IDs for executors that are live but must never be taught by retrieval. */
    public static Set<String> registeredNonRetrievableIds() {
        return REGISTERED_NON_RETRIEVABLE.keySet();
    }

    /** Structured descriptors for live, code-owned continuation executors. */
    public static Map<String, RegisteredNonRetrievable> registeredNonRetrievable() {
        return REGISTERED_NON_RETRIEVABLE;
    }

    /** Seed-only documents with no live executor and no retrieval authority. */
    public static Set<String> metadataOnlyIds() { return METADATA_ONLY_DESCRIPTORS.keySet(); }

    /** Bounded reasons for the closed metadata-only seed set. */
    public static Map<String, String> metadataOnlyDescriptors() { return METADATA_ONLY_DESCRIPTORS; }

    /** Exact executor set expected after command registration. */
    public static Set<String> expectedLiveIds() {
        LinkedHashSet<String> expected = new LinkedHashSet<>(INTENTS.keySet());
        expected.addAll(REGISTERED_NON_RETRIEVABLE.keySet());
        return Collections.unmodifiableSet(expected);
    }

    public static Intent require(String commandId) {
        Intent intent = INTENTS.get(commandId);
        if (intent == null) throw new IllegalArgumentException("unknown canonical command id");
        return intent;
    }

    public static boolean isCanonical(String commandId) {
        return isRetrievable(commandId);
    }

    public static boolean isRetrievable(String commandId) {
        return commandId != null && INTENTS.containsKey(commandId);
    }

    public static boolean isNonRetrievable(String commandId) {
        return isRegisteredNonRetrievable(commandId) || isMetadataOnly(commandId);
    }

    public static boolean isRegisteredNonRetrievable(String commandId) {
        return commandId != null && REGISTERED_NON_RETRIEVABLE.containsKey(commandId);
    }

    public static boolean isMetadataOnly(String commandId) {
        return commandId != null && METADATA_ONLY_DESCRIPTORS.containsKey(commandId);
    }

    public static Identity identityFor(String commandId) {
        Intent intent = INTENTS.get(commandId);
        if (intent != null) {
            return new Identity(intent.sourceIntentRevision(), intent.canonicalContractHash());
        }
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("command id required");
        }
        RegisteredNonRetrievable registered = REGISTERED_NON_RETRIEVABLE.get(commandId);
        if (registered != null) {
            return new Identity(1, registered.identityHash());
        }
        String metadataReason = METADATA_ONLY_DESCRIPTORS.get(commandId);
        if (metadataReason != null) {
            return new Identity(1,
                    sha256("playerengine-nonretrievable-v2\n" + commandId + "|" + metadataReason));
        }
        throw new IllegalArgumentException("unknown canonical command id");
    }

    /** SHA-256 over the compact, sorted canonical JSON identity projection. */
    public static String canonicalCommandSetHash() {
        return sha256(canonicalCommandSetJson());
    }

    static String canonicalCommandSetJson() {
        StringBuilder json = new StringBuilder("{\"commands\":[");
        boolean first = true;
        for (Intent intent : INTENTS.values().stream()
                .sorted(Comparator.comparing(Intent::commandId)).toList()) {
            if (!first) json.append(',');
            first = false;
            json.append('{');
            appendJsonStringField(json, "commandId", intent.commandId());
            json.append(',');
            appendJsonStringField(json, "registrationClass", intent.registrationClass());
            json.append(",\"sourceIntentRevision\":").append(intent.sourceIntentRevision());
            json.append(',');
            appendJsonStringField(json, "canonicalContractHash", intent.canonicalContractHash());
            json.append(",\"canonicalSlots\":[");
            for (int index = 0; index < intent.canonicalSlots().size(); index++) {
                if (index > 0) json.append(',');
                appendJsonString(json, intent.canonicalSlots().get(index));
            }
            json.append("]}");
        }
        return json.append("]}").toString();
    }

    public record Identity(int sourceIntentRevision, String canonicalContractHash) {
        public Identity {
            if (sourceIntentRevision < 1 || canonicalContractHash == null
                    || !canonicalContractHash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid command identity");
            }
        }
    }

    public record Intent(String commandId, String registrationClass, int sourceIntentRevision,
                         String canonicalAction, String scope, List<String> nonIntents,
                         List<String> confusableIds, List<String> canonicalSlots,
                         List<String> contractSources, String canonicalContractHash) {
        public Intent {
            if (commandId == null || !commandId.matches("[a-z0-9_.-]{1,96}")
                    || registrationClass == null
                    || !registrationClass.matches("[A-Za-z_$][A-Za-z0-9_$]*")
                    || sourceIntentRevision < 1
                    || canonicalAction == null || canonicalAction.isBlank()
                    || scope == null || scope.isBlank()
                    || nonIntents == null || confusableIds == null || canonicalSlots == null
                    || contractSources == null || contractSources.isEmpty()
                    || canonicalContractHash == null
                    || !canonicalContractHash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid canonical intent");
            }
            nonIntents = copySorted(nonIntents);
            confusableIds = copySorted(confusableIds);
            canonicalSlots = copySorted(canonicalSlots);
            contractSources = copySorted(contractSources);
            for (String slot : canonicalSlots) {
                if (!slot.matches("[A-Za-z][A-Za-z0-9]{0,31}")) {
                    throw new IllegalArgumentException("invalid canonical slot id");
                }
            }
            for (String source : contractSources) {
                if (!source.startsWith("common/src/main/java/") || source.contains("..")
                        || source.indexOf('\\') >= 0) {
                    throw new IllegalArgumentException("invalid canonical contract source");
                }
            }
        }
    }

    /**
     * Code-owned continuation metadata. This is an executable registration contract, not a
     * retrieval intent: the server-issued offer payload supplies the literal command/token/row.
     */
    public record RegisteredNonRetrievable(String commandId,
                                           String registrationClass,
                                           String syntax,
                                           Map<String, SlotValidator> slotValidators,
                                           String rationale,
                                           String positiveIntent,
                                           List<String> nonIntents,
                                           String consequence,
                                           List<String> contractSources) {
        public RegisteredNonRetrievable {
            if (commandId == null || commandId.isBlank() || registrationClass == null
                    || registrationClass.isBlank() || syntax == null || syntax.isBlank()
                    || slotValidators == null || slotValidators.isEmpty() || rationale == null
                    || rationale.isBlank() || positiveIntent == null || positiveIntent.isBlank()
                    || nonIntents == null || nonIntents.isEmpty() || consequence == null
                    || consequence.isBlank() || contractSources == null || contractSources.isEmpty()) {
                throw new IllegalArgumentException("invalid registered non-retrievable descriptor");
            }
            LinkedHashMap<String, SlotValidator> validators = new LinkedHashMap<>();
            slotValidators.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                if (entry.getKey() == null || entry.getValue() == null
                        || !entry.getKey().equals(entry.getValue().slotId())) {
                    throw new IllegalArgumentException("registered slot id mismatch");
                }
                validators.put(entry.getKey(), entry.getValue());
            });
            slotValidators = Collections.unmodifiableMap(validators);
            nonIntents = copySorted(nonIntents);
            contractSources = copySorted(contractSources);
        }

        private String identityHash() {
            StringBuilder value = new StringBuilder("playerengine-registered-nonretrievable-v2\n");
            append(value, commandId);
            append(value, registrationClass);
            append(value, syntax);
            slotValidators.values().stream().sorted(Comparator.comparing(SlotValidator::slotId))
                    .forEach(slot -> {
                        append(value, slot.slotId());
                        append(value, slot.description());
                        append(value, slot.pattern());
                        slot.allowedValues().forEach(item -> append(value, item));
                    });
            append(value, rationale);
            append(value, positiveIntent);
            nonIntents.forEach(item -> append(value, item));
            append(value, consequence);
            contractSources.forEach(item -> append(value, item));
            return sha256(value.toString());
        }
    }

    /** Bounded syntax validator for one registered continuation argument. */
    public record SlotValidator(String slotId,
                                String description,
                                String pattern,
                                List<String> allowedValues) {
        public SlotValidator {
            if (slotId == null || slotId.isBlank() || description == null || description.isBlank()
                    || pattern == null || pattern.isBlank() || allowedValues == null) {
                throw new IllegalArgumentException("invalid registered slot validator");
            }
            allowedValues = copySorted(allowedValues);
        }
    }

    private static final class EnchantChooseDescriptor {
        private static final RegisteredNonRetrievable INSTANCE = new RegisteredNonRetrievable(
                "enchant_choose",
                "EnchantChooseCommand",
                "enchant_choose <offer_token> <row_1_to_3>",
                Map.of(
                        "offer_token", new SlotValidator("offer_token",
                                "Exactly 22 base64url characters; opaque server generation; no learned/alias authority",
                                "[A-Za-z0-9_-]{22}", List.of()),
                        "row_1_to_3", new SlotValidator("row_1_to_3",
                                "Exact decimal enum 1, 2, 3; converted to zero-based only after parse",
                                "(?:1|2|3)", List.of("1", "2", "3"))),
                "server-issued continuation only",
                "Continue the exact currently offered generation by choosing one displayed row",
                List.of("Preview", "free-form enchantment name", "choose newest/any offer by row alone",
                        "accept item/result/NBT/level/fuel arguments"),
                "Atomically claims one offer and may durably spend companion-owned row charge/apply one item after validation",
                List.of("common/src/main/java/com/player2/playerengine/commands/EnchantChooseCommand.java",
                        "common/src/main/java/com/player2/playerengine/PlayerEngineCommands.java"));

        private EnchantChooseDescriptor() {}
    }

    private static LoadedContract loadResource() {
        try (InputStream input = CanonicalCommandContracts.class.getResourceAsStream(RESOURCE_PATH)) {
            if (input == null) throw new IllegalStateException("canonical intent resource missing");
            JsonElement parsed = JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) throw new IllegalArgumentException("canonical root must be object");
            JsonObject root = parsed.getAsJsonObject();
            requireExactFields(root, ROOT_FIELDS, "canonical root");
            if (requiredInt(root, "schemaVersion") != 2
                    || requiredInt(root, "normalizationVersion") != 1) {
                throw new IllegalArgumentException("unsupported canonical contract version");
            }
            String declaredHash = requiredString(root, "canonicalCommandSetHash");
            if (!declaredHash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid canonical command-set hash");
            }
            JsonElement commandsElement = root.get("commands");
            if (commandsElement == null || !commandsElement.isJsonArray()) {
                throw new IllegalArgumentException("canonical commands must be array");
            }
            JsonArray commands = commandsElement.getAsJsonArray();
            if (commands.size() == 0) throw new IllegalArgumentException("canonical commands empty");

            LinkedHashMap<String, Intent> intents = new LinkedHashMap<>();
            for (JsonElement commandElement : commands) {
                if (!commandElement.isJsonObject()) {
                    throw new IllegalArgumentException("canonical command must be object");
                }
                JsonObject row = commandElement.getAsJsonObject();
                requireExactFields(row, COMMAND_FIELDS, "canonical command");
                String commandId = requiredString(row, "commandId");
                Intent intent = new Intent(
                        commandId,
                        requiredString(row, "registrationClass"),
                        requiredInt(row, "sourceIntentRevision"),
                        requiredString(row, "canonicalAction"),
                        requiredString(row, "scope"),
                        requiredStringList(row, "nonIntents"),
                        requiredStringList(row, "confusableIds"),
                        requiredStringList(row, "canonicalSlots"),
                        requiredStringList(row, "contractSources"),
                        requiredString(row, "canonicalContractHash"));
                if (isNonRetrievable(commandId)) {
                    throw new IllegalArgumentException("non-retrievable id in canonical command set");
                }
                String recomputed = hashContract(intent.commandId(), intent.registrationClass(),
                        intent.sourceIntentRevision(), intent.canonicalAction(), intent.scope(),
                        intent.nonIntents(), intent.confusableIds(), intent.canonicalSlots(),
                        intent.contractSources());
                if (!recomputed.equals(intent.canonicalContractHash())) {
                    throw new IllegalArgumentException("canonical row hash mismatch");
                }
                if (intents.putIfAbsent(commandId, intent) != null) {
                    throw new IllegalArgumentException("duplicate canonical command id");
                }
            }
            return new LoadedContract(intents, declaredHash);
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        } catch (RuntimeException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    static String hashContract(String commandId, String registrationClass, int revision,
                               String action, String scope, List<String> nonIntents,
                               List<String> confusableIds, List<String> slots,
                               List<String> sources) {
        StringBuilder value = new StringBuilder("playerengine-canonical-intent-v2\n");
        append(value, commandId);
        append(value, registrationClass);
        value.append(revision).append('\n');
        append(value, action);
        append(value, scope);
        nonIntents.stream().sorted().forEach(item -> append(value, item));
        confusableIds.stream().sorted().forEach(item -> append(value, item));
        slots.stream().sorted().forEach(item -> append(value, item));
        sources.stream().sorted().forEach(item -> append(value, item));
        return sha256(value.toString());
    }

    private static List<String> copySorted(List<String> values) {
        ArrayList<String> copy = new ArrayList<>();
        for (String value : values) {
            if (value == null || value.isBlank() || value.codePointCount(0, value.length()) > 160) {
                throw new IllegalArgumentException("invalid canonical list value");
            }
            copy.add(value);
        }
        copy.sort(String::compareTo);
        return List.copyOf(new LinkedHashSet<>(copy));
    }

    private static List<String> requiredStringList(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonArray()) {
            throw new IllegalArgumentException("canonical array field missing");
        }
        ArrayList<String> values = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("canonical array value must be string");
            }
            values.add(item.getAsString());
        }
        return values;
    }

    private static String requiredString(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("canonical string field missing");
        }
        String value = element.getAsString();
        if (value.isBlank()) throw new IllegalArgumentException("canonical string field blank");
        return value;
    }

    private static int requiredInt(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("canonical integer field missing");
        }
        int value = element.getAsInt();
        if (value < 1) throw new IllegalArgumentException("canonical integer field invalid");
        return value;
    }

    private static void requireExactFields(JsonObject object, Set<String> expected, String label) {
        LinkedHashSet<String> actual = new LinkedHashSet<>();
        object.entrySet().forEach(entry -> actual.add(entry.getKey()));
        if (!actual.equals(expected)) {
            throw new IllegalArgumentException(label + " fields mismatch");
        }
    }

    private static void append(StringBuilder value, String item) {
        value.append(item.length()).append(':').append(item).append('\n');
    }

    private static void appendJsonStringField(StringBuilder json, String name, String value) {
        appendJsonString(json, name);
        json.append(':');
        appendJsonString(json, value);
    }

    private static void appendJsonString(StringBuilder json, String value) {
        json.append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\b' -> json.append("\\b");
                case '\f' -> json.append("\\f");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                default -> {
                    if (character < 0x20) {
                        json.append(String.format("\\u%04x", (int) character));
                    } else {
                        json.append(character);
                    }
                }
            }
        }
        json.append('"');
    }

    private static String sha256(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : bytes) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private record LoadedContract(LinkedHashMap<String, Intent> intents,
                                  String declaredCommandSetHash) {}
}
