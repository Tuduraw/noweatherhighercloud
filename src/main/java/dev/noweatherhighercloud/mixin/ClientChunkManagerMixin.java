package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.WeatherControl;
import net.minecraft.client.world.ClientChunkManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** tells the biome weather factor when the client's biome data changes */
@Mixin(ClientChunkManager.class)
public abstract class ClientChunkManagerMixin {
    @Inject(method = "loadChunkFromPacket", at = @At("RETURN"))
    private void noweatherhighercloud$onChunk(CallbackInfoReturnable<?> cir) {
        WeatherControl.markBiomesDirty();
    }

    /** e.g. /fillbiome */
    @Inject(method = "onChunkBiomeData", at = @At("RETURN"))
    private void noweatherhighercloud$onBiomes(CallbackInfo ci) {
        WeatherControl.markBiomesDirty();
    }
}
