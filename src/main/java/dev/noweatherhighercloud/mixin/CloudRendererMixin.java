package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.config.ConfigManager;
import net.minecraft.client.option.CloudRenderMode;
import net.minecraft.client.render.CloudRenderer;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * OPTIONAL vanilla cloud cancellation.
 *
 * This is disabled by default (clouds.hideVanillaClouds = false): cloud rendering
 * is a common target of rendering mods, so this mod does not touch the vanilla
 * cloud layer unless the user explicitly opts in. When disabled here but still
 * unwanted, hide vanilla clouds via Options > Video Settings > Clouds > OFF or
 * via the rendering mod's own settings.
 */
@Mixin(CloudRenderer.class)
public abstract class CloudRendererMixin {
    @Inject(method = "renderClouds(ILnet/minecraft/client/option/CloudRenderMode;FLnet/minecraft/util/math/Vec3d;JF)V", at = @At("HEAD"), cancellable = true)
    private void noweatherhighercloud$hideVanilla(int color, CloudRenderMode mode, float cloudHeight, Vec3d cameraPos, long worldTime, float tickProgress, CallbackInfo ci) {
        if (ConfigManager.get().clouds.hideVanillaClouds) {
            ci.cancel();
        }
    }
}
