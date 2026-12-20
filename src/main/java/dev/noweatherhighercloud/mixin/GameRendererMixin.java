package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.cloud.VoxelCloudRenderer;
import dev.noweatherhighercloud.config.ConfigManager;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.render.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * extends the world projection's far plane so it reaches the cloud fade end
 * (clouds.renderDistance), before the matrix is uploaded to the Projection
 * UBO and handed to WorldRenderer#render.
 *
 * <p>why here: GameRenderer writes the finished matrix into its GPU buffer
 * via RenderSystem.setProjectionMatrix BEFORE calling WorldRenderer#render,
 * so patching the CPU-side copy inside render() would never reach the GPU.
 * getBasicProjectionMatrix returns a freshly built Matrix4f on every call,
 * so rewriting the two far-plane entries at its tail is safe; near plane,
 * fov and aspect stay untouched, and from there on the WHOLE frame (terrain,
 * entities, particles, weather, the vanilla cloud pass and any mod that
 * copies the projection) shares one consistent extended depth space. the
 * custom cloud passes can then rely on the ordinary hardware depth test
 * against the scene depth buffer instead of sampling and re-projecting it
 * themselves - which is what makes cloud-vs-vehicle/entity ordering
 * stable.</p>
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("noweatherhighercloud");

    /** far plane value the last far-plane diagnostic logged; dedupes the log */
    private static float loggedFar = Float.MIN_VALUE;
    private static int farLogs;

    /**
     * the extension target is the cloud fade end (= clouds.renderDistance):
     * geometry at and beyond the fade end is fully transparent anyway, so no
     * extra margin is needed. deliberately NOT larger than that: Distant
     * Horizons owns the projection far plane once a world is loaded (its
     * value is recomputed from its own config every frame and slightly
     * exceeds the vanilla render distance) - rewriting DH's matrix to a
     * different far than DH itself assumes desynchronises the composite
     * depth-space between vanilla terrain and the LoD layer. so the rule is:
     * extend only when the CURRENT far plane does not even reach the cloud
     * fade end (i.e. DH is absent or its distance is smaller than the cloud
     * disk), and otherwise leave whoever owns the far plane alone.
     */
    @Inject(method = "getBasicProjectionMatrix", at = @At("TAIL"))
    private void noweatherhighercloud$extendCloudFarPlane(float fovDegrees, CallbackInfoReturnable<Matrix4f> cir) {
        ModConfig root = ConfigManager.get();
        if (root == null || !root.clouds.enabled) {
            return;
        }
        float required = (float) root.clouds.renderDistance;
        Matrix4f matrix = cir.getReturnValue();
        float[] nearFar = VoxelCloudRenderer.extractNearFar(matrix);
        if (nearFar == null) {
            return;
        }
        if (nearFar[1] >= required) {
            // another mod (typically Distant Horizons) already extended the
            // far plane past the cloud disk - leave its projection alone
            if (farLogs < 4 && nearFar[1] != loggedFar) {
                farLogs++;
                loggedFar = nearFar[1];
                LOGGER.info("world far plane {} already covers the cloud disk (needed {}); no extension applied",
                        nearFar[1], required);
            }
            return;
        }
        if (farLogs < 4 && nearFar[1] != loggedFar) {
            farLogs++;
            loggedFar = nearFar[1];
            LOGGER.info("extending world far plane {} -> {} so terrain, entities and clouds share one depth space",
                    nearFar[1], required);
        }
        float n = nearFar[0];
        float f = required;
        matrix.m22(-(f + n) / (f - n));
        matrix.m23(-2.0f * f * n / (f - n));
    }
}
