package com.player2.playerengine.agentic.resume.minecraft;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

/** Bounded deterministic ItemStack payload used by persisted custody transfer journals. */
public final class MinecraftCustodyTransferPayload {

    public static final String CODEC_ID = "itemstack_snbt_v1";

    private MinecraftCustodyTransferPayload() {}

    public static Encoded encode(ServerLevel world, ItemStack stack) {
        if (stack.isEmpty()) throw new IllegalArgumentException("cannot persist an empty transfer payload");
        CompoundTag tag = stack.save(new CompoundTag());
        byte[] bytes = tag.toString().getBytes(StandardCharsets.UTF_8);
        return new Encoded(Base64.getEncoder().encodeToString(bytes), sha256(bytes));
    }

    public static Encoded encodeOptional(ServerLevel world, ItemStack stack) {
        return stack.isEmpty() ? new Encoded("", "") : encode(world, stack);
    }

    public static ItemStack decode(ServerLevel world, String base64, String expectedSha256) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException invalidBase64) {
            throw new IllegalArgumentException("invalid custody transfer payload", invalidBase64);
        }
        if (!sha256(bytes).equals(expectedSha256)) {
            throw new IllegalArgumentException("custody transfer payload digest mismatch");
        }
        try {
            CompoundTag tag = TagParser.parseTag(new String(bytes, StandardCharsets.UTF_8));
            ItemStack decoded = ItemStack.of(tag);
            if (decoded.isEmpty()) {
                throw new IllegalArgumentException("invalid custody transfer ItemStack");
            }
            return decoded;
        } catch (CommandSyntaxException invalidTag) {
            throw new IllegalArgumentException("invalid custody transfer ItemStack tag", invalidTag);
        }
    }

    public static ItemStack decodeOptional(ServerLevel world, String base64, String expectedSha256) {
        if (base64.isEmpty() || expectedSha256.isEmpty()) {
            if (!base64.isEmpty() || !expectedSha256.isEmpty()) {
                throw new IllegalArgumentException("optional custody payload/digest mismatch");
            }
            return ItemStack.EMPTY;
        }
        return decode(world, base64, expectedSha256);
    }

    public static boolean exactPayloadMatches(
            ServerLevel world,
            ItemStack live,
            String base64,
            String expectedSha256
    ) {
        ItemStack expected = decodeOptional(world, base64, expectedSha256);
        return exactStackMatches(live, expected);
    }

    /** Exact item, count, and component equality, with empty matching only empty. */
    public static boolean exactStackMatches(ItemStack live, ItemStack expected) {
        return live.getCount() == expected.getCount()
                && (expected.isEmpty() ? live.isEmpty()
                : ItemStack.isSameItemSameTags(live, expected));
    }

    public static String componentSha256(ServerLevel world, ItemStack stack) {
        if (stack.isEmpty()) throw new IllegalArgumentException("empty stack has no component digest");
        return encode(world, stack.copyWithCount(1)).sha256();
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public record Encoded(String base64, String sha256) {}
}
