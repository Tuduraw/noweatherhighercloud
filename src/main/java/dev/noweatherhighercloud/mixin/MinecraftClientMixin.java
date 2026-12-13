package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.client.CloudKeybind;
import dev.noweatherhighercloud.cloud.CloudManager;
import dev.noweatherhighercloud.config.ConfigManager;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * drives config hot-reload polling, the cloud wind animation clock and the
 * in-game settings keybind.
 */
@Mixin(MinecraftClient.class)
public abstract class MinecraftClientMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void noweatherhighercloud$onTick(CallbackInfo ci) {
        ConfigManager.onClientTick();
        CloudManager.onClientTick();
        CloudKeybind.onTick();
    }
}
