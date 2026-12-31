package dev.noweatherhighercloud.cloud;

import dev.noweatherhighercloud.WeatherControl;
import dev.noweatherhighercloud.config.ConfigManager;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

/**
 * orchestrates the custom cloud rendering.
 *
 * all state lives here; the actual draw work is delegated to either the voxel
 * ("3D-ified vanilla") renderer or the volumetric (raymarched) renderer,
 * selectable through clouds.style. the renderer is recreated on every config
 * change (settings screen or {@code /nhc reload}).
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
    private static double windOffset;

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
     * frame-graph execution later in the same frame.</p>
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
        if (camera == null) {
            return false;
        }
        // the camera itself, not the entity it follows: the entity position is
        // at its feet, and several blocks away in third person
        Vec3d pos = camera.getCameraPos();
        if (voxelRenderer != null) {
            return voxelRenderer.isInside(pos);
        }
        return volumetricRenderer != null && volumetricRenderer.isInside(pos);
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
                voxelRenderer = new VoxelCloudRenderer(cfg);
            } else {
                volumetricRenderer = new VolumetricCloudRenderer(cfg);
            }
        }
        // Distant Horizons composites its LoD terrain without writing the main
        // depth buffer, so clouds cannot be occluded by LoD through that
        // alone. DH keeps the LoD depth in its own texture; when reachable
        // (and enabled) it is handed to the renderers so they can occlude
        // against it as well. null = plain main-depth occlusion.
        //
        // altitude gate: from the bottom of the cloud layer upwards the LoD
        // terrain lies below/behind the clouds, so the test is switched off
        // there. a small hysteresis band prevents flipping every frame while
        // hovering right at the boundary. main-depth occlusion by real
        // terrain always stays active.
        lodAutoDisabled = isAboveCloudLayer(root.clouds, cam.getCameraPos().y, lodAutoDisabled);
        LodDepth lodDepth = root.clouds.lodOcclusion && !lodAutoDisabled ? DhDepthBridge.current() : null;
        if (voxelRenderer != null) {
            voxelRenderer.render(cam, pos, windOffset, lodDepth);
        } else if (volumetricRenderer != null) {
            volumetricRenderer.render(cam, proj, pos, windOffset, lodDepth);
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
