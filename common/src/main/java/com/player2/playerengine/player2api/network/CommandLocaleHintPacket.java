package com.player2.playerengine.player2api.network;

import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import net.minecraft.network.FriendlyByteBuf;

/** Bounded client-language hint; it is session state and never an owner preference write. */
public record CommandLocaleHintPacket(String locale, long sequence) {
    public static final int MAX_BOUNDARY_CHARS = 16;

    public CommandLocaleHintPacket {
        if (sequence < 0) throw new IllegalArgumentException("hint sequence must be non-negative");
        locale = SupportedCommandLocales.requireLocale(locale);
        if (locale.length() > MAX_BOUNDARY_CHARS || !locale.chars().allMatch(value -> value < 128)) {
            throw new IllegalArgumentException("hint locale exceeds bound");
        }
    }

    public boolean isSupportedRetrievalLocale() { return SupportedCommandLocales.isSupported(locale); }

    public void write(DataOutput output) throws IOException {
        if (output == null) throw new IllegalArgumentException("packet output required");
        output.writeUTF(locale);
        output.writeLong(sequence);
    }

    public static CommandLocaleHintPacket read(DataInput input) throws IOException {
        if (input == null) throw new IllegalArgumentException("packet input required");
        String locale = input.readUTF();
        if (locale.length() > MAX_BOUNDARY_CHARS || !locale.chars().allMatch(value -> value < 128)) {
            throw new IOException("hint locale exceeds bound");
        }
        return new CommandLocaleHintPacket(locale, input.readLong());
    }

    public void write(FriendlyByteBuf output) {
        if (output == null) throw new IllegalArgumentException("packet output required");
        output.writeUtf(locale, MAX_BOUNDARY_CHARS);
        output.writeVarLong(sequence);
    }

    public static CommandLocaleHintPacket read(FriendlyByteBuf input) {
        if (input == null) throw new IllegalArgumentException("packet input required");
        return new CommandLocaleHintPacket(input.readUtf(MAX_BOUNDARY_CHARS), input.readVarLong());
    }
}
