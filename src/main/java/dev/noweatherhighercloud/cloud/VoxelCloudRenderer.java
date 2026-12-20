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
 * face entries are 5 texels: [relX>>1, relZ>>1, flags, heightMid, heightHigh].
 * flags: bits 0-2 direction, bits 3-5 low height bits, bit 6 relZ parity,
 * bit 7 relX parity. the box height travels as a 16-bit fixed-point value
 * (0.5 blocks per unit) split across the three last texels.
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
            .putVec4()  // Params: thickness, fadeEnd, (unused), towerHeight
            .putVec4()  // Weather: x = overcast factor (0 = clear, 1 = overcast)
            .putVec4()  // DhInfo: framebuffer width, height, LoD depth available (1/0), LoD depth reverse-Z flag (1/0)
            .putVec4()  // Occlusion: world near, world far, LoD near, LoD far (-1 = unknown); the
                        // two near/far pairs linearize both depth sources to view distances
            .get();

    /**
     * flag layout inside the third texel of a face entry. bits 3-5 hold the
     * LOW three bits of the fixed-point box height (see {@link #HEIGHT_SCALE});
     * the former 3-bit thickness level was replaced by the continuous
     * fixed-point height - quantizing cell heights to 8 steps plus 8 tower
     * steps is what made dense regions look like flat plates and sparse
     * regions like stepped blocks (the reported "flat on one side, voxel
     * dividers on the other" contrast).
     */
    private static final int FLAG_HEIGHT_SHIFT = 3;
    private static final int FLAG_EXTRA_Z = 1 << 6;
    private static final int FLAG_EXTRA_X = 1 << 7;
    /** height bits inside the fourth texel: bits 3-7 = mid five bits */
    private static final int EXTRA_HEIGHT_SHIFT = 3;
    private static final int EXTRA_HEIGHT_MASK = 31 << EXTRA_HEIGHT_SHIFT;
    /** texels (bytes) per face entry: x, z, flags, height-mid, height-high */
    private static final int FACE_TEXELS = 5;
    /** fixed-point height resolution: 2 height units per block */
    private static final float HEIGHT_SCALE = 2.0f;

    private final RenderPipeline pipeline;
    private final ValueNoise noise;
    private final long seed;
    private final ModConfig.Clouds config;
    /** effective horizontal cell size in blocks (BASE_CELL, scaled up at long distances) */
    private final int cellSize;

    private final MappableRingBuffer cloudInfoBuffer;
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

    /** per-cell presence used while rebuilding: -1 = empty, 0 = cloud;
     *  the box height lives in {@link #cellTopY} (continuous, blocks) */
    private int[] cellInfo = new int[0];
    /** parallel per-cell continuous box top (blocks above the layer bottom) */
    private float[] cellTopY = new float[0];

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
                // faces are single-sided (front faces only). two-sided drawing was
                // the real defect behind the "half the screen looks wrong" reports:
                // the face buffer is ordered as a world-Z sweep of the cell grid,
                // so relative to the camera one half of the view is drawn
                // back-to-front (correct translucent layering: near surface blends
                // over far surface) while the other half is front-to-back (wrong:
                // the far wall, the interior dividers and even the opposite top/
                // bottom face blend OVER the near one - "the underside is see-
                // through on one side, the topside on the other", mirrored between
                // the views from above and below the deck, split along the world
                // plane through the camera that flips the sweep's correctness).
                // culling the backfaces removes the far wall of every box entirely,
                // and depth writing (below) resolves the near-most surface of
                // overlapping boxes order-independently, so the blend layering can
                // never expose cloud interiors again.
                .withCull(true)
                // ordinary hardware depth test (vanilla clouds do the same): the
                // whole frame is drawn with an extended far plane (GameRendererMixin
                // rewrites it before the projection UBO is uploaded), so the cloud
                // geometry and the scene depth buffer live in ONE consistent depth
                // space and terrain/entities/vehicles occlude the clouds through
                // the depth test - stable and sampler-free. depth writing is ON:
                // a cloud cell's near surface then always wins over any farther
                // cloud surface no matter the buffer order (a farther fragment
                // fails LEQUAL and is dropped; a nearer fragment drawn later still
                // passes). rain/snow (weather pass, drawn after) correctly hides
                // behind cloud surfaces; entities render before this pass and are
                // unaffected.
                // the DH LoD depth is still tested manually in the fragment
                // shader: DH composites LoD terrain without touching the main
                // depth buffer at all.
                .withDepthTestFunction(DepthTestFunction.LEQUAL_DEPTH_TEST)
                .withDepthWrite(true)
                .withUniform("CloudInfo", UniformType.UNIFORM_BUFFER)
                .withUniform("VoxelData", UniformType.TEXEL_BUFFER, TextureFormat.RED8I)
                .withSampler("DhDepth")
                .withLocation(Identifier.of(NoWeatherHigherCloud.MOD_ID, "pipeline/nhc_voxel_clouds"))
                .build();
        this.cloudInfoBuffer = new MappableRingBuffer(() -> "NHC Cloud Info UBO", 130, UBO_SIZE);
    }

    public void close() {
        this.cloudInfoBuffer.close();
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
     *                         the depth attachment was written with; parsed for
     *                         its near/far pair (see {@link #extractNearFar}) so
     *                         the shader can linearize window depths from both
     *                         this projection and DH's to physical distances
     * @param positionMatrix   the frame's rotation-only model view matrix, the
     *                         same one vanilla terrain/entities are drawn with
     *                         (captured at WorldRenderer#render entry)
     * @param lodDepthView     Distant Horizons' LoD depth texture view for this
     *                         frame, or null when DH is absent/disabled (the shader
     *                         then skips the manual LoD occlusion test)
     * @param lodReverseZ      depth convention of that view: 0.0 = forward-Z (empty
     *                         = 1.0, same as the main depth buffer), 1.0 = reverse-Z
     *                         (empty = 0.0; the shader converts with 1.0 - x before
     *                         comparing). only meaningful when lodDepthView != null.
     * @param dhNear           DH's own near clip plane in blocks (the projection DH
     *                         wrote its depth buffer with), or a negative value when
     *                         unknown (then the shader skips the LoD occlusion test)
     * @param dhFar            DH's own far clip plane in blocks; see {@code dhNear}
     */
    public void render(Camera camera, Matrix4f projectionMatrix, Matrix4f positionMatrix, double windOffset,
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
        // near/far of the world projection (already far-plane-extended by
        // GameRendererMixin, so the cloud geometry reaches renderDistance
        // without being clipped): ONLY needed to convert this fragment's
        // window depth and DH's LoD window depth to physical view distances
        // for the manual LoD occlusion test. occlusion against the main
        // scene (terrain, entities, vehicles) runs through the hardware
        // depth test in one consistent depth space now.
        float[] nearFar = extractNearFar(projectionMatrix);
        this.cloudInfoBuffer.rotate();
        try (GpuBuffer.MappedView mapped = RenderSystem.getDevice().createCommandEncoder()
                .mapBuffer(this.cloudInfoBuffer.getBlocking(), false, true)) {
            Std140Builder.intoBuffer(mapped.data())
                    .putVec4(cloudColor)
                    .putVec3(-offsetX, (float) (this.config.height - camPos.y), -offsetZ)
                    .putVec3(this.cellSize, 1.0f, this.cellSize)
                    .putVec4((float) this.config.thickness, (float) this.config.renderDistance,
                            0.0f, (float) this.config.towerHeight)
                    .putVec4(overcastSmooth, 0.0f, 0.0f, 0.0f)
                    .putVec4(framebuffer.textureWidth, framebuffer.textureHeight,
                            lodDepthView != null ? 1.0f : 0.0f, lodReverseZ)
                    // the manual occlusion tests linearize the world depth and
                    // the LoD depth to physical view distances before comparing
                    // them (the two depth buffers live in different projection
                    // spaces); a -1 near/far means "not parseable / unknown"
                    // and the shader then skips the matching test
                    .putVec4(nearFar != null ? nearFar[0] : -1.0f,
                            nearFar != null ? nearFar[1] : -1.0f, dhNear, dhFar);
        }

        // the frame's own rotation-only position matrix (captured at
        // WorldRenderer#render entry) - the exact matrix vanilla terrain and
        // entities are drawn with, so the cloud geometry shares the scene's
        // view space by construction.
        GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
                .write(positionMatrix, new Vector4f(1.0f, 1.0f, 1.0f, 1.0f), new Vector3f(), new Matrix4f());

        RenderSystem.ShapeIndexBuffer shapeIndexBuffer = RenderSystem.getSequentialBuffer(VertexFormat.DrawMode.QUADS);
        GpuBuffer indexBuffer = shapeIndexBuffer.getIndexBuffer(6 * this.instanceCount);

        // color AND depth attached, exactly like the vanilla clouds pass
        // (CloudRenderer.renderClouds: color view with an OptionalInt load,
        // depth view with an OptionalDouble load): the OptionalDouble.empty()
        // depth load means "keep the existing contents", so the depth test
        // sees the full scene (terrain, entities, vehicles) without the pass
        // ever clearing or writing it.
        try (com.mojang.blaze3d.systems.RenderPass renderPass = RenderSystem.getDevice()
                .createCommandEncoder()
                .createRenderPass(() -> "NHC Voxel Clouds",
                        framebuffer.getColorAttachmentView(), OptionalInt.empty(),
                        framebuffer.getDepthAttachmentView(), OptionalDouble.empty())) {
            renderPass.setPipeline(this.pipeline);
            RenderSystem.bindDefaultUniforms(renderPass);
            renderPass.setUniform("DynamicTransforms", dynamicTransforms);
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
            // test (it is never sampled).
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
     * extracts the near/far planes from a standard perspective projection,
     * accepting BOTH matrix conventions seen in practice:
     *
     * <p>column-major (joml's normal {@code perspective()} output):
     * m32 = -1, m22 = -(f+n)/(f-n), m23 = -2fn/(f-n) -&gt;
     * n = m23/(m22-1), f = m23/(m22+1).</p>
     *
     * <p>row-vector / "LH" transposed layout, which is what Distant Horizons
     * hands {@code WorldRenderer#render} for the whole session once it takes
     * over the far plane (latest.log shows m32 = -2fn/(f-n) ≈ -0.1, m23 = -1):
     * the -1 sits in m23 and the constant term in m32 -&gt;
     * n = m32/(m22-1), f = m32/(m22+1).</p>
     *
     * <p>returns {near, far}, or null for a non-perspective matrix (warned,
     * rate-limited) - callers then keep the matrix as-is and skip the depth
     * conversions that need the pair.</p>
     */
    public static float[] extractNearFar(Matrix4f proj) {
        float m22 = proj.m22();
        double c; // the -2fn/(f-n) constant term, wherever it lives
        if (Math.abs(proj.m32() + 1.0f) < 1.0e-4f) {
            c = proj.m23();
        } else if (Math.abs(proj.m23() + 1.0f) < 1.0e-4f) {
            c = proj.m32();
        } else {
            c = Double.NaN;
        }
        // NaN c simply propagates into the finiteness check below
        float far = (float) (c / (m22 + 1.0));
        float near = (float) (c / (m22 - 1.0));
        if (Float.isFinite(near) && Float.isFinite(far) && near > 0.0f && far > near) {
            return new float[]{near, far};
        }
        if (nearFarFallbackLogged < NEAR_FAR_WARN_LIMIT) {
            nearFarFallbackLogged++;
            LOGGER.warn("cloud projection is not a standard perspective matrix (m32={}, m22={}, m23={}); the cloud far-plane extension and the LoD depth occlusion are skipped (clouds clip at the world far plane) while this persists",
                    proj.m32(), proj.m22(), proj.m23());
        }
        return null;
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

        // cell top, including cumulonimbus towers (same continuous math as
        // rebuildGeometry and the vertex shader; 0.5-block quantization from
        // the fixed-point packing is the only rounding on the GPU side)
        float ramp = Math.max(0.05f, (1.0f - this.config.density) * 0.3f) * (1.0f + oc * 0.6f);
        float t = Math.min(1.0f, (v - threshold) / ramp);
        float topY = (float) this.config.thickness * (0.125f + 0.875f * heightEase(t));
        if (this.config.towerHeight > 0.0) {
            float towerCutoff = 0.60f - 0.10f * oc;
            float tf = this.noise.fbm2(cellX * (float) this.cellSize / TOWER_FEATURE, cellZ * (float) this.cellSize / TOWER_FEATURE, 3, 2.0f, 0.5f);
            if (tf > towerCutoff) {
                float tt = Math.min(1.0f, (tf - towerCutoff) / TOWER_RAMP);
                topY += (float) this.config.towerHeight * heightEase(tt);
            }
        }
        return y >= this.config.height && y <= this.config.height + topY;
    }

    /**
     * height shaping curve: eases toward 1 without ever hard-saturating, so
     * even deep-overcast regions (where the raw t pegs at 1) keep slow height
     * undulation instead of one perfectly flat plate. applied to both the
     * base thickness ramp and the tower ramp.
     */
    private static float heightEase(float t) {
        return 1.0f - (float) Math.exp(-2.2 * t);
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
            this.cellTopY = new float[cellCount];
        }
        int[] info = this.cellInfo;
        float[] topYs = this.cellTopY;

        // pass 1: decide cloud presence and the continuous box height per cell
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
                // continuous height: t drives an eased box top; cumulonimbus
                // towers add an eased extra column on top. deliberately NOT
                // quantized to 8+8 integer levels any more: the old stepped
                // heights were the "flat plate vs stepped blocks" contrast.
                float ramp = baseRamp * (1.0f + overcast * 0.6f);
                float t = Math.min(1.0f, (v - threshold) / ramp);
                float topY = (float) this.config.thickness * (0.125f + 0.875f * heightEase(t));
                if (useTowers) {
                    // cumulonimbus towers: rarer when the sky is calm, more common
                    // in storms (the global overcast factor lowers the cutoff)
                    float towerCutoff = 0.60f - 0.10f * overcast;
                    float tf = this.noise.fbm2(worldX * (float) this.cellSize / TOWER_FEATURE, worldZ * (float) this.cellSize / TOWER_FEATURE, 3, 2.0f, 0.5f);
                    if (tf > towerCutoff) {
                        float tt = Math.min(1.0f, (tf - towerCutoff) / TOWER_RAMP);
                        topY += (float) this.config.towerHeight * heightEase(tt);
                    }
                }
                info[idx] = 0;
                topYs[idx] = topY;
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
                    if (info[idx] < 0) {
                        continue;
                    }
                    float topY = topYs[idx];

                    // top and bottom always
                    written += writeFace(buffer, relX, relZ, Direction.UP.getIndex(), topY);
                    written += writeFace(buffer, relX, relZ, Direction.DOWN.getIndex(), topY);
                    // side walls: emitted when the neighbor is empty OR strictly
                    // lower in ACTUAL box height. this guarantees the taller
                    // box's wall is drawn exactly once and no see-through gap
                    // remains between cells of different heights - the old
                    // "neighbor is a cloud => skip" rule left holes wherever a
                    // thin cell touched a thick one, and the old packed
                    // (tower, level) comparison order disagreed with real
                    // heights for a few percent of boundaries.
                    if (sideExposed(info, topYs, cellsPerSide, range, relX, relZ - 1, topY)) {
                        written += writeFace(buffer, relX, relZ, Direction.NORTH.getIndex(), topY);
                    }
                    if (sideExposed(info, topYs, cellsPerSide, range, relX, relZ + 1, topY)) {
                        written += writeFace(buffer, relX, relZ, Direction.SOUTH.getIndex(), topY);
                    }
                    if (sideExposed(info, topYs, cellsPerSide, range, relX - 1, relZ, topY)) {
                        written += writeFace(buffer, relX, relZ, Direction.WEST.getIndex(), topY);
                    }
                    if (sideExposed(info, topYs, cellsPerSide, range, relX + 1, relZ, topY)) {
                        written += writeFace(buffer, relX, relZ, Direction.EAST.getIndex(), topY);
                    }
                }
            }
            this.instanceCount = written / FACE_TEXELS;
            // the draw count is derived from instanceCount, so stale texels beyond
            // it are never sampled
        }
    }

    /** true when a side wall at this boundary must be drawn by this cell */
    private static boolean sideExposed(int[] info, float[] topYs, int cellsPerSide, int range,
                                       int relX, int relZ, float topY) {
        if (relX < -range || relX > range || relZ < -range || relZ > range) {
            return true; // region edge: draw the wall (distance-faded anyway)
        }
        int idx = (relZ + range) * cellsPerSide + (relX + range);
        return info[idx] < 0 || topY > topYs[idx] + 1.0e-2f;
    }

    /**
     * writes one 5-texel face entry; returns texels written. the box height
     * travels as a 16-bit fixed-point value (0.5 blocks per unit): low three
     * bits in the flags texel, next five in the fourth texel, top eight in the
     * fifth. the shader decodes it back with {@link #HEIGHT_SCALE}.
     */
    private int writeFace(ByteBuffer buffer, int relX, int relZ, int direction, float topY) {
        int q = Math.round(topY * HEIGHT_SCALE);
        if (q < 0) {
            q = 0;
        } else if (q > 65535) {
            q = 65535; // 32767 blocks of box height: beyond any sane config
        }
        int flags = (direction & 7) | ((q & 7) << FLAG_HEIGHT_SHIFT);
        if ((relX & 1) != 0) flags |= FLAG_EXTRA_X;
        if ((relZ & 1) != 0) flags |= FLAG_EXTRA_Z;
        buffer.put((byte) (relX >> 1));
        buffer.put((byte) (relZ >> 1));
        buffer.put((byte) flags);
        buffer.put((byte) (((q >>> 3) & 31) << EXTRA_HEIGHT_SHIFT));
        buffer.put((byte) (q >>> 8));
        return FACE_TEXELS;
    }
}
