package com.player2.playerengine.agentic.resume;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonSerializationContext;
import com.google.gson.JsonSerializer;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Strict durable JSON codec. Unknown executable fields and polymorphic tags fail closed. */
public final class ChainTicketCodec {
    private static final String TYPE_FIELD = "_type";

    private final Gson gson;

    public ChainTicketCodec() {
        gson = new GsonBuilder()
                .disableHtmlEscaping()
                .enableComplexMapKeySerialization()
                .registerTypeAdapter(TypedValue.class, tagged(TypedValue.class, Map.of(
                        "token", TypedValue.TokenValue.class,
                        "resource", TypedValue.ResourceValue.class,
                        "count", TypedValue.CountValue.class,
                        "boolean", TypedValue.BooleanValue.class,
                        "coordinate", TypedValue.CoordinateValue.class,
                        "resource_list", TypedValue.ResourceListValue.class,
                        "digest", TypedValue.DigestValue.class)))
                .registerTypeAdapter(ResourceSelector.class, tagged(ResourceSelector.class, Map.of(
                        "exact", ResourceSelector.Exact.class,
                        "finite", ResourceSelector.Finite.class,
                        "tag", ResourceSelector.Tag.class)))
                .registerTypeAdapter(SupplySource.class, tagged(SupplySource.class, Map.of(
                        "step_output", SupplySource.StepOutput.class,
                        "initial_stock", SupplySource.InitialStock.class,
                        "recovery_provider", SupplySource.RecoveryProvider.class,
                        "reusable_presence", SupplySource.ReusablePresence.class)))
                .registerTypeAdapter(YieldContract.class, tagged(YieldContract.class, Map.of(
                        "fixed_batch", YieldContract.FixedBatch.class,
                        "bounded_live_target", YieldContract.BoundedLiveTarget.class,
                        "presence", YieldContract.Presence.class)))
                .registerTypeAdapter(ResourceReceipt.ReceiptPayload.class,
                        tagged(ResourceReceipt.ReceiptPayload.class, Map.of(
                                "resource_delta", ResourceReceipt.ResourceDelta.class,
                                "transfer", ResourceReceipt.Transfer.class,
                                "world_mutation", ResourceReceipt.WorldMutation.class,
                                "presence_observed", ResourceReceipt.PresenceObserved.class)))
                .registerTypeAdapter(RecoveryOverlay.Action.class,
                        tagged(RecoveryOverlay.Action.class, Map.of(
                                "replay", RecoveryOverlay.ReplayAction.class,
                                "reacquire", RecoveryOverlay.ReacquireAction.class)))
                .registerTypeAdapter(CustodyTransferJournal.class, new CustodyTransferJournalAdapter())
                .create();
    }

    public byte[] encode(ChainTicket ticket) throws CodecException {
        Objects.requireNonNull(ticket, "ticket");
        byte[] encoded;
        try {
            encoded = gson.toJson(ticket).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException invalid) {
            throw new CodecException(Reason.INVALID_RECORD);
        }
        if (encoded.length > RecoverySchema.MAX_ENCODED_TICKET_BYTES) {
            throw new CodecException(Reason.OVERSIZED_RECORD);
        }
        return encoded;
    }

    public ChainTicket decode(byte[] encoded) throws CodecException {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length == 0) throw new CodecException(Reason.MALFORMED_JSON);
        if (encoded.length > RecoverySchema.MAX_ENCODED_TICKET_BYTES) {
            throw new CodecException(Reason.OVERSIZED_RECORD);
        }
        String json = new String(encoded, StandardCharsets.UTF_8);
        try {
            rejectDuplicateMembers(json);
            JsonElement parsed = JsonParser.parseString(json);
            if (!parsed.isJsonObject()) throw new CodecException(Reason.MALFORMED_JSON);
            JsonObject root = parsed.getAsJsonObject();
            JsonObject identity = requireObject(root, "identity");
            if (!identity.has("schemaVersion") || !identity.get("schemaVersion").isJsonPrimitive()) {
                throw new CodecException(Reason.MISSING_SCHEMA);
            }
            int version = identity.get("schemaVersion").getAsInt();
            if (version > RecoverySchema.TICKET_SCHEMA_VERSION) {
                throw new CodecException(Reason.NEWER_SCHEMA);
            }
            if (version < RecoverySchema.LEGACY_TICKET_SCHEMA_VERSION) {
                throw new CodecException(Reason.UNSUPPORTED_SCHEMA);
            }
            JsonElement normalized = parsed.deepCopy();
            if (version == RecoverySchema.LEGACY_TICKET_SCHEMA_VERSION) {
                normalizeLegacyEllieGpsScope(normalized.getAsJsonObject());
            } else if (version < RecoverySchema.TICKET_SCHEMA_VERSION) {
                normalizeLegacySchemaVersion(normalized.getAsJsonObject());
            }
            installMissingTransferJournalDefaults(normalized.getAsJsonObject());
            installMissingFurnaceSettlementDefaults(normalized.getAsJsonObject());
            ChainTicket decoded = gson.fromJson(normalized, ChainTicket.class);
            if (decoded == null) throw new CodecException(Reason.INVALID_RECORD);
            JsonElement canonical = JsonParser.parseString(new String(encode(decoded), StandardCharsets.UTF_8));
            if (!canonical.equals(normalized)) {
                throw new CodecException(Reason.UNKNOWN_EXECUTABLE_FIELD);
            }
            return decoded;
        } catch (CodecException known) {
            throw known;
        } catch (RuntimeException invalid) {
            throw new CodecException(classify(invalid));
        } catch (IOException invalid) {
            throw new CodecException(Reason.MALFORMED_JSON);
        }
    }

    /** v1 had one implicit global EllieGPS dataset; make that identity explicit in memory. */
    private void normalizeLegacyEllieGpsScope(JsonObject root) throws CodecException {
        JsonObject identity = requireObject(root, "identity");
        if (identity.has("ellieGpsScopeToken")
                && !identity.get("ellieGpsScopeToken").isJsonNull()) {
            throw new CodecException(Reason.INVALID_RECORD);
        }
        identity.addProperty("schemaVersion", RecoverySchema.TICKET_SCHEMA_VERSION);
        identity.add("ellieGpsScopeToken", gson.toJsonTree(
                ChainTicket.EllieGPSScopeToken.global(), ChainTicket.EllieGPSScopeToken.class));
    }

    /** v2 already had the current executable shape except for typed schematic terminal truth. */
    private static void normalizeLegacySchemaVersion(JsonObject root) throws CodecException {
        JsonObject identity = requireObject(root, "identity");
        identity.addProperty("schemaVersion", RecoverySchema.TICKET_SCHEMA_VERSION);
    }

    public ChainTicket roundTripValidate(ChainTicket ticket) throws CodecException {
        ChainTicket decoded = decode(encode(ticket));
        if (!ticket.equals(decoded)) throw new CodecException(Reason.NON_CANONICAL_RECORD);
        return decoded;
    }

    private static Reason classify(RuntimeException invalid) {
        Throwable cause = invalid;
        while (cause != null) {
            if (cause instanceof IllegalArgumentException) return Reason.INVALID_RECORD;
            Throwable next = cause.getCause();
            if (next == cause) break;
            cause = next;
        }
        return Reason.MALFORMED_JSON;
    }

    private static JsonObject requireObject(JsonObject root, String name) throws CodecException {
        if (!root.has(name) || !root.get(name).isJsonObject()) {
            throw new CodecException(Reason.INVALID_RECORD);
        }
        return root.getAsJsonObject(name);
    }

    private void installMissingTransferJournalDefaults(JsonObject root) throws CodecException {
        JsonObject claims = requireObject(root, "claims");
        installMissingTransferJournalDefaults(claims, "effectIntents");
        installMissingTransferJournalDefaults(claims, "creditIntents");
    }

    private void installMissingFurnaceSettlementDefaults(JsonObject root) throws CodecException {
        JsonObject claims = requireObject(root, "claims");
        if (!claims.has("creditIntents") || !claims.get("creditIntents").isJsonArray()) {
            throw new CodecException(Reason.INVALID_RECORD);
        }
        for (JsonElement value : claims.getAsJsonArray("creditIntents")) {
            if (!value.isJsonObject()) throw new CodecException(Reason.INVALID_RECORD);
            JsonObject intent = value.getAsJsonObject();
            if (!intent.has("withdrawalOrdinal")) {
                intent.addProperty("withdrawalOrdinal", 0L);
            } else if (!intent.get("withdrawalOrdinal").isJsonPrimitive()
                    || !intent.getAsJsonPrimitive("withdrawalOrdinal").isNumber()) {
                throw new CodecException(Reason.INVALID_RECORD);
            }
            if (!intent.has("settlementReceipt")) {
                intent.add("settlementReceipt", gson.toJsonTree(
                        FurnaceExperienceSettlementReceipt.notDue(),
                        FurnaceExperienceSettlementReceipt.class));
            } else if (!intent.get("settlementReceipt").isJsonObject()) {
                throw new CodecException(Reason.INVALID_RECORD);
            }
        }
    }

    private void installMissingTransferJournalDefaults(JsonObject claims, String member)
            throws CodecException {
        if (!claims.has(member) || !claims.get(member).isJsonArray()) {
            throw new CodecException(Reason.INVALID_RECORD);
        }
        for (JsonElement value : claims.getAsJsonArray(member)) {
            if (!value.isJsonObject()) throw new CodecException(Reason.INVALID_RECORD);
            JsonObject intent = value.getAsJsonObject();
            if (!intent.has("transferJournal")) {
                intent.add("transferJournal", gson.toJsonTree(
                        CustodyTransferJournal.none(), CustodyTransferJournal.class));
            } else {
                installMissingTransferProgressDefaults(intent.get("transferJournal"));
            }
        }
    }

    private static void installMissingTransferProgressDefaults(JsonElement value)
            throws CodecException {
        if (!value.isJsonObject()) throw new CodecException(Reason.INVALID_RECORD);
        JsonObject journal = value.getAsJsonObject();
        if (!journal.has("sourceProgressSlots")) {
            int completed = 0;
            if (journal.has("phase") && journal.get("phase").isJsonPrimitive()
                    && !"PLANNED".equals(journal.get("phase").getAsString())
                    && !"NONE".equals(journal.get("phase").getAsString())) {
                JsonElement slots = journal.get("sourceSlots");
                if (slots == null || !slots.isJsonArray()) throw new CodecException(Reason.INVALID_RECORD);
                completed = slots.getAsJsonArray().size();
            }
            journal.addProperty("sourceProgressSlots", completed);
        }
        if (!journal.has("destinationProgressSlots")) {
            int completed = 0;
            if (journal.has("phase") && journal.get("phase").isJsonPrimitive()
                    && "DESTINATION_COMMITTED".equals(journal.get("phase").getAsString())) {
                JsonElement slots = journal.get("destinationSlots");
                if (slots == null || !slots.isJsonArray()) throw new CodecException(Reason.INVALID_RECORD);
                completed = slots.getAsJsonArray().size();
            }
            journal.addProperty("destinationProgressSlots", completed);
        }
        if (!journal.has("destinationEscrowSlots")) {
            int completed = 0;
            if (journal.has("phase") && journal.get("phase").isJsonPrimitive()
                    && "DESTINATION_COMMITTED".equals(journal.get("phase").getAsString())) {
                JsonElement slots = journal.get("destinationSlots");
                if (slots == null || !slots.isJsonArray()) throw new CodecException(Reason.INVALID_RECORD);
                completed = slots.getAsJsonArray().size();
            }
            journal.addProperty("destinationEscrowSlots", completed);
        }
        // Legacy journals did not carry a post-install receipt. Never synthesize success from the
        // old install-authorization counter; zero forces operation-specific live reconciliation.
        if (!journal.has("destinationInstalledSlots")) {
            journal.addProperty("destinationInstalledSlots", 0);
        }
        if (!journal.has("furnaceOutputLock")) {
            JsonObject lock = new JsonObject();
            lock.addProperty("state", CustodyTransferJournal.FurnaceOutputLock.State.NONE.name());
            lock.addProperty("expectedOutputPayloadBase64", "");
            lock.addProperty("expectedOutputPayloadSha256", "");
            lock.addProperty("restoreOutputPayloadBase64", "");
            lock.addProperty("restoreOutputPayloadSha256", "");
            journal.add("furnaceOutputLock", lock);
        }
    }

    private static void rejectDuplicateMembers(String json) throws IOException, CodecException {
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setLenient(false);
            readValue(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new CodecException(Reason.MALFORMED_JSON);
        }
    }

    private static void readValue(JsonReader reader) throws IOException, CodecException {
        switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                reader.beginObject();
                HashSet<String> names = new HashSet<>();
                while (reader.hasNext()) {
                    if (!names.add(reader.nextName())) throw new CodecException(Reason.DUPLICATE_FIELD);
                    readValue(reader);
                }
                reader.endObject();
            }
            case BEGIN_ARRAY -> {
                reader.beginArray();
                while (reader.hasNext()) readValue(reader);
                reader.endArray();
            }
            case STRING -> reader.nextString();
            case NUMBER -> reader.nextString();
            case BOOLEAN -> reader.nextBoolean();
            case NULL -> reader.nextNull();
            default -> throw new CodecException(Reason.MALFORMED_JSON);
        }
    }

    private static <T> TaggedAdapter<T> tagged(Class<T> base, Map<String, Class<? extends T>> types) {
        return new TaggedAdapter<>(base, types);
    }

    public enum Reason {
        MALFORMED_JSON("malformed_json"),
        MISSING_SCHEMA("missing_schema"),
        NEWER_SCHEMA("newer_schema"),
        UNSUPPORTED_SCHEMA("unsupported_schema"),
        UNKNOWN_EXECUTABLE_FIELD("unknown_executable_field"),
        UNKNOWN_EXECUTABLE_TYPE("unknown_executable_type"),
        DUPLICATE_FIELD("duplicate_field"),
        OVERSIZED_RECORD("oversized_record"),
        INVALID_RECORD("invalid_record"),
        NON_CANONICAL_RECORD("noncanonical_record");

        private final String token;

        Reason(String token) {
            this.token = token;
        }

        public String token() {
            return token;
        }
    }

    public static final class CodecException extends Exception {
        private static final long serialVersionUID = 1L;
        private final Reason reason;

        public CodecException(Reason reason) {
            super(Objects.requireNonNull(reason, "reason").token());
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    private static final class TaggedAdapter<T> implements JsonSerializer<T>, JsonDeserializer<T> {
        private final Class<T> base;
        private final Map<String, Class<? extends T>> byToken;
        private final Map<Class<?>, String> byClass;

        private TaggedAdapter(Class<T> base, Map<String, Class<? extends T>> types) {
            this.base = base;
            this.byToken = Map.copyOf(types);
            LinkedHashMap<Class<?>, String> reverse = new LinkedHashMap<>();
            types.forEach((token, type) -> reverse.put(type, token));
            this.byClass = Map.copyOf(reverse);
        }

        @Override
        public JsonElement serialize(T source, Type declaredType, JsonSerializationContext context) {
            if (source == null) return null;
            String token = byClass.get(source.getClass());
            if (token == null) throw new JsonParseException("unknown executable type");
            JsonElement encoded = context.serialize(source, source.getClass());
            if (!encoded.isJsonObject()) throw new JsonParseException("invalid executable value");
            JsonObject tagged = encoded.getAsJsonObject();
            tagged.addProperty(TYPE_FIELD, token);
            return tagged;
        }

        @Override
        public T deserialize(JsonElement json, Type declaredType, JsonDeserializationContext context) {
            if (json == null || !json.isJsonObject()) throw new JsonParseException("invalid executable value");
            JsonObject tagged = json.getAsJsonObject();
            if (!tagged.has(TYPE_FIELD) || !tagged.get(TYPE_FIELD).isJsonPrimitive()) {
                throw new JsonParseException("missing executable type");
            }
            Class<? extends T> concrete = byToken.get(tagged.get(TYPE_FIELD).getAsString());
            if (concrete == null) throw new JsonParseException("unknown executable type");
            JsonObject body = tagged.deepCopy();
            body.remove(TYPE_FIELD);
            Object decoded = context.deserialize(body, concrete);
            if (!base.isInstance(decoded)) throw new JsonParseException("wrong executable type");
            return base.cast(decoded);
        }
    }

    /** Explicit bounded codec so custody receipts/payload evidence cannot silently drift. */
    private static final class CustodyTransferJournalAdapter
            implements JsonSerializer<CustodyTransferJournal>, JsonDeserializer<CustodyTransferJournal> {

        @Override
        public JsonElement serialize(
                CustodyTransferJournal source,
                Type declaredType,
                JsonSerializationContext context
        ) {
            JsonObject encoded = new JsonObject();
            encoded.addProperty("protocol", source.protocol().name());
            encoded.addProperty("phase", source.phase().name());
            if (source.sourceReceiptId() != null) {
                encoded.addProperty("sourceReceiptId", source.sourceReceiptId().toString());
            }
            if (source.destinationReceiptId() != null) {
                encoded.addProperty("destinationReceiptId", source.destinationReceiptId().toString());
            }
            if (source.resource() != null) {
                encoded.add("resource", context.serialize(source.resource(), ResourceKey.class));
            }
            encoded.addProperty("units", source.units());
            encoded.addProperty("payloadCodecId", source.payloadCodecId());
            encoded.addProperty("payloadBase64", source.payloadBase64());
            encoded.addProperty("payloadSha256", source.payloadSha256());
            encoded.addProperty("preSourceResourceUnits", source.preSourceResourceUnits());
            encoded.addProperty("preDestinationResourceUnits", source.preDestinationResourceUnits());
            encoded.add("sourceSlots", context.serialize(source.sourceSlots()));
            encoded.add("destinationSlots", context.serialize(source.destinationSlots()));
            encoded.addProperty("sourceProgressSlots", source.sourceProgressSlots());
            encoded.addProperty("destinationEscrowSlots", source.destinationEscrowSlots());
            encoded.addProperty("destinationProgressSlots", source.destinationProgressSlots());
            encoded.addProperty("destinationInstalledSlots", source.destinationInstalledSlots());
            encoded.add("furnaceOutputLock", context.serialize(
                    source.furnaceOutputLock(), CustodyTransferJournal.FurnaceOutputLock.class));
            return encoded;
        }

        @Override
        public CustodyTransferJournal deserialize(
                JsonElement json,
                Type declaredType,
                JsonDeserializationContext context
        ) {
            if (json == null || !json.isJsonObject()) {
                throw new JsonParseException("invalid custody transfer journal");
            }
            JsonObject encoded = json.getAsJsonObject();
            CustodyTransferJournal.Protocol protocol = CustodyTransferJournal.Protocol.valueOf(
                    required(encoded, "protocol").getAsString());
            CustodyTransferJournal.Phase phase = CustodyTransferJournal.Phase.valueOf(
                    required(encoded, "phase").getAsString());
            UUID sourceReceiptId = optionalUuid(encoded, "sourceReceiptId");
            UUID destinationReceiptId = optionalUuid(encoded, "destinationReceiptId");
            ResourceKey resource = encoded.has("resource") && !encoded.get("resource").isJsonNull()
                    ? context.deserialize(encoded.get("resource"), ResourceKey.class) : null;
            return new CustodyTransferJournal(
                    protocol,
                    phase,
                    sourceReceiptId,
                    destinationReceiptId,
                    resource,
                    required(encoded, "units").getAsLong(),
                    required(encoded, "payloadCodecId").getAsString(),
                    required(encoded, "payloadBase64").getAsString(),
                    required(encoded, "payloadSha256").getAsString(),
                    required(encoded, "preSourceResourceUnits").getAsLong(),
                    required(encoded, "preDestinationResourceUnits").getAsLong(),
                    slots(encoded, "sourceSlots", context),
                    slots(encoded, "destinationSlots", context),
                    required(encoded, "sourceProgressSlots").getAsInt(),
                    required(encoded, "destinationEscrowSlots").getAsInt(),
                    required(encoded, "destinationProgressSlots").getAsInt(),
                    required(encoded, "destinationInstalledSlots").getAsInt(),
                    context.deserialize(required(encoded, "furnaceOutputLock"),
                            CustodyTransferJournal.FurnaceOutputLock.class));
        }

        private static JsonElement required(JsonObject encoded, String member) {
            if (!encoded.has(member) || encoded.get(member).isJsonNull()) {
                throw new JsonParseException("missing custody transfer field");
            }
            return encoded.get(member);
        }

        private static UUID optionalUuid(JsonObject encoded, String member) {
            return encoded.has(member) && !encoded.get(member).isJsonNull()
                    ? UUID.fromString(encoded.get(member).getAsString()) : null;
        }

        private static List<CustodyTransferJournal.SlotPlan> slots(
                JsonObject encoded,
                String member,
                JsonDeserializationContext context
        ) {
            JsonElement value = required(encoded, member);
            if (!value.isJsonArray()) throw new JsonParseException("invalid custody transfer slots");
            JsonArray array = value.getAsJsonArray();
            ArrayList<CustodyTransferJournal.SlotPlan> slots = new ArrayList<>(array.size());
            for (JsonElement slot : array) {
                slots.add(context.deserialize(slot, CustodyTransferJournal.SlotPlan.class));
            }
            return List.copyOf(slots);
        }
    }
}
