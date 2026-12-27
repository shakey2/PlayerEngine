package com.player2.playerengine.enchanting.neoforge;

import com.player2.playerengine.enchanting.EnchantingPlatform;
import com.player2.playerengine.enchanting.EnchantingPlatformImpl;

/** NeoForge target for the common Architectury platform seam. */
public final class EnchantingPlatformLoaderImpl {
    private EnchantingPlatformLoaderImpl() {
    }

    public static EnchantingPlatform get() {
        return EnchantingPlatformImpl.INSTANCE;
    }
}
