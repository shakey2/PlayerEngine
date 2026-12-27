package com.player2.playerengine.enchanting;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import net.minecraft.world.item.enchantment.EnchantmentInstance;

/** SHA-256 digest of an ordered hidden candidate/result list. */
public record EnchantingHiddenDigest(String value) {
    public EnchantingHiddenDigest {
        Objects.requireNonNull(value, "value");
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("hidden digest must be lowercase SHA-256 hex");
        }
    }

    public static EnchantingHiddenDigest ofCandidates(List<EnchantingPlatform.EnchantmentCandidate> candidates) {
        Objects.requireNonNull(candidates, "candidates");
        if (candidates.size() > 4096) {
            throw new IllegalArgumentException("candidate list exceeds deterministic bound");
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(1024);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(candidates.size());
            for (EnchantingPlatform.EnchantmentCandidate candidate : candidates) {
                writeString(out, candidate.id().toString());
            }
            out.flush();
            return new EnchantingHiddenDigest(hash(bytes.toByteArray()));
        } catch (IOException exception) {
            throw new IllegalStateException("unable to hash candidate list", exception);
        }
    }

    public static EnchantingHiddenDigest ofResults(
            List<EnchantmentInstance> results,
            EnchantingPlatform platform) {
        Objects.requireNonNull(results, "results");
        Objects.requireNonNull(platform, "platform");
        if (results.size() > 256) {
            throw new IllegalArgumentException("hidden result list exceeds deterministic bound");
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(1024);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(results.size());
            for (EnchantmentInstance result : results) {
                String id = platform.idOf(result.enchantment)
                        .map(Object::toString)
                        .orElse("[unregistered]");
                writeString(out, id);
                out.writeInt(result.level);
            }
            out.flush();
            return new EnchantingHiddenDigest(hash(bytes.toByteArray()));
        } catch (IOException exception) {
            throw new IllegalStateException("unable to hash hidden result", exception);
        }
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 256) {
            throw new IllegalArgumentException("digest id exceeds bound");
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}
