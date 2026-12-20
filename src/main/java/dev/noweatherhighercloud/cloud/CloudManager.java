package dev.noweatherhighercloud.cloud;

import dev.noweatherhighercloud.WeatherControl;
import dev.noweatherhighercloud.config.ConfigManager;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.entity.Entity;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

/**
 * orchestrates the custom cloud rendering.
 *
 * all state lives here; the actual draw work is delegated to either the voxel
 * ("3D-ified vanilla") renderer or the volumetric (raymarched) renderer,
 * selectable through clouds.style. the renderers are (re)created whenever the
 * style, quality or seed changes, or when the config file is hot-reloaded.
 */
public final class CloudManager {
    /** per-frame captures taken from WorldRenderer#render (see WorldRendererMixin) */
    @Nullable
    private static Camera camera;
    @Nullable
    private static Matrix4f projectionMatrix;
    /** rotation-only model matrix the terrain depth buffer was written with */
    @Nullable
    private static Matrix4f positionMatrix;

    /** accumulated wind drift in blocks; advanced once per client tick */
    private static volatile double windOffset;

    /**
     * memoized result of {@link #isCameraInsideCloud()} for the current tick:
     * the test runs multi-octave noise and is asked once per precipitation
     * column while building the weather state, so it must not run more than
     * once per tick. invalidated by {@link #onClientTick()}.
     */
    private static boolean insideCloudCache;
    private static boolean insideCloudCacheValid;

    @Nullable
    private static VoxelCloudRenderer voxelRenderer;
    @Nullable
    private static VolumetricCloudRenderer volumetricRenderer;
    /** identity of the last config snapshot the renderers were built from;
     *  ConfigManager.load() always installs a fresh ModConfig instance, so an
     *  identity change is exactly a "config changed" signal */
    @Nullable
    private static ModConfig lastConfigRoot;

    private CloudManager() {
    }

    public static void onClientTick() {
        windOffset += ConfigManager.get().clouds.windSpeed / 20.0;
        insideCloudCacheValid = false;
        WeatherControl.updateBiomeFactor();
    }

    /**
     * called at the head of every WorldRenderer#render; stores per-frame data.
     * the projection stored here is the one GameRenderer pushes for the world
     * geometry (view bobbing / hurt tilt / nausea baked in), i.e. exactly the
     * matrix the scene depth buffer was written with. positionMatrix is the
     * rotation-only model matrix of the same depth write (terrain vertices are
     * camera-relative), needed to build a world-space inverse view-projection.
     *
     * <p>both matrices are copied, not stored by reference: other mods on the
     * render thread (far-plane / view-distance patches) may mutate the
     * instances GameRenderer passes around between this capture and the
     * frame-graph execution later in the same frame. the cloud passes parse
     * near/far from and reconstruct their view-projection from these copies,
     * so a mid-frame mutation cannot turn them into garbage halfway through
     * the frame (which used to skip the extended far plane and corrupt the
     * manual depth-occlusion space).</p>
     */
    public static void onWorldRenderBegin(Camera camera, Matrix4f projectionMatrix, Matrix4f positionMatrix) {
        CloudManager.camera = camera;
        CloudManager.projectionMatrix = new Matrix4f(projectionMatrix);
        CloudManager.positionMatrix = new Matrix4f(positionMatrix);
    }

    /**
     * true while the camera sits inside the volume of a custom cloud. the test
     * is shaped by the actual cloud geometry (voxel cells / raymarched density,
     * including cumulonimbus towers), not just the altitude band, so the
     * inside-clouds snow effect only runs where clouds really are.
     */
    public static boolean isCameraInsideCloud() {
        if (!insideCloudCacheValid) {
            insideCloudCache = computeInsideCloud();
            insideCloudCacheValid = true;
        }
        return insideCloudCache;
    }

    private static boolean computeInsideCloud() {
        ModConfig.Clouds cfg = ConfigManager.get().clouds;
        if (!cfg.enabled || !cfg.snowInside) {
            return false;
        }
        Entity camera = MinecraftClient.getInstance().getCameraEntity();
        if (camera == null) {
            return false;
        }
        double x = camera.getX();
        double y = camera.getY();
        double z = camera.getZ();
        if (voxelRenderer != null) {
            return voxelRenderer.isInside(x, y, z);
        }
        if (volumetricRenderer != null) {
            return volumetricRenderer.isInside(x, y, z);
        }
        return false;
    }

    /**
     * renderer body of the injected frame pass; runs on the render thread with
     * the custom pass's framebuffer bound as the current framebuffer.
     */
    public static void renderIntoCurrentFramebuffer() {
        MinecraftClient client = MinecraftClient.getInstance();
        Camera cam = camera;
        Matrix4f proj = projectionMatrix;
        Matrix4f pos = positionMatrix;
        if (cam == null || proj == null || pos == null || client.world == null) {
            return;
        }
        ModConfig root = ConfigManager.get();
        if (root != lastConfigRoot) {
            closeRenderers();
            lastConfigRoot = root;
            ModConfig.Clouds cfg = root.clouds;
            if (cfg.style == ModConfig.Style.VOXEL) {
                voxelRenderer = new VoxelCloudRenderer(resolveSeed(cfg), cfg);
            } else {
                volumetricRenderer = new VolumetricCloudRenderer(resolveSeed(cfg), cfg);
            }
        }
        // Distant Horizons composites its LoD terrain without writing the main
        // depth buffer, so clouds cannot be depth-occluded by LoD through the
        // hardware depth test alone. DH keeps the LoD depth in its own FBO;
        // when reachable (and enabled), it is handed to the renderers so they
        // can occlude against it as well. null = plain main-depth occlusion.
        //
        // altitude gate: once the camera reaches the BOTTOM of the cloud
        // layer (entering the clouds is already "above the terrain"), the
        // LoD depth comparison becomes unreliable at the huge
        // cloud-to-terrain distances involved (clouds get wrongly hidden by
        // the LoD surface below), so the LoD occlusion
        // is disabled automatically there and re-enabled once the camera is
        // back below the layer. a small hysteresis band prevents flipping
        // every frame while hovering right at the boundary. main-depth
        // occlusion by real terrain always stays active.
        com.mojang.blaze3d.textures.GpuTextureView lodDepthView = null;
        float lodReverseZ = 0.0f;
        float dhNear = -1.0f;
        float dhFar = -1.0f;
        lodAutoDisabled = isAboveCloudLayer(root.clouds, cam.getCameraPos().y, lodAutoDisabled);
        if (root.clouds.enabled && root.clouds.lodOcclusion && !lodAutoDisabled) {
            lodDepthView = DhDepthBridge.depthView();
            if (lodDepthView != null) {
                float reverseZ = DhDepthBridge.depthReverseZ();
                if (reverseZ < 0.0f) {
                    // the LoD depth buffer's convention could not be determined.
                    // guessing wrong erases every cloud (an empty REVERSE_Z
                    // buffer reads as "occluder at the near plane" everywhere),
                    // so this frame falls back to main-depth occlusion.
                    lodDepthView = null;
                } else {
                    lodReverseZ = reverseZ;
                    // DH's depth buffer lives in its own projection space
                    // (world projection copy with DH's clip planes), so the
                    // shader can only compare it against the clouds after
                    // linearizing both to view distances - which needs DH's
                    // near/far. unknown planes = no comparable space = skip
                    // LoD occlusion this frame instead of guessing.
                    dhNear = DhDepthBridge.nearClipBlocks();
                    dhFar = DhDepthBridge.farClipBlocks();
                    if (!(dhNear > 0.0f) || !(dhFar > dhNear)) {
                        lodDepthView = null;
                    }
                }
            }
        }
        if (voxelRenderer != null) {
            voxelRenderer.render(cam, proj, pos, windOffset, lodDepthView, lodReverseZ, dhNear, dhFar);
        } else if (volumetricRenderer != null) {
            volumetricRenderer.render(cam, proj, pos, windOffset, lodDepthView, lodReverseZ, dhNear, dhFar);
        }
    }

    /**
     * hysteresis band (blocks) of the LoD-occlusion altitude gate: the gate
     * turns off at the cloud-layer bottom and only turns back on this far
     * below it, so slowly crossing the boundary cannot flip the occlusion on
     * and off every frame.
     */
    private static final double LOD_GATE_HYSTERESIS = 16.0;
    /** current state of the altitude gate (see {@link #isAboveCloudLayer}) */
    private static boolean lodAutoDisabled;

    /**
     * true while the camera sits at or above the bottom of the cloud layer
     * (clouds.height - entering the clouds already puts the camera above
     * the LoD-relevant range), where the LoD depth comparison is
     * skipped automatically. {@code wasDisabled} carries the previous state
     * for the hysteresis band.
     */
    private static boolean isAboveCloudLayer(ModConfig.Clouds cfg, double cameraY, boolean wasDisabled) {
        double layerBottom = cfg.height;
        return wasDisabled ? cameraY > layerBottom - LOD_GATE_HYSTERESIS
                : cameraY >= layerBottom;
    }

    private static long resolveSeed(ModConfig.Clouds cfg) {
        if (cfg.seed != 0) {
            return cfg.seed;
        }
        // World does not expose its seed client-side; use a stable default so the
        // cloud layout is consistent across restarts. Set clouds.seed for variety.
        return 0x5EEDC10DL;
    }

    private static void closeRenderers() {
        if (voxelRenderer != null) {
            voxelRenderer.close();
            voxelRenderer = null;
        }
        if (volumetricRenderer != null) {
            volumetricRenderer.close();
            volumetricRenderer = null;
        }
    }
}
