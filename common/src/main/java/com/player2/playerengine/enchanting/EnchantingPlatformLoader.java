package com.player2.playerengine.enchanting;

import dev.architectury.injectables.annotations.ExpectPlatform;

/** Loader-neutral Architectury seam for the enchanting platform adapter. */
public final class EnchantingPlatformLoader {
    private EnchantingPlatformLoader() {
    }

    @ExpectPlatform
    public static EnchantingPlatform get() {
        throw new AssertionError("Architectury did not inject EnchantingPlatformLoader#get");
    }
}
