package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.WeatherControl;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * disables rain/snow rendering (and the associated sky darkening) while the
 * camera is above the configured altitude. everything below the cutoff keeps
 * vanilla behavior, with an optional smooth gradient band.
 *
 * World#isRaining and World#getPrecipitation are both derived from the rain
 * gradient, so scaling it is enough to clear them as well.
 */
@Mixin(World.class)
public abstract class WorldMixin {
    @Shadow
    public abstract boolean isClient();

    @Inject(method = "getRainGradient(F)F", at = @At("RETURN"), cancellable = true)
    private void noweatherhighercloud$clearRain(float tickProgress, CallbackInfoReturnable<Float> cir) {
        // World is also the superclass of the integrated server's worlds: this
        // mod is visual only, so real weather (mob burning, crop growth, snow
        // layers, the nether's constant 0 gradient, ...) must stay out of it
        if (!this.isClient()) {
            return;
        }
        // record the raw gradient before fading so cloud density (and the
        // inside-cloud snow effect) can react to the world's weather state
        // regardless of the camera altitude
        float raw = cir.getReturnValueF();
        WeatherControl.noteRawRainGradient(raw);
        float fade = WeatherControl.rainFade();
        if (fade < 1.0f) {
            cir.setReturnValue(raw * fade);
        }
    }
}
