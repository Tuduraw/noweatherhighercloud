package dev.noweatherhighercloud.cloud;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.noweatherhighercloud.NoWeatherHigherCloud;
import dev.noweatherhighercloud.WeatherControl;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.GpuSampler;
import net.minecraft.client.gl.MappableRingBuffer;
import net.minecraft.client.gl.UniformType;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * screen-space raymarched volumetric clouds.
 *
 * draws one fullscreen triangle after the scene: a fragment shader marches a
 * ray through the cloud slab, shapes it with 3D FBM noise, lights it with a
 * cheap multi-step sun shadow and occludes it against the real scene depth
 * (unprojected through the split InvProj / RotT / CamPos reconstruction below),
 * so clouds correctly appear behind terrain.
 *
 * the projection and position matrices handed to {@link #render} must be the
 * exact ones GameRenderer / WorldRenderer used for the world geometry (the
 * basicProjectionMatrix and positionMatrix parameters of WorldRenderer#render,
 * with view bobbing / hurt tilt / nausea baked into the projection): the
 * scene depth buffer is written with them. they are split into three pieces
 * for the ray reconstruction (inverse projection, transposed rotation,
 * camera position) instead of one combined inverse view-projection - see the
 * comment in {@link #render} for why that matters for world anchoring.
 *
 * when Distant Horizons is present, its LoD depth texture (which never reaches
 * the main depth buffer) is combined with the scene depth via a min(), so
 * clouds also correctly hide behind LoD terrain. the LoD buffer may use the
 * opposite (reverse-Z) depth convention; lodReverseZ carries the conversion
 * factor resolved by {@link DhDepthBridge#depthReverseZ()}.
 */
public class VolumetricCloudRenderer {
    private static final int UBO_SIZE = new Std140SizeCalculator()
            .putMat4f()   // InvProj: inverse world projection (bob/tilt/nausea baked in), camera-independent
            .putMat4f()   // RotT: transpose of the rotation-only position matrix (world = CamPos + RotT * view)
            .putVec3()    // CamPos
            .putVec4()    // CloudA: height, thickness, coverage, density
            .putVec4()    // CloudB: time, sunDir.xyz
            .putVec4()    // Misc: steps, noiseFreq, alphaScale, maxDist
            .putVec4()    // Weather: x = overcast factor (0 = clear, 1 = overcast)
            .putVec4()    // DhInfo: framebuffer width, height, LoD depth available (1/0), LoD reverse-Z flag (1/0)
            .putVec4()    // Occlusion: world near, world far, LoD near, LoD far (-1 = unknown); the
                           // LoD pair converts LoD window depth to a view distance
            .get();

    private static final Vector3f SUN_DIR = new Vector3f(0.45f, 0.75f, 0.3f).normalize();

    private final RenderPipeline pipeline;
    private final ModConfig.Clouds config;
    private final MappableRingBuffer paramsBuffer;
    @Nullable
    private GpuSampler depthSampler;
    /** wind time of the last rendered frame (CloudB.x); kept for {@link #isInside} */
    private float lastTime;

    public VolumetricCloudRenderer(long seed, ModConfig.Clouds config) {
        this.config = config;
        this.pipeline = RenderPipeline.builder()
                .withVertexShader(Identifier.of(NoWeatherHigherCloud.MOD_ID, "core/nhc_volumetric_clouds"))
                .withFragmentShader(Identifier.of(NoWeatherHigherCloud.MOD_ID, "core/nhc_volumetric_clouds"))
                .withBlend(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA)
                .withVertexFormat(VertexFormats.EMPTY, VertexFormat.DrawMode.TRIANGLES)
                .withUniform("CloudParams", UniformType.UNIFORM_BUFFER)
                .withSampler("DhDepth")
                // the fullscreen triangle sits exactly at the (extended) far
                // plane (see nhc_volumetric_clouds.vsh: gl_Position.z = 1.0),
                // so the LEQUAL hardware test hides the raymarched clouds
                // wherever the scene depth buffer has anything (terrain,
                // entities) - stable, sampler-free occlusion in the shared
                // depth space created by GameRendererMixin's far-plane
                // extension. depth stays unwritten (clouds must not hide
                // anything drawn after them). DH LoD terrain never reaches
                // the main depth buffer, so the LoD depth stays a manual
                // test in the fragment shader.
                .withDepthTestFunction(DepthTestFunction.LEQUAL_DEPTH_TEST)
                .withDepthWrite(false)
                .withCull(false)
                .withLocation(Identifier.of(NoWeatherHigherCloud.MOD_ID, "pipeline/nhc_volumetric_clouds"))
                .build();
        this.paramsBuffer = new MappableRingBuffer(() -> "NHC Volumetric Params UBO", 130, UBO_SIZE);
    }

    public void close() {
        this.paramsBuffer.close();
        if (this.depthSampler != null) {
            this.depthSampler.close();
            this.depthSampler = null;
        }
    }

    /**
     * @param projectionMatrix the exact world projection matrix (basicProjectionMatrix)
     *                         the terrain depth buffer was written with
     * @param positionMatrix   the exact rotation-only camera matrix (positionMatrix)
     *                         the terrain depth buffer was written with
     * @param lodDepthView     Distant Horizons' LoD depth texture view for this
     *                         frame, or null when DH is absent/disabled (the shader
     *                         then skips the LoD occlusion term entirely)
     * @param lodReverseZ      depth convention of that view: 0.0 = forward-Z (empty
     *                         = 1.0, same as the main depth buffer), 1.0 = reverse-Z
     *                         (empty = 0.0; the shader converts with 1.0 - x before
     *                         comparing). only meaningful when lodDepthView != null.
     * @param dhNear           DH's own near clip plane in blocks (the projection DH
     *                         wrote its depth buffer with), or a negative value when
     *                         unknown (then the shader skips the LoD occlusion term)
     * @param dhFar            DH's own far clip plane in blocks; see {@code dhNear}
     */
    public void render(Camera camera, Matrix4f projectionMatrix, Matrix4f positionMatrix, double windOffset,
                       @Nullable GpuTextureView lodDepthView, float lodReverseZ,
                       float dhNear, float dhFar) {
        Vec3d camPos = camera.getCameraPos();
        // near/far of the (already far-plane-extended) world projection: the
        // shader converts the LoD window depth to a physical view distance
        // with DH's pair and compares it against the ray distance; the main
        // depth buffer is handled by the hardware depth test now.
        // null = unparseable matrix = skip the LoD occlusion term.
        float[] nearFar = VoxelCloudRenderer.extractNearFar(projectionMatrix);
        Framebuffer framebuffer = MinecraftClient.getInstance().getFramebuffer();
        GpuTextureView colorView = framebuffer.getColorAttachmentView();
        GpuTextureView depthView = framebuffer.getDepthAttachmentView();
        if (colorView == null || depthView == null) {
            return;
        }

        // ray reconstruction is split into three pieces instead of one combined
        // inverse view-projection:
        //
        //     world = CamPos + RotT * (InvProj * clip).xyz / w
        //
        // the terrain depth buffer encodes clip = P_bob * R * (v_world - camPos)
        // (1.21.9+ stores chunk vertices camera-relative; see terrain.vsh). the
        // old single InvViewProj = (P * R * T(-cam))^-1 = T(cam) * R^T * P^-1
        // carried matrix entries of ~|camPos| * 10 (e.g. ~164k at |coords| ~ 16k).
        // the shader's far-plane unprojection then cancelled those huge entries
        // down to p.w ~ 1/far in float32, and the rounding error of the entries
        // (~0.015 blocks at 16k coords) dominated the tiny result - the
        // reconstructed ray direction drifted with the camera position (clouds
        // sliding ~2 blocks per 10 blocks walked, proportional to world coords).
        //
        // splitting it keeps every uploaded entry small: InvProj is inverted in
        // double precision here (entries stay O(1/near) ~ 10, camera position
        // independent), RotT is exactly orthonormal, and the residual float32
        // cancellation at the far plane only rescales the unprojected vector
        // radially, which the shader's normalize() removes exactly - the ray
        // direction is now camera-position independent, so the clouds stay
        // world-anchored like the VOXEL style does.
        Matrix4d invProj = new Matrix4d(projectionMatrix).invert(new Matrix4d());
        Matrix4f rotT = new Matrix4f(positionMatrix).transpose();

        float cx = (float) camPos.x;
        float cy = (float) camPos.y;
        float cz = (float) camPos.z;

        if (this.depthSampler == null) {
            this.depthSampler = RenderSystem.getDevice().createSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
        }

        int steps = switch (this.config.quality) {
            case LOW -> 24;
            case MEDIUM -> 48;
            case HIGH -> 96;
        };
        float maxDist = (float) this.config.renderDistance;
        // no wrap on the wind time: the VOXEL renderer's drift is unbounded and
        // continuous, and a modulo here would make the whole cloud layer jump
        // to a different noise pattern when it rolls over. float32 keeps plenty
        // of precision for any realistic session length.
        this.lastTime = (float) windOffset;

        this.paramsBuffer.rotate();
        try (GpuBuffer.MappedView mapped = RenderSystem.getDevice().createCommandEncoder()
                .mapBuffer(this.paramsBuffer.getBlocking(), false, true)) {
            Std140Builder.intoBuffer(mapped.data())
                    .putMat4f(new Matrix4f(invProj))
                    .putMat4f(rotT)
                    .putVec3(cx, cy, cz)
                    .putVec4((float) this.config.height, (float) this.config.thickness,
                            WeatherControl.effectiveCoverage(this.config), this.config.density)
                    .putVec4(this.lastTime, SUN_DIR.x, SUN_DIR.y, SUN_DIR.z)
                    // noise frequency 1/200 matches the VOXEL renderer's FEATURE
                    // (200-block noise features) so both styles show clouds of
                    // comparable size; Misc.z carries the per-style
                    // volumetricDensity multiplier (opacity/density scale)
                    .putVec4(steps, 1.0f / 200.0f, (float) this.config.volumetricDensity, maxDist)
                    .putVec4(WeatherControl.overcastFactor(), 0.0f, 0.0f, 0.0f)
                    .putVec4(framebuffer.textureWidth, framebuffer.textureHeight,
                            lodDepthView != null ? 1.0f : 0.0f, lodReverseZ)
                    // the two near/far pairs the shader needs to linearize
                    // the main depth and the LoD depth to view distances;
                    // -1 = unknown / unparseable = skip that occlusion term
                    .putVec4(nearFar != null ? nearFar[0] : -1.0f,
                            nearFar != null ? nearFar[1] : -1.0f, dhNear, dhFar);
        }

        // color AND depth attached (OptionalDouble.empty() keeps the depth
        // contents, never clears or writes them) so the pipeline's LEQUAL
        // test can hide the far-plane quad behind terrain and entities.
        //
        // DhDepth carries Distant Horizons' LoD depth so clouds also hide
        // behind LoD mountains, which never reach the main depth buffer. the
        // LoD buffer may use the opposite (reverse-Z) depth convention; the
        // shader converts it with the DhInfo.w factor before the min(). when
        // DH is absent the main depth view is bound instead and DhInfo.z = 0
        // skips the LoD term, making the min() a no-op.
        try (com.mojang.blaze3d.systems.RenderPass renderPass = RenderSystem.getDevice()
                .createCommandEncoder()
                .createRenderPass(() -> "NHC Volumetric Clouds", colorView, OptionalInt.empty(),
                        depthView, OptionalDouble.empty())) {
            renderPass.setPipeline(this.pipeline);
            renderPass.setUniform("CloudParams", this.paramsBuffer.getBlocking());
            renderPass.bindTexture("DhDepth", lodDepthView != null ? lodDepthView : depthView, this.depthSampler);
            renderPass.draw(0, 3);
        }
    }

    /**
     * true when the given world position sits inside visible cloud volume.
     * CPU mirror of the fragment shader's {@code cloudDensity} (same hash,
     * noise, wind drift and coverage), so the inside-clouds snow effect
     * follows the raymarched shapes. GPU/CPU float evaluation can differ by
     * an ulp or two, which only matters exactly at cloud edges.
     */
    public boolean isInside(double x, double y, double z) {
        float h = (float) ((y - this.config.height) / this.config.thickness);
        if (h <= 0.0f || h >= 1.0f) {
            return false;
        }
        float freq = 1.0f / 200.0f; // Misc.y in the shader (matches VOXEL FEATURE)
        // wind rates must match the shader's q.x / q.z offsets (VOXEL-aligned)
        float qx = (float) x * freq + this.lastTime * 0.005f;
        float qy = (float) y * freq;
        float qz = (float) z * freq + this.lastTime * 0.00175f;
        float base = fbm(qx, qy, qz);
        // puffy vertical profile, same as the shader
        float profile = smoothstep(0.0f, 0.25f, h) * (1.0f - smoothstep(0.7f, 1.0f, h));
        float cover = 1.0f - WeatherControl.effectiveCoverage(this.config);
        float d = Math.max((base - cover) * profile, 0.0f) * (1.0f + this.config.density * 4.0f);
        return d > 0.01f; // same threshold the shader march uses
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = (x - e0) / (e1 - e0);
        t = t < 0.0f ? 0.0f : (t > 1.0f ? 1.0f : t);
        return t * t * (3.0f - 2.0f * t);
    }

    private static float frac(float v) {
        return v - (float) Math.floor(v);
    }

    private static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    /** port of the shader's hash13 */
    private static float hash13(float x, float y, float z) {
        float px = frac(x * 0.3183099f + 0.1f) * 17.0f;
        float py = frac(y * 0.3183099f + 0.2f) * 17.0f;
        float pz = frac(z * 0.3183099f + 0.3f) * 17.0f;
        return frac(px * py * pz * (px + py + pz));
    }

    /** port of the shader's noise3 */
    private static float noise3(float x, float y, float z) {
        int ix = (int) Math.floor(x);
        int iy = (int) Math.floor(y);
        int iz = (int) Math.floor(z);
        float fx = x - ix;
        float fy = y - iy;
        float fz = z - iz;
        fx = fx * fx * (3.0f - 2.0f * fx);
        fy = fy * fy * (3.0f - 2.0f * fy);
        fz = fz * fz * (3.0f - 2.0f * fz);

        float v000 = hash13(ix, iy, iz);
        float v100 = hash13(ix + 1, iy, iz);
        float v010 = hash13(ix, iy + 1, iz);
        float v110 = hash13(ix + 1, iy + 1, iz);
        float v001 = hash13(ix, iy, iz + 1);
        float v101 = hash13(ix + 1, iy, iz + 1);
        float v011 = hash13(ix, iy + 1, iz + 1);
        float v111 = hash13(ix + 1, iy + 1, iz + 1);

        float ix00 = mix(v000, v100, fx);
        float ix10 = mix(v010, v110, fx);
        float ix01 = mix(v001, v101, fx);
        float ix11 = mix(v011, v111, fx);

        float iy0 = mix(ix00, ix10, fy);
        float iy1 = mix(ix01, ix11, fy);
        return mix(iy0, iy1, fz);
    }

    /** port of the shader's fbm (4 octaves, normalized to [0,1] like the shader) */
    private static float fbm(float x, float y, float z) {
        float sum = 0.0f;
        float amp = 0.5f;
        for (int i = 0; i < 4; i++) {
            sum += noise3(x, y, z) * amp;
            x *= 2.03f;
            y *= 2.03f;
            z *= 2.03f;
            amp *= 0.5f;
        }
        return sum / 0.9375f;
    }
}
