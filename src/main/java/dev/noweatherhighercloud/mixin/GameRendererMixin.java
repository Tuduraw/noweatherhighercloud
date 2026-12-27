package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.config.ConfigManager;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.render.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * extends the world projection's far plane so it reaches the cloud fade end
 * (clouds.renderDistance).
 *
 * <p>vanilla builds the projection from getFarPlaneDistance(), so raising that
 * value keeps the whole frame (terrain, entities, weather, clouds) in one
 * consistent depth space and the voxel clouds can use the ordinary hardware
 * depth test. geometry at and beyond the fade end is fully transparent, so no
 * extra margin is needed; a far plane that already reaches it is left alone.</p>
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @Inject(method = "getFarPlaneDistance()F", at = @At("RETURN"), cancellable = true)
    private void noweatherhighercloud$extendFarPlane(CallbackInfoReturnable<Float> cir) {
        ModConfig.Clouds clouds = ConfigManager.get().clouds;
        if (clouds.enabled && cir.getReturnValueF() < clouds.renderDistance) {
            cir.setReturnValue((float) clouds.renderDistance);
        }
    }
}
