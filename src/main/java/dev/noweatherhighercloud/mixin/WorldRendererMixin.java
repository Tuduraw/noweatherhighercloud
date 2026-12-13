package dev.noweatherhighercloud.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import dev.noweatherhighercloud.cloud.CloudManager;
import dev.noweatherhighercloud.config.ConfigManager;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.DefaultFramebufferSet;
import net.minecraft.client.render.FrameGraphBuilder;
import net.minecraft.client.render.FramePass;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.util.Handle;
import net.minecraft.client.util.memory.ObjectAllocator;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * inserts the custom cloud rendering pass into the world frame graph.
 *
 * the pass is added right before the vanilla weather pass, chained onto the
 * main framebuffer exactly like the vanilla passes do, and is fully independent
 * of the vanilla cloud system (it also runs when the vanilla Clouds setting is
 * OFF). when clouds.enabled is false nothing is injected into the graph at all.
 */
@Mixin(WorldRenderer.class)
public abstract class WorldRendererMixin {
    @Shadow
    @Final
    private DefaultFramebufferSet framebufferSet;

    /**
     * captures the camera and both matrices for the current frame; the
     * volumetric renderer needs them to build an inverse view-projection for
     * ray unprojection and scene-depth occlusion.
     *
     * IMPORTANT #1: this uses the basicProjectionMatrix parameter, NOT the
     * projectionMatrix parameter. GameRenderer bakes the view-bobbing, hurt
     * tilt and nausea distortion into basicProjectionMatrix right before
     * pushing it via RenderSystem.setProjectionMatrix, and the scene depth
     * buffer is written with exactly that matrix. Unprojecting the depth with
     * any other projection (the clean projectionMatrix parameter differs
     * whenever view bobbing is active, i.e. while walking) would shear and
     * stretch the reconstructed cloud positions against the world.
     *
     * IMPORTANT #2: positionMatrix (rotation only, no translation) is captured
     * explicitly instead of reading the modelview stack at pass-execution
     * time. Terrain vertices are stored camera-relative (see terrain.vsh:
     * Position + (ChunkPosition - CameraBlockPos) + CameraOffset) and drawn
     * with gl_Position = ProjMat * ModelViewMat * pos where ModelViewMat is
     * this very positionMatrix (per-chunk ChunkSection UBO). The scene depth
     * buffer therefore encodes P * R * (v - camPos), and unprojecting it only
     * yields world coordinates when the inverse view-projection includes the
     * matching camera translation.
     */
    @Inject(method = "render(Lnet/minecraft/client/util/memory/ObjectAllocator;Lnet/minecraft/client/render/RenderTickCounter;ZLnet/minecraft/client/render/Camera;Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Lorg/joml/Vector4f;Z)V", at = @At("HEAD"))
    private void noweatherhighercloud$captureFrame(ObjectAllocator allocator, RenderTickCounter tickCounter, boolean renderBlockOutline, Camera camera, Matrix4f positionMatrix, Matrix4f basicProjectionMatrix, Matrix4f projectionMatrix, GpuBufferSlice fogBuffer, Vector4f fogColor, boolean renderSky, CallbackInfo ci) {
        CloudManager.onWorldRenderBegin(camera, basicProjectionMatrix, positionMatrix);
    }

    /**
     * creates the "noweatherhighercloud:clouds" frame pass. always renders into
     * the main framebuffer so that the volumetric style can depth-test against
     * the real scene depth (terrain, entities).
     */
    @Inject(method = "renderWeather(Lnet/minecraft/client/render/FrameGraphBuilder;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V", at = @At("HEAD"))
    private void noweatherhighercloud$insertCloudPass(FrameGraphBuilder frameGraphBuilder, GpuBufferSlice fogBuffer, CallbackInfo ci) {
        if (!ConfigManager.get().clouds.enabled) {
            return;
        }
        FramePass framePass = frameGraphBuilder.createPass("noweatherhighercloud:clouds");
        Handle<net.minecraft.client.gl.Framebuffer> main = this.framebufferSet.mainFramebuffer;
        this.framebufferSet.mainFramebuffer = framePass.transfer(main);
        framePass.setRenderer(CloudManager::renderIntoCurrentFramebuffer);
    }
}
