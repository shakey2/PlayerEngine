package com.player2.playerengine.mixins.client;

import com.player2.playerengine.telemetry.TelemetryRunTag;
import net.minecraft.SystemReport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Opt-in telemetry (user telemetry plan 6.3, ZAR-673 T1): every system report this JVM builds (each crash report has
 * one) carries this run's tag as the detail {@code PlayerEngine Run Tag}, so a later start can tell this run's crash
 * reports from any other run's without inferring anything from times. The tag is random and stays on this computer;
 * the mod writes no file for it, and the telemetry reader removes the detail before anything is kept. Optional target,
 * every failure contained: crash reporting is never affected. Same constructor and {@code setDetail(String, String)} in
 * 1.20.1.
 */
@Mixin(SystemReport.class)
public abstract class SystemReportRunTagMixin {
    @Inject(method = "<init>", at = @At("RETURN"), require = 0)
    private void playerengine$telemetryRunTag(CallbackInfo callback) {
        try {
            String tag = TelemetryRunTag.current();
            if (tag != null) {
                ((SystemReport) (Object) this).setDetail(TelemetryRunTag.MARKER, tag);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // telemetry never affects crash reporting
        }
    }
}
