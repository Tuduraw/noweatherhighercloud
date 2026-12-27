package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.WeatherControl;
import dev.noweatherhighercloud.cloud.CloudManager;
import net.minecraft.client.render.WeatherRendering;
import net.minecraft.client.render.state.WeatherRenderState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * inside-clouds snow effect ({@code clouds.snowInside}): while the camera is
 * inside the volume of a custom cloud - shaped by the actual cloud geometry,
 * not just the altitude band - precipitation is rendered as snow regardless
 * of the world's weather.
 *
 * vanilla gates precipitation twice, so both gates are adjusted here:
 * <ol>
 *   <li>{@code buildPrecipitationPieces} bails out when the rain gradient is
 *       0 (clear weather) - the intensity is boosted right after it is
 *       assigned, so only the precipitation state is touched;</li>
 *   <li>each column's precipitation type comes from the biome
 *       ({@code getPrecipitationAt}) - RAIN and NONE are turned into SNOW
 *       while inside a cloud.</li>
 * </ol>
 */
@Mixin(WeatherRendering.class)
public abstract class WeatherRenderingMixin {
    /**
     * minimum intensity used for the inside-cloud snow effect in clear
     * weather. the precipitation renderer multiplies it by ~0.8 for the
     * alpha of nearby pieces, so 0.6 stays clearly visible against the
     * bright cloud background without looking like a full blizzard.
     */
    private static final float INSIDE_SNOW_INTENSITY = 0.6f;

    /**
     * right after {@code state.intensity} is assigned from the (altitude-
     * faded) rain gradient: inside a cloud it is replaced by the pre-fade
     * gradient, but at least {@link #INSIDE_SNOW_INTENSITY}. snow thus falls
     * there even on clear days, stays weather-reactive in storms, and does
     * not thin out while climbing through the altitude fade band (which is
     * placed inside the clouds precisely so that this snow masks it).
     *
     * the handler must declare every parameter of the target method, in
     * order, followed by the CallbackInfo - only {@code state} is used.
     */
    @Inject(method = "buildPrecipitationPieces",
            at = @At(value = "FIELD", target = "Lnet/minecraft/client/render/state/WeatherRenderState;intensity:F",
                    opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER))
    private void noweatherhighercloud$boostInsideSnow(World world, int ticks, float tickProgress,
                                                       Vec3d cameraPos, WeatherRenderState state, CallbackInfo ci) {
        if (CloudManager.isCameraInsideCloud()) {
            state.intensity = Math.max(WeatherControl.rawRainGradient(), INSIDE_SNOW_INTENSITY);
        }
    }

    /**
     * while the camera is inside a cloud, every column reports snow: rain
     * becomes snow (the visual switch) and otherwise precipitation-free
     * biomes (e.g. deserts) start snowing inside the cloud too. the rain
     * splash particles and rain sounds are gated on RAIN in
     * {@code addParticlesAndSound}, so they are suppressed here as well.
     */
    @Inject(method = "getPrecipitationAt(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/world/biome/Biome$Precipitation;", at = @At("RETURN"), cancellable = true)
    private void noweatherhighercloud$snowInside(World world, BlockPos pos, CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (cir.getReturnValue() == Biome.Precipitation.SNOW || !CloudManager.isCameraInsideCloud()) {
            return;
        }
        // never fabricate snow over unloaded chunks (the vanilla method
        // reports NONE for those as well)
        if (world.getChunkManager().isChunkLoaded(ChunkSectionPos.getSectionCoord(pos.getX()),
                ChunkSectionPos.getSectionCoord(pos.getZ()))) {
            cir.setReturnValue(Biome.Precipitation.SNOW);
        }
    }
}
