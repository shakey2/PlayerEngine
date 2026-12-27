package com.player2.playerengine.player2api.routing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.MalformedJsonException;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Strict reading of the owner-editable routing files (preset files and {@code surge_schedule.json}).
 * Gson's tree parser silently keeps the last of two equal keys, so this reader walks the stream and rejects a
 * repeated name anywhere in the document (R3, Codex round 1 G2). Package-private: only the routing loaders use it.
 */
public final class StrictJson {

    /** File size cap for preset files and the surge file (R2, G2). */
    static final int MAX_FILE_BYTES = 64 * 1024;

    private StrictJson() {
    }

    /** Why a file could not be turned into a JSON tree. The {@code message} is short, bounded and operator-facing. */
    static final class ParseException extends Exception {
        private static final long serialVersionUID = 1L;

        ParseException(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * Reads {@code file} (at most {@link #MAX_FILE_BYTES}), decodes it as strict UTF-8 and parses it with duplicate-key
     * rejection.
     */
    static JsonElement readFile(Path file) throws ParseException {
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readNBytes(MAX_FILE_BYTES + 1);
        } catch (IOException | RuntimeException e) {
            throw new ParseException("could not be read");
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw new ParseException("larger than 64 KiB");
        }
        return parseBytes(bytes);
    }

    static JsonElement parseBytes(byte[] bytes) throws ParseException {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new ParseException("is not valid UTF-8");
        }
        if (!text.isEmpty() && text.charAt(0) == '﻿') {
            text = text.substring(1);
        }
        return parse(text);
    }

    /** Parses {@code text}; a duplicate object key anywhere, trailing content or malformed JSON is rejected. */
    static JsonElement parse(String text) throws ParseException {
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setLenient(false);
            JsonElement value = read(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new ParseException("is not valid JSON (trailing content)");
            }
            return value;
        } catch (ParseException e) {
            throw e;
        } catch (MalformedJsonException | IllegalStateException | NumberFormatException e) {
            throw new ParseException("is not valid JSON");
        } catch (IOException e) {
            throw new ParseException("is not valid JSON");
        }
    }

    private static final int MAX_DEPTH = 32;

    private static JsonElement read(JsonReader reader, int depth) throws IOException, ParseException {
        if (depth > MAX_DEPTH) {
            throw new ParseException("is nested too deeply");
        }
        switch (reader.peek()) {
            case BEGIN_OBJECT: {
                JsonObject object = new JsonObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (object.has(name)) {
                        throw new ParseException("has a repeated key");
                    }
                    object.add(name, read(reader, depth + 1));
                }
                reader.endObject();
                return object;
            }
            case BEGIN_ARRAY: {
                JsonArray array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) {
                    array.add(read(reader, depth + 1));
                }
                reader.endArray();
                return array;
            }
            case STRING:
                return new JsonPrimitive(reader.nextString());
            case NUMBER:
                return new JsonPrimitive(new BigDecimal(reader.nextString()));
            case BOOLEAN:
                return new JsonPrimitive(reader.nextBoolean());
            case NULL:
                reader.nextNull();
                return JsonNull.INSTANCE;
            default:
                throw new ParseException("is not valid JSON");
        }
    }

    /** True for the JSON number exactly equal to the whole number {@code expected} (a string or boolean is not). */
    static boolean isWholeNumber(JsonElement element, int expected) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            return false;
        }
        try {
            BigDecimal value = element.getAsBigDecimal();
            return value.compareTo(BigDecimal.valueOf(expected)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static boolean isString(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
    }

    /**
     * Checks the display-text rules of R3 for {@code name} and {@code description}: at most {@code maxCodePoints}
     * Unicode characters, no line breaks, control characters, unpaired surrogates or Minecraft formatting codes
     * ({@code §}). Returns {@code null} when the text is fine, otherwise a short reason.
     */
    public static String displayTextProblem(String text, int minCodePoints, int maxCodePoints) {
        int count = text.codePointCount(0, text.length());
        if (count < minCodePoints) {
            return "is empty";
        }
        if (count > maxCodePoints) {
            return "is longer than " + maxCodePoints + " characters";
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (cp == '§') {
                return "contains a formatting code (§)";
            }
            if (Character.isISOControl(cp) || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR) {
                return "contains a line break or control character";
            }
            if (type == Character.SURROGATE) {
                return "contains an invalid character";
            }
        }
        return null;
    }
}
