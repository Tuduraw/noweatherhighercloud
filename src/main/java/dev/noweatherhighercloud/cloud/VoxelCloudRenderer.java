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
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.noweatherhighercloud.NoWeatherHigherCloud;
import dev.noweatherhighercloud.WeatherControl;
import dev.noweatherhighercloud.cloud.noise.ValueNoise;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.GpuSampler;
import net.minecraft.client.gl.MappableRingBuffer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.gl.UniformType;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.Direction;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.OptionalInt;
import java.util.OptionalDouble;

/**
 * blocky, low-cost "3D-ified vanilla" clouds.
 *
 * a seeded 2D FBM noise field decides which grid cells hold a cloud; every
 * cloud cell becomes a shaded box (thickness varies with noise strength, and
 * rare cells grow tall cumulonimbus-like towers) drawn with an instanced,
 * gl_VertexID-driven pipeline plus a texel buffer for the face list - the
 * same technique vanilla uses, but with a fully independent pipeline, buffers
 * and frame pass.
 *
 * face entries are 4 texels: [relX>>1, relZ>>1, flags, tower].
 * flags: bits 0-2 direction, bits 3-5 thickness level, bit 6 relX parity,
 * bit 7 relZ parity (same packing scheme as vanilla). the fourth texel
 * carries the cumulonimbus tower level (bits 0-2).
 */
public class VoxelCloudRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("noweatherhighercloud");

    /** base horizontal size of one cloud cell in blocks */
    private static final int BASE_CELL = 12;
    /**
     * largest cell-ring radius the geometry builder ever scans - a hard limit
     * from the face packing scheme: cell coordinates are stored as
     * {@code relX >> 1} / {@code relZ >> 1} in a single signed byte (plus a
     * parity bit in the flags texel), so |relX| must stay within [-255, 255]
     * or the byte overflows and the cell wraps to the mirror side of the grid
     * (this used to cut the cloud disk off along straight chords at
     * 256 * cellSize blocks whenever renderDistance exceeded that point).
     * the cell size scales up with renderDistance beyond this point (a cheap
     * LOD), so the per-rebuild cost stays bounded (~260k cells) even at
     * extreme distances. for renderDistance <= 3060 the cell size remains
     * BASE_CELL, i.e. the look is identical to the un-scaled version.
     */
    private static final int MAX_RANGE = 255;
    /** noise frequency: feature size in blocks */
    private static final float FEATURE = 200.0f;
    /** feature size of the low-frequency lobe field that breaks up overcast */
    private static final float LOBE_FEATURE = 480.0f;
    /** feature size of the tower field that spawns cumulonimbus columns */
    private static final float TOWER_FEATURE = 520.0f;
    /** tower strength needed for a full-height tower (fbm units above cutoff) */
    private static final float TOWER_RAMP = 0.22f;

    private static final int UBO_SIZE = new Std140SizeCalculator()
            .putVec4()  // CloudColor
            .putVec3()  // CloudOffset
            .putVec3()  // CellSize
            .putVec4()  // Params: thickness, fadeEnd, seed, towerHeight
            .putVec4()  // Weather: x = overcast factor (0 = clear, 1 = overcast)
            .putVec4()  // DhInfo: framebuffer width, height, LoD depth available (1/0), LoD depth reverse-Z flag (1/0)
            .putVec4()  // Occlusion: world near, world far, LoD near, LoD far (-1 = unknown); the
                        // two near/far pairs linearize both depth sources to view distances
            .putMat4f() // WorldProj: the world projection matrix the depth attachment was written with
            .get();

    /** flag layout inside the third texel of a face entry */
    private static final int FLAG_THICKNESS_SHIFT = 3;
    private static final int FLAG_EXTRA_Z = 1 << 6;
    private static final int FLAG_EXTRA_X = 1 << 7;
    /** texels (bytes) per face entry */
    private static final int FACE_TEXELS = 4;
    /** max thickness/tower levels encoded in the flags/extra texel */
    private static final int MAX_LEVEL = 7;

    private final RenderPipeline pipeline;
    private final ValueNoise noise;
    private final long seed;
    private final ModConfig.Clouds config;
    /** effective horizontal cell size in blocks (BASE_CELL, scaled up at long distances) */
    private final int cellSize;

    private final MappableRingBuffer cloudInfoBuffer;
    /** per-frame Projection UBO holding the extended-far-plane copy of the world projection */
    private final MappableRingBuffer cloudProjBuffer;
    /** scratch matrix for the extended projection (rebuilt every frame, never escaped) */
    private final Matrix4f extendedProj = new Matrix4f();
    private MappableRingBuffer cloudFacesBuffer;
    private int facesBufferCapacity = 0;
    /** nearest sampler for the optional Distant Horizons LoD depth texture */
    @Nullable
    private GpuSampler lodSampler;

    private int centerX = Integer.MIN_VALUE;
    private int centerZ = Integer.MIN_VALUE;
    private int instanceCount = 0;
    private boolean rebuild = true;
    private float cachedCoverage = -1;
    private float cachedDensity = -1;
    private float cachedOvercast = -1;
    private float cachedVariation = -1;
    private double cachedHeight = Double.MIN_VALUE;
    private double cachedTowerHeight = Double.MIN_VALUE;
    private int cachedRenderDistance = -1;
    /** wind drift of the last rendered frame; keeps {@link #isInside} aligned
     *  with the geometry that is actually on screen */
    private double lastDriftX;
    private double lastDriftZ;

    /** per-cell packed state used while rebuilding:
     *  (tower<<8)|level, -1 = empty; tower/level 0..7 */
    private int[] cellInfo = new int[0];

    public VoxelCloudRenderer(long seed, ModConfig.Clouds config) {
        this.config = config;
        this.seed = seed;
        this.noise = new ValueNoise(seed);
        // LOD cell scaling: keeps the rebuild scan bounded at very long render
        // distances while keeping the grid radius >= renderDistance (the
        // 8-bit coordinate packing caps the range at MAX_RANGE cells);
        // a no-op (cellSize == BASE_CELL) up to renderDistance 3060
        this.cellSize = Math.max(BASE_CELL, (int) Math.ceil(this.config.renderDistance / (double) MAX_RANGE));
        this.pipeline = RenderPipeline.builder()
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .withVertexShader(Identifier.of(NoWeatherHigherCloud.MOD_ID, "core/nhc_voxel_clouds"))
                .withFragmentShader(Identifier.of(NoWeatherHigherCloud.MOD_ID, "core/nhc_voxel_clouds"))
                .withBlend(BlendFunction.TRANSLUCENT)
                .withVertexFormat(VertexFormats.EMPTY, VertexFormat.DrawMode.QUADS)
                // faces are drawn two-sided on purpose: with culling disabled the
                // box walls stay visible from inside the cloud layer (useful when
                // flying through a cloud) and no face can ever disappear due to
                // winding. same-color translucent layers blend order-independently,
                // so the only effect is slightly denser-looking clouds.
                .withCull(false)
                // hardware depth testing is deliberately OFF: this pass draws
                // with an extended-far-plane projection (the world far plane is
                // clamped by the render-distance/LoD setup, which would clip
                // the cloud disk before clouds.renderDistance is reached), so
                // gl_FragCoord.z is not comparable with the depth buffer. the
                // fragment shader compares against the main depth and the DH
                // LoD depth manually instead.
                .withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
                .withDepthWrite(false)
                .withUniform("CloudInfo", UniformType.UNIFORM_BUFFER)
                .withUniform("VoxelData", UniformType.TEXEL_BUFFER, TextureFormat.RED8I)
                .withSampler("SceneDepth")
                .withSampler("DhDepth")
                .withLocation(Identifier.of(NoWeatherHigherCloud.MOD_ID, "pipeline/nhc_voxel_clouds"))
                .build();
        this.cloudInfoBuffer = new MappableRingBuffer(() -> "NHC Cloud Info UBO", 130, UBO_SIZE);
        this.cloudProjBuffer = new MappableRingBuffer(() -> "NHC Cloud Proj UBO", 130, 64);
    }

    public void close() {
        this.cloudInfoBuffer.close();
        this.cloudProjBuffer.close();
        if (this.cloudFacesBuffer != null) {
            this.cloudFacesBuffer.close();
        }
        if (this.lodSampler != null) {
            this.lodSampler.close();
            this.lodSampler = null;
        }
    }

    /**
     * @param projectionMatrix the world projection matrix (basicProjectionMatrix)
     *                         the depth attachment was written with. copied into
     *                         the pass's own Projection UBO with the far plane
     *                         extended to clouds.renderDistance (the world far
     *                         plane is clamped by the render-distance/LoD setup
     *                         and would clip the cloud disk), and into the
     *                         CloudInfo UBO as WorldProj for the manual depth
     *                         comparison (see {@link #extractNearFar})
     * @param lodDepthView Distant Horizons' LoD depth texture view for this
     *                     frame, or null when DH is absent/disabled (the shader
     *                     then skips the manual LoD occlusion test)
     * @param lodReverseZ  depth convention of that view: 0.0 = forward-Z (empty
     *                     = 1.0, same as the main depth buffer), 1.0 = reverse-Z
     *                     (empty = 0.0; the shader converts with 1.0 - x before
     *                     comparing). only meaningful when lodDepthView != null.
     * @param dhNear       DH's own near clip plane in blocks (the projection DH
     *                     wrote its depth buffer with), or a negative value when
     *                     unknown (then the shader skips the LoD occlusion test)
     * @param dhFar        DH's own far clip plane in blocks; see {@code dhNear}
     */
    public void render(Camera camera, Matrix4f projectionMatrix, double windOffset,
                       @Nullable GpuTextureView lodDepthView, float lodReverseZ,
                       float dhNear, float dhFar) {
        Vec3d camPos = camera.getCameraPos();
        // weather-reactive coverage: grows toward overcastCoverage while it
        // rains, scaled by the local biome weather factor (see
        // WeatherControl#overcastFactor) and quantized so the geometry is
        // not rebuilt every frame during transitions. Weather.x carries the
        // single global overcast factor the shader tints/darkens by.
        float overcastSmooth = WeatherControl.overcastFactor();
        float coverage = WeatherControl.effectiveCoverage(this.config);
        coverage = Math.round(coverage * 20.0f) / 20.0f;
        float overcast = Math.round(overcastSmooth * 10.0f) / 10.0f;
        float density = this.config.density;

        // wind drift in world space (diagonal)
        double driftX = windOffset;
        double driftZ = windOffset * 0.35;
        this.lastDriftX = driftX;
        this.lastDriftZ = driftZ;
        double wx = camPos.x + driftX;
        double wz = camPos.z + driftZ;

        int range = (int) Math.ceil(this.config.renderDistance / (double) this.cellSize);
        int cx = (int) Math.floor(wx / this.cellSize);
        int cz = (int) Math.floor(wz / this.cellSize);
        float offsetX = (float) (wx - cx * (double) this.cellSize);
        float offsetZ = (float) (wz - cz * (double) this.cellSize);

        boolean configChanged = coverage != this.cachedCoverage || density != this.cachedDensity
                || overcast != this.cachedOvercast
                || this.config.overcastVariation != this.cachedVariation
                || this.config.height != this.cachedHeight
                || this.config.towerHeight != this.cachedTowerHeight
                || range != this.cachedRenderDistance;
        if (configChanged) {
            this.cachedCoverage = coverage;
            this.cachedDensity = density;
            this.cachedOvercast = overcast;
            this.cachedVariation = this.config.overcastVariation;
            this.cachedHeight = this.config.height;
            this.cachedTowerHeight = this.config.towerHeight;
            this.cachedRenderDistance = range;
            this.rebuild = true;
        }
        if (this.rebuild || cx != this.centerX || cz != this.centerZ) {
            this.rebuild = false;
            this.centerX = cx;
            this.centerZ = cz;
            rebuildGeometry(cx, cz, range, this.cachedCoverage, this.cachedOvercast);
        }

        if (this.instanceCount == 0) {
            return;
        }

        // per-frame uniforms: color, camera-relative offset, cell size, params.
        // CloudColor.rgb is the global weather tint: clear-sky white at
        // overcast 0, lerping toward the cold-grey fully-overcast reference
        // (0.62, 0.66, 0.74) with the single global overcast factor - the
        // vertex shader applies it to every face and darkens cloud undersides
        // by the same factor.
        Vector4f cloudColor = new Vector4f(
                1.0f - 0.38f * overcastSmooth,
                1.0f - 0.34f * overcastSmooth,
                1.0f - 0.26f * overcastSmooth,
                Math.min(1.0f, 0.55f + this.config.density * 0.45f));
        Framebuffer framebuffer = MinecraftClient.getInstance().getFramebuffer();
        // extended-far-plane projection: the world far plane is clamped to the
        // render-distance/LoD setup (e.g. Distant Horizons clamps it to its LoD
        // radius), which would clip the cloud disk before the distance fade
        // even starts. copy the world projection and rewrite only the two
        // far-plane entries, so fov/aspect stay pixel-identical and the clouds
        // stay perfectly registered with the world. the +2048 margin covers
        // the grid radius overshoot (range * cellSize can exceed renderDistance
        // by up to ~1.5 cells) plus tall towers seen from far above.
        float[] nearFar = extractNearFar(projectionMatrix);
        this.extendedProj.set(projectionMatrix);
        float farNeeded = (float) this.config.renderDistance + 2048.0f;
        if (nearFar != null && nearFar[1] < farNeeded) {
            float n = nearFar[0];
            float f = farNeeded;
            this.extendedProj.m22(-(f + n) / (f - n));
            this.extendedProj.m23(-2.0f * f * n / (f - n));
        }
        this.cloudProjBuffer.rotate();
        try (GpuBuffer.MappedView mapped = RenderSystem.getDevice().createCommandEncoder()
                .mapBuffer(this.cloudProjBuffer.getBlocking(), false, true)) {
            Std140Builder.intoBuffer(mapped.data()).putMat4f(this.extendedProj);
        }
        this.cloudInfoBuffer.rotate();
        try (GpuBuffer.MappedView mapped = RenderSystem.getDevice().createCommandEncoder()
                .mapBuffer(this.cloudInfoBuffer.getBlocking(), false, true)) {
            Std140Builder.intoBuffer(mapped.data())
                    .putVec4(cloudColor)
                    .putVec3(-offsetX, (float) (this.config.height - camPos.y), -offsetZ)
                    .putVec3(this.cellSize, 1.0f, this.cellSize)
                    .putVec4((float) this.config.thickness, (float) this.config.renderDistance,
                            this.noiseSeedFloat(), (float) this.config.towerHeight)
                    .putVec4(overcastSmooth, 0.0f, 0.0f, 0.0f)
                    .putVec4(framebuffer.textureWidth, framebuffer.textureHeight,
                            lodDepthView != null ? 1.0f : 0.0f, lodReverseZ)
                    // the manual occlusion tests linearize the world depth and
                    // the LoD depth to physical view distances before comparing
                    // them (the two depth buffers live in different projection
                    // spaces); a -1 near/far means "not parseable / unknown"
                    // and the shader then skips the matching test
                    .putVec4(nearFar != null ? nearFar[0] : -1.0f,
                            nearFar != null ? nearFar[1] : -1.0f, dhNear, dhFar)
                    .putMat4f(projectionMatrix);
        }

        GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
                .write(RenderSystem.getModelViewMatrix(), new Vector4f(1.0f, 1.0f, 1.0f, 1.0f), new Vector3f(), new Matrix4f());

        RenderSystem.ShapeIndexBuffer shapeIndexBuffer = RenderSystem.getSequentialBuffer(VertexFormat.DrawMode.QUADS);
        GpuBuffer indexBuffer = shapeIndexBuffer.getIndexBuffer(6 * this.instanceCount);

        // color-only render pass on purpose (same pattern as the volumetric
        // renderer): this pass neither depth-tests nor depth-writes, so the
        // scene depth texture must NOT be attached to the pass - sampling a
        // texture that is simultaneously bound as the active depth attachment
        // is a feedback loop (undefined behavior: garbage or stale reads on
        // GL, a layout hazard on Vulkan). the manual main-depth occlusion
        // then compared against unstable depth values, which made the
        // cloud-vs-entity order flicker frame to frame. binding the depth
        // view as a plain sampled texture is well-defined.
        try (com.mojang.blaze3d.systems.RenderPass renderPass = RenderSystem.getDevice()
                .createCommandEncoder()
                .createRenderPass(() -> "NHC Voxel Clouds",
                        framebuffer.getColorAttachmentView(), OptionalInt.empty())) {
            renderPass.setPipeline(this.pipeline);
            RenderSystem.bindDefaultUniforms(renderPass);
            renderPass.setUniform("DynamicTransforms", dynamicTransforms);
            // override the world Projection UBO bound by bindDefaultUniforms
            // with the extended-far-plane copy (same block layout: mat4 ProjMat)
            renderPass.setUniform("Projection", this.cloudProjBuffer.getBlocking());
            renderPass.setIndexBuffer(indexBuffer, shapeIndexBuffer.getIndexType());
            renderPass.setUniform("CloudInfo", this.cloudInfoBuffer.getBlocking());
            renderPass.setUniform("VoxelData", this.cloudFacesBuffer.getBlocking());
            if (this.lodSampler == null) {
                this.lodSampler = RenderSystem.getDevice().createSampler(
                        AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                        FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty());
            }
            // without DH depth the main depth view is bound as a dummy:
            // DhInfo.z = 0 makes the shader skip the manual LoD occlusion
            // test (it is never sampled). the main depth is also bound as
            // SceneDepth - the shader's manual terrain occlusion test
            // (hardware depth testing is off for this pass, see the pipeline
            // builder), using the exact same nearest sampler.
            renderPass.bindTexture("SceneDepth", framebuffer.getDepthAttachmentView(), this.lodSampler);
            renderPass.bindTexture("DhDepth",
                    lodDepthView != null ? lodDepthView : framebuffer.getDepthAttachmentView(),
                    this.lodSampler);
            renderPass.drawIndexed(0, 0, 6 * this.instanceCount, 1);
        }
    }

    /** how often the non-perspective-projection warning has been logged so far */
    private static int nearFarFallbackLogged;
    /** upper bound on the warning so a permanently failing matrix cannot spam */
    private static final int NEAR_FAR_WARN_LIMIT = 3;

    /**
     * extracts the near/far planes from a standard perspective projection
     * (column-major, w = -z_eye). with joml's 0-based {@code mij()} accessors
     * (i = row, j = column): m32 = -1, m22 = -(f+n)/(f-n), m23 = -2fn/(f-n),
     * therefore n = m23/(m22-1) and f = m23/(m22+1).
     *
     * <p>used to rebuild the far-plane entries of the extended projection
     * (see {@link #render}): the near plane and everything else (fov, aspect)
     * are copied verbatim from the world matrix. returns {near, far}, or null
     * for a non-perspective matrix (warned once) - the extension is then
     * simply skipped and the pass keeps the world clipping.</p>
     */
    static float[] extractNearFar(Matrix4f proj) {
        if (Math.abs(proj.m32() + 1.0f) < 1.0e-4f) {
            double m22 = proj.m22();
            double m23 = proj.m23();
            float far = (float) (m23 / (m22 + 1.0));
            float near = (float) (m23 / (m22 - 1.0));
            if (Float.isFinite(near) && Float.isFinite(far) && near > 0.0f && far > near) {
                return new float[]{near, far};
            }
        }
        if (nearFarFallbackLogged < NEAR_FAR_WARN_LIMIT) {
            nearFarFallbackLogged++;
            // dump the raw entries on the first failures so a misbehaving
            // matrix can be identified from latest.log without a debug build
            LOGGER.warn("cloud projection is not a standard perspective matrix (m32={}, m22={}, m23={}); the extended far plane is skipped (clouds clip at the world far plane) and the manual depth occlusion is disabled for the affected frames",
                    proj.m32(), proj.m22(), proj.m23());
        }
        return null;
    }

    private float noiseSeedFloat() {
        return (float) ((this.seed % 100003L + 100003L) % 100003L) / 100003.0f;
    }

    /** noise value at a world cell; below threshold = no cloud */
    private float densityAt(int worldX, int worldZ) {
        return this.noise.fbm2(worldX * (float) this.cellSize / FEATURE, worldZ * (float) this.cellSize / FEATURE, 4, 2.0f, 0.5f);
    }

    /**
     * true when the given world position is inside the volume of a cloud cell.
     * mirrors the presence/thickness/tower logic of {@link #rebuildGeometry}
     * (and the box height of the vertex shader) using the exact same noise
     * field and parameters, so the test matches the drawn geometry.
     */
    public boolean isInside(double x, double y, double z) {
        if (this.cachedCoverage < 0.0f) {
            return false; // geometry not built yet
        }
        int cellX = (int) Math.floor((x + this.lastDriftX) / this.cellSize);
        int cellZ = (int) Math.floor((z + this.lastDriftZ) / this.cellSize);
        float v = this.densityAt(cellX, cellZ);

        // global overcast exactly like rebuildGeometry (cachedCoverage already
        // carries the biome-scaled coverage blend)
        float oc = this.cachedOvercast;

        float threshold = 1.0f - this.cachedCoverage;
        float lobeAmp = oc * this.config.overcastVariation * 0.5f;
        if (lobeAmp > 0.0f) {
            float lobe = this.noise.fbm2(cellX * (float) this.cellSize / LOBE_FEATURE, cellZ * (float) this.cellSize / LOBE_FEATURE, 3, 2.0f, 0.5f);
            threshold += lobeAmp * (lobe * 2.0f - 1.0f);
        }
        if (v <= threshold) {
            return false;
        }

        // cell top, including cumulonimbus towers (same math as the shader)
        float ramp = Math.max(0.05f, (1.0f - this.config.density) * 0.3f) * (1.0f + oc * 0.6f);
        float t = Math.min(1.0f, (v - threshold) / ramp);
        int level = (int) Math.min((long) MAX_LEVEL, Math.round(t * MAX_LEVEL));
        float topY = (float) this.config.thickness * (level + 1) / 8.0f;
        if (this.config.towerHeight > 0.0) {
            float towerCutoff = 0.60f - 0.10f * oc;
            float tf = this.noise.fbm2(cellX * (float) this.cellSize / TOWER_FEATURE, cellZ * (float) this.cellSize / TOWER_FEATURE, 3, 2.0f, 0.5f);
            if (tf > towerCutoff) {
                float tt = (tf - towerCutoff) / TOWER_RAMP;
                int tower = (int) Math.min((long) MAX_LEVEL, Math.round(tt * MAX_LEVEL));
                topY += (tower / 7.0f) * (float) this.config.towerHeight;
            }
        }
        return y >= this.config.height && y <= this.config.height + topY;
    }

    private void rebuildGeometry(int cx, int cz, int range, float coverage, float overcast) {
        // overcast unevenness: a slow lobe field shifts the per-cell threshold up
        // and down, so a stormy full-coverage sky still has patches, gaps and
        // depth variation instead of one flat ceiling
        float lobeVariation = this.config.overcastVariation * 0.5f;
        // storms also make the deck deeper (more cells reach the top thickness)
        float baseRamp = Math.max(0.05f, (1.0f - this.config.density) * 0.3f);
        boolean useTowers = this.config.towerHeight > 0.0;

        // worst case: every cell in the bounding square holds up to 6 faces
        int cellsPerSide = 2 * range + 1;
        int capacity = cellsPerSide * cellsPerSide * 6 * FACE_TEXELS + 64;
        if (this.cloudFacesBuffer == null || this.facesBufferCapacity < capacity) {
            if (this.cloudFacesBuffer != null) {
                this.cloudFacesBuffer.close();
            }
            this.cloudFacesBuffer = new MappableRingBuffer(() -> "NHC Cloud Faces", 258, capacity);
            this.facesBufferCapacity = capacity;
        }
        int cellCount = cellsPerSide * cellsPerSide;
        if (this.cellInfo.length < cellCount) {
            this.cellInfo = new int[cellCount];
        }
        int[] info = this.cellInfo;

        // pass 1: decide cloud presence, thickness level and tower level per cell
        float limit = (float) (range * range); // circular region
        for (int relZ = -range; relZ <= range; relZ++) {
            for (int relX = -range; relX <= range; relX++) {
                int idx = (relZ + range) * cellsPerSide + (relX + range);
                if (relX * relX + relZ * relZ > limit) {
                    info[idx] = -1;
                    continue;
                }
                int worldX = cx + relX;
                int worldZ = cz + relZ;
                float v = densityAt(worldX, worldZ);
                float threshold = 1.0f - coverage;
                float lobeAmp = overcast * lobeVariation;
                if (lobeAmp > 0.0f) {
                    float lobe = this.noise.fbm2(worldX * (float) this.cellSize / LOBE_FEATURE, worldZ * (float) this.cellSize / LOBE_FEATURE, 3, 2.0f, 0.5f);
                    threshold += lobeAmp * (lobe * 2.0f - 1.0f);
                }
                if (v <= threshold) {
                    info[idx] = -1;
                    continue;
                }
                // thickness level 0..7 from how far above the threshold we are
                float ramp = baseRamp * (1.0f + overcast * 0.6f);
                float t = Math.min(1.0f, (v - threshold) / ramp);
                int level = (int) Math.min((long) MAX_LEVEL, Math.round(t * MAX_LEVEL));
                int tower = 0;
                if (useTowers) {
                    // cumulonimbus towers: rarer when the sky is calm, more common
                    // in storms (the global overcast factor lowers the cutoff)
                    float towerCutoff = 0.60f - 0.10f * overcast;
                    float tf = this.noise.fbm2(worldX * (float) this.cellSize / TOWER_FEATURE, worldZ * (float) this.cellSize / TOWER_FEATURE, 3, 2.0f, 0.5f);
                    if (tf > towerCutoff) {
                        float tt = (tf - towerCutoff) / TOWER_RAMP;
                        tower = (int) Math.min((long) MAX_LEVEL, Math.round(tt * MAX_LEVEL));
                    }
                }
                info[idx] = (tower << 8) | level;
            }
        }

        // pass 2: emit faces
        this.cloudFacesBuffer.rotate();
        try (GpuBuffer.MappedView mapped = RenderSystem.getDevice().createCommandEncoder()
                .mapBuffer(this.cloudFacesBuffer.getBlocking(), false, true)) {
            ByteBuffer buffer = mapped.data();
            int written = 0;
            for (int relZ = -range; relZ <= range; relZ++) {
                for (int relX = -range; relX <= range; relX++) {
                    int idx = (relZ + range) * cellsPerSide + (relX + range);
                    int packed = info[idx];
                    if (packed < 0) {
                        continue;
                    }
                    int level = packed & 7;
                    int tower = (packed >>> 8) & 7;

                    // top and bottom always
                    written += writeFace(buffer, relX, relZ, Direction.UP.getIndex(), level, tower);
                    written += writeFace(buffer, relX, relZ, Direction.DOWN.getIndex(), level, tower);
                    // side faces: emitted when the neighbor is empty OR strictly
                    // lower (tower dominates, then thickness). this guarantees the
                    // taller box's wall is drawn exactly once and no see-through
                    // gap remains between cells of different heights - the old
                    // "neighbor is a cloud => skip" rule left holes wherever a
                    // thin cell touched a thick one, which is what the reported
                    // face dropouts actually were.
                    if (sideExposed(info, cellsPerSide, range, relX, relZ - 1, packed)) {
                        written += writeFace(buffer, relX, relZ, Direction.NORTH.getIndex(), level, tower);
                    }
                    if (sideExposed(info, cellsPerSide, range, relX, relZ + 1, packed)) {
                        written += writeFace(buffer, relX, relZ, Direction.SOUTH.getIndex(), level, tower);
                    }
                    if (sideExposed(info, cellsPerSide, range, relX - 1, relZ, packed)) {
                        written += writeFace(buffer, relX, relZ, Direction.WEST.getIndex(), level, tower);
                    }
                    if (sideExposed(info, cellsPerSide, range, relX + 1, relZ, packed)) {
                        written += writeFace(buffer, relX, relZ, Direction.EAST.getIndex(), level, tower);
                    }
                }
            }
            this.instanceCount = written / FACE_TEXELS;
            // the draw count is derived from instanceCount, so stale texels beyond
            // it are never sampled
        }
    }

    /** true when a side wall at this boundary must be drawn by this cell */
    private static boolean sideExposed(int[] info, int cellsPerSide, int range, int relX, int relZ, int packed) {
        if (relX < -range || relX > range || relZ < -range || relZ > range) {
            return true; // region edge: draw the wall (distance-faded anyway)
        }
        int neighbor = info[(relZ + range) * cellsPerSide + (relX + range)];
        return neighbor < 0 || heightKey(neighbor) < heightKey(packed);
    }

    /** tower-then-thickness ordering key of a packed cell state */
    private static int heightKey(int packed) {
        return ((packed >>> 8) << 3) | (packed & 7);
    }

    /** writes one 4-texel face entry; returns texels written */
    private int writeFace(ByteBuffer buffer, int relX, int relZ, int direction, int level, int tower) {
        int flags = (direction & 7) | ((level & MAX_LEVEL) << FLAG_THICKNESS_SHIFT);
        if ((relX & 1) != 0) flags |= FLAG_EXTRA_X;
        if ((relZ & 1) != 0) flags |= FLAG_EXTRA_Z;
        buffer.put((byte) (relX >> 1));
        buffer.put((byte) (relZ >> 1));
        buffer.put((byte) flags);
        // bits 0-2: cumulonimbus tower level
        buffer.put((byte) (tower & MAX_LEVEL));
        return FACE_TEXELS;
    }
}
