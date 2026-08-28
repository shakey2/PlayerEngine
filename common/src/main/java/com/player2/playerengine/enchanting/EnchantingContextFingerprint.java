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

/** Ordered bookshelf/provider fingerprint bound to a frozen offer. */
public final class EnchantingContextFingerprint {
    private static final int MAX_OBSERVATIONS = 128;
    private final List<EnchantingPlatform.ShelfObservation> observations;
    private final float runningPower;
    private final int helperPower;
    private final String digest;

    private EnchantingContextFingerprint(
            List<EnchantingPlatform.ShelfObservation> observations,
            float runningPower,
            int helperPower,
            String digest) {
        this.observations = List.copyOf(observations);
        this.runningPower = runningPower;
        this.helperPower = helperPower;
        this.digest = digest;
    }

    public static EnchantingContextFingerprint capture(
            List<EnchantingPlatform.ShelfObservation> observations,
            float runningPower) {
        Objects.requireNonNull(observations, "observations");
        if (observations.size() > MAX_OBSERVATIONS) {
            throw new IllegalArgumentException("too many shelf observations");
        }
        int helperPower = (int) runningPower;
        return new EnchantingContextFingerprint(
                observations,
                runningPower,
                helperPower,
                digest(observations, runningPower, helperPower));
    }

    public List<EnchantingPlatform.ShelfObservation> observations() {
        return observations;
    }

    public float runningPower() {
        return runningPower;
    }

    public int helperPower() {
        return helperPower;
    }

    public String digest() {
        return digest;
    }

    public boolean sameDigest(EnchantingContextFingerprint other) {
        return other != null && digest.equals(other.digest);
    }

    private static String digest(
            List<EnchantingPlatform.ShelfObservation> observations,
            float runningPower,
            int helperPower) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(4096);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(observations.size());
            for (EnchantingPlatform.ShelfObservation observation : observations) {
                out.writeLong(observation.offset().asLong());
                writeString(out, observation.providerId().toString());
                writeString(out, observation.providerProperties());
                writeString(out, observation.transmitterId().toString());
                writeString(out, observation.transmitterProperties());
                out.writeBoolean(observation.valid());
                out.writeInt(Float.floatToRawIntBits(observation.rawBonus()));
                out.writeInt(Float.floatToRawIntBits(observation.powerContribution()));
            }
            out.writeInt(Float.floatToRawIntBits(runningPower));
            out.writeInt(helperPower);
            out.flush();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("unable to hash enchanting context", exception);
        }
    }

    static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1024) {
            throw new IllegalArgumentException("fingerprint field exceeds 1024 UTF-8 bytes");
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }
}
