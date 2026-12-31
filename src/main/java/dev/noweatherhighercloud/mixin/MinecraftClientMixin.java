package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.client.CloudKeybind;
import dev.noweatherhighercloud.cloud.CloudManager;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * drives the cloud wind animation clock, the biome weather factor and the
 * in-game settings keybind.
 */
@Mixin(MinecraftClient.class)
public abstract class MinecraftClientMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void noweatherhighercloud$onTick(CallbackInfo ci) {
        CloudManager.onClientTick();
        CloudKeybind.onTick();
    }
}
