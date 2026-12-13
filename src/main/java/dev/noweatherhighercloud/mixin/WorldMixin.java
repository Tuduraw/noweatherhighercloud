package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.WeatherControl;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * disables rain/snow rendering (and the associated sky darkening) while the
 * camera is above the configured altitude. everything below the cutoff keeps
 * vanilla behavior, with an optional smooth gradient band.
 */
@Mixin(World.class)
public abstract class WorldMixin {
    /**
     * rain intensity is scaled by the camera fade so precipitation fades out
     * smoothly while climbing through the gradient band.
     */
    @Inject(method = "getRainGradient(F)F", at = @At("RETURN"), cancellable = true)
    private void noweatherhighercloud$clearRain(float tickProgress, CallbackInfoReturnable<Float> cir) {
        // record the raw gradient before fading so cloud density (and the
        // inside-cloud snow effect) can react to the world's weather state
        // regardless of the camera altitude
        float raw = cir.getReturnValueF();
        WeatherControl.noteRawRainGradient(raw);
        // both fades are independent multipliers on the same gradient:
        // the altitude clear (no rain above the cutoff) and the dry-biome
        // clear (desert & co. never get rain, so no rain darkening there
        // either, even while the world weather is rainy)
        float fade = WeatherControl.cameraFade() * WeatherControl.biomeRainFactor();
        if (fade < 1.0f) {
            cir.setReturnValue(raw * fade);
        }
    }

    /**
     * above the cutoff no precipitation falls at all; inside the gradient band
     * vanilla column logic is kept and the intensity fade above handles the rest.
     */
    @Inject(method = "getPrecipitation(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/world/biome/Biome$Precipitation;", at = @At("HEAD"), cancellable = true)
    private void noweatherhighercloud$clearPrecipitation(net.minecraft.util.math.BlockPos pos, CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (WeatherControl.cameraFade() <= 0.0f) {
            cir.setReturnValue(Biome.Precipitation.NONE);
        }
    }
}
