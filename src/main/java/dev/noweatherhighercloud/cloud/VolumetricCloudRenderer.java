package dev.noweatherhighercloud.cloud;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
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
import org.jspecify.annotations.Nullable;

import java.util.OptionalInt;
import java.util.SplittableRandom;

/**
 * screen-space raymarched volumetric clouds.
 *
 * draws one fullscreen triangle after the scene: a fragment shader marches a
 * ray through the cloud slab, shapes it with 3D FBM noise, lights it with a
 * cheap multi-step sun shadow and stops at the real scene depth (unprojected
 * through the split InvProj / RotT / CamPos reconstruction below), so clouds
 * correctly appear behind terrain and in front of it.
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
 * clouds also correctly hide behind LoD terrain.
 */
public class VolumetricCloudRenderer {
    private static final int UBO_SIZE = new Std140SizeCalculator()
            .putMat4f()   // InvProj: inverse world projection (bob/tilt/nausea baked in), camera-independent
            .putMat4f()   // RotT: transpose of the rotation-only position matrix (world = CamPos + RotT * view)
            .putVec4()    // CamPos: xyz = camera position, w = overcast factor (0 = clear, 1 = overcast)
            .putVec4()    // CloudA: height, thickness, coverage, density
            .putVec4()    // Misc: steps, noiseFreq, alphaScale, maxDist
            .putVec4()    // LodDepth: scale, bias, near, far (near 0 = no LoD depth; see LodDepth)
            .putVec2()    // NoiseOffset: wind drift + seed offset
            .get();

    /** noise frequency; matches the VOXEL renderer's 200-block FEATURE size so
     *  both styles show clouds of comparable size */
    private static final float NOISE_FREQ = 1.0f / 200.0f;

    /** shared by all instances, see {@link VoxelCloudRenderer}'s pipeline */
    private static final RenderPipeline PIPELINE = RenderPipeline.builder()
            .withVertexShader(Identifier.of(NoWeatherHigherCloud.MOD_ID, "core/nhc_volumetric_clouds"))
            .withFragmentShader(Identifier.of(NoWeatherHigherCloud.MOD_ID, "core/nhc_volumetric_clouds"))
            .withBlend(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA)
            .withVertexFormat(VertexFormats.EMPTY, VertexFormat.DrawMode.TRIANGLES)
            .withUniform("CloudParams", UniformType.UNIFORM_BUFFER)
            .withSampler("SceneDepth")
            .withSampler("DhDepth")
            // no hardware depth test: it can only accept or reject whole
            // pixels, but terrain behind a cloud must end the march, not
            // remove the cloud in front of it. the shader samples the depth.
            .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
            .withDepthWrite(false)
            .withCull(false)
            .withLocation(Identifier.of(NoWeatherHigherCloud.MOD_ID, "pipeline/nhc_volumetric_clouds"))
            .build();

    private final ModConfig.Clouds config;
    private final MappableRingBuffer paramsBuffer;
    /** noise-space offset selecting this seed's part of the (fixed) noise field */
    private final float seedOffsetX;
    private final float seedOffsetZ;
    /** seed offset plus the wind drift of the last rendered frame; also used by {@link #isInside} */
    private float noiseOffsetX;
    private float noiseOffsetZ;

    public VolumetricCloudRenderer(ModConfig.Clouds config) {
        this.config = config;
        if (config.seed == 0) {
            this.seedOffsetX = 0.0f;
            this.seedOffsetZ = 0.0f;
        } else {
            // kept below 1024 noise cells so float32 stays precise in the shader
            SplittableRandom random = new SplittableRandom(config.seed);
            this.seedOffsetX = (float) random.nextDouble(1024.0);
            this.seedOffsetZ = (float) random.nextDouble(1024.0);
        }
        this.paramsBuffer = new MappableRingBuffer(() -> "NHC Volumetric Params UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, UBO_SIZE);
    }

    public void close() {
        this.paramsBuffer.close();
    }

    /**
     * @param projectionMatrix the exact world projection matrix (basicProjectionMatrix)
     *                         the terrain depth buffer was written with
     * @param positionMatrix   the exact rotation-only camera matrix (positionMatrix)
     *                         the terrain depth buffer was written with
     * @param lodDepth         Distant Horizons' LoD depth for this frame, or null
     *                         (the shader then skips the LoD occlusion term)
     */
    public void render(Camera camera, Matrix4f projectionMatrix, Matrix4f positionMatrix, double windOffset,
                       @Nullable LodDepth lodDepth) {
        Vec3d camPos = camera.getCameraPos();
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
        // cancellation at the far plane only affects w, which the ray direction
        // does not use - it is camera-position independent, so the clouds stay
        // world-anchored like the VOXEL style does.
        Matrix4f invProj = new Matrix4f(new Matrix4d(projectionMatrix).invert());
        Matrix4f rotT = new Matrix4f(positionMatrix).transpose();

        int steps = switch (this.config.quality) {
            case LOW -> 24;
            case MEDIUM -> 48;
            case HIGH -> 96;
        };
        // wind drift at the VOXEL renderer's world-space rates (1.0x in x, 0.35x
        // in z), so switching styles keeps the clouds moving at the same speed.
        // no wrap: a modulo here would make the whole cloud layer jump to a
        // different noise pattern when it rolls over.
        this.noiseOffsetX = this.seedOffsetX + (float) (windOffset * NOISE_FREQ);
        this.noiseOffsetZ = this.seedOffsetZ + (float) (windOffset * 0.35 * NOISE_FREQ);

        this.paramsBuffer.rotate();
        try (GpuBuffer.MappedView mapped = RenderSystem.getDevice().createCommandEncoder()
                .mapBuffer(this.paramsBuffer.getBlocking(), false, true)) {
            Std140Builder.intoBuffer(mapped.data())
                    .putMat4f(invProj)
                    .putMat4f(rotT)
                    .putVec4((float) camPos.x, (float) camPos.y, (float) camPos.z, WeatherControl.overcastFactor())
                    .putVec4((float) this.config.height, (float) this.config.thickness,
                            WeatherControl.effectiveCoverage(this.config), this.config.density)
                    .putVec4(steps, NOISE_FREQ, (float) this.config.volumetricDensity,
                            (float) this.config.renderDistance)
                    .putVec4(LodDepth.uniform(lodDepth))
                    .putVec2(this.noiseOffsetX, this.noiseOffsetZ);
        }

        // color-only pass on purpose: the shader samples the scene depth, and a
        // texture must not be sampled while it is attached to the same pass
        GpuSampler sampler = RenderSystem.getSamplerCache().get(FilterMode.NEAREST);
        try (RenderPass renderPass = RenderSystem.getDevice()
                .createCommandEncoder()
                .createRenderPass(() -> "NHC Volumetric Clouds", colorView, OptionalInt.empty())) {
            renderPass.setPipeline(PIPELINE);
            renderPass.setUniform("CloudParams", this.paramsBuffer.getBlocking());
            renderPass.bindTexture("SceneDepth", depthView, sampler);
            renderPass.bindTexture("DhDepth", lodDepth != null ? lodDepth.view() : depthView, sampler);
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
    public boolean isInside(Vec3d pos) {
        float h = (float) ((pos.y - this.config.height) / this.config.thickness);
        if (h <= 0.0f || h >= 1.0f) {
            return false;
        }
        float base = fbm((float) pos.x * NOISE_FREQ + this.noiseOffsetX,
                (float) pos.y * NOISE_FREQ,
                (float) pos.z * NOISE_FREQ + this.noiseOffsetZ);
        // puffy vertical profile, same as the shader
        float profile = WeatherControl.smoothstep(h / 0.25f) * (1.0f - WeatherControl.smoothstep((h - 0.7f) / 0.3f));
        float cover = 1.0f - WeatherControl.effectiveCoverage(this.config);
        float d = Math.max((base - cover) * profile, 0.0f) * (1.0f + this.config.density * 4.0f);
        return d > 0.01f; // same threshold the shader march uses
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
