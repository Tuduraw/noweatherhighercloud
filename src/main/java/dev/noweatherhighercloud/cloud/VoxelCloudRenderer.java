package dev.noweatherhighercloud.cloud;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.noweatherhighercloud.NoWeatherHigherCloud;
import dev.noweatherhighercloud.WeatherControl;
import dev.noweatherhighercloud.cloud.noise.ValueNoise;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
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

import java.nio.ByteBuffer;
import java.util.Arrays;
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
    /** noise seed used for clouds.seed = 0; fixed so the layout survives restarts */
    private static final long DEFAULT_SEED = 0x5EEDC10DL;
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
            .putVec4()  // CloudOffset: xyz = camera-relative grid origin, w = overcast factor (0 = clear, 1 = overcast)
            .putVec4()  // Params: thickness, fadeEnd, cellSize, towerHeight
            .putVec4()  // LodDepth: scale, bias, near, far (near 0 = no LoD depth; see LodDepth)
            .putVec2()  // ScreenSize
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
    /** texels (bytes) per face entry: x, z, flags, height-mid, height-high */
    private static final int FACE_TEXELS = 5;
    /** fixed-point height resolution: 2 height units per block */
    private static final float HEIGHT_SCALE = 2.0f;

    /**
     * shared by all instances: the GL backend caches one compiled program per
     * RenderPipeline object until the next resource reload, so building a new
     * pipeline on every config change would recompile and leak one each time.
     */
    private static final RenderPipeline PIPELINE = RenderPipeline.builder()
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
            // whole frame is drawn with an extended far plane (see
            // GameRendererMixin), so the cloud geometry and the scene depth
            // buffer live in ONE consistent depth space and terrain/entities/vehicles occlude the clouds through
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

    private final ValueNoise noise;
    /** immutable for the lifetime of this renderer: every config change creates a new one */
    private final ModConfig.Clouds config;
    /** effective horizontal cell size in blocks (BASE_CELL, scaled up at long distances) */
    private final int cellSize;
    /** grid radius in cells around the camera cell */
    private final int range;

    private final MappableRingBuffer cloudInfoBuffer;
    private final MappableRingBuffer cloudFacesBuffer;

    /** what the current geometry was built for; builtCoverage < 0 = nothing built yet */
    private int builtX;
    private int builtZ;
    private float builtCoverage = -1.0f;
    private float builtOvercast;
    private int instanceCount;
    /** wind drift of the last rendered frame; keeps {@link #isInside} aligned
     *  with the geometry that is actually on screen */
    private double lastDriftX;
    private double lastDriftZ;

    /**
     * box tops (blocks above the layer bottom, 0 = no cloud) of the cell grid
     * being built, with a one-cell empty border so neighbor lookups need no
     * bounds checks
     */
    private final float[] cellTops;

    /**
     * raw noise per world cell. a cell's noise never changes, but the grid is
     * rebuilt whenever the camera (or the wind) crosses a cell border and at
     * every coverage step of a weather transition; without this cache each of
     * those rebuilds re-evaluates up to 10 octaves for up to ~260k cells.
     * the arrays are addressed toroidally (world cell modulo grid size), so
     * moving by one cell only recomputes the row/column that scrolled in.
     */
    private final long[] cachedCell;
    private final float[] cachedBase;
    private final float[] cachedLobe;
    private final float[] cachedTower;

    public VoxelCloudRenderer(ModConfig.Clouds config) {
        this.config = config;
        this.noise = new ValueNoise(config.seed != 0 ? config.seed : DEFAULT_SEED);
        // LOD cell scaling: keeps the rebuild scan bounded at very long render
        // distances while keeping the grid radius >= renderDistance (the
        // 8-bit coordinate packing caps the range at MAX_RANGE cells);
        // a no-op (cellSize == BASE_CELL) up to renderDistance 3060
        this.cellSize = Math.max(BASE_CELL, (int) Math.ceil(config.renderDistance / (double) MAX_RANGE));
        this.range = (int) Math.ceil(config.renderDistance / (double) this.cellSize);

        int side = 2 * this.range + 1;
        this.cellTops = new float[(side + 2) * (side + 2)];
        this.cachedCell = new long[side * side];
        this.cachedBase = new float[side * side];
        this.cachedLobe = new float[side * side];
        this.cachedTower = new float[side * side];
        Arrays.fill(this.cachedBase, Float.NaN);
        Arrays.fill(this.cachedLobe, Float.NaN);
        Arrays.fill(this.cachedTower, Float.NaN);

        this.cloudInfoBuffer = new MappableRingBuffer(() -> "NHC Cloud Info UBO",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, UBO_SIZE);
        // worst case: every cell in the bounding square holds 6 faces
        this.cloudFacesBuffer = new MappableRingBuffer(() -> "NHC Cloud Faces",
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_MAP_WRITE, side * side * 6 * FACE_TEXELS);
    }

    public void close() {
        this.cloudInfoBuffer.close();
        this.cloudFacesBuffer.close();
    }

    /**
     * @param positionMatrix the frame's rotation-only model view matrix, the
     *                       same one vanilla terrain/entities are drawn with
     *                       (captured at WorldRenderer#render entry)
     * @param lodDepth       Distant Horizons' LoD depth for this frame, or null
     *                       (the shader then skips the manual LoD occlusion test)
     */
    public void render(Camera camera, Matrix4f positionMatrix, double windOffset, @Nullable LodDepth lodDepth) {
        Vec3d camPos = camera.getCameraPos();
        // weather-reactive coverage: grows toward overcastCoverage while it
        // rains, scaled by the local biome weather factor (see
        // WeatherControl#overcastFactor) and quantized so the geometry is
        // not rebuilt every frame during transitions. the shader tints and
        // darkens by the unquantized global overcast factor.
        float overcastSmooth = WeatherControl.overcastFactor();
        float coverage = Math.round(WeatherControl.effectiveCoverage(this.config) * 20.0f) / 20.0f;
        float overcast = Math.round(overcastSmooth * 10.0f) / 10.0f;

        // wind drift in world space (diagonal)
        this.lastDriftX = windOffset;
        this.lastDriftZ = windOffset * 0.35;
        double wx = camPos.x + this.lastDriftX;
        double wz = camPos.z + this.lastDriftZ;

        int cx = (int) Math.floor(wx / this.cellSize);
        int cz = (int) Math.floor(wz / this.cellSize);
        float offsetX = (float) (wx - cx * (double) this.cellSize);
        float offsetZ = (float) (wz - cz * (double) this.cellSize);

        if (cx != this.builtX || cz != this.builtZ
                || coverage != this.builtCoverage || overcast != this.builtOvercast) {
            this.builtX = cx;
            this.builtZ = cz;
            this.builtCoverage = coverage;
            this.builtOvercast = overcast;
            rebuildGeometry();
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
        this.cloudInfoBuffer.rotate();
        try (GpuBuffer.MappedView mapped = RenderSystem.getDevice().createCommandEncoder()
                .mapBuffer(this.cloudInfoBuffer.getBlocking(), false, true)) {
            Std140Builder.intoBuffer(mapped.data())
                    .putVec4(cloudColor)
                    .putVec4(-offsetX, (float) (this.config.height - camPos.y), -offsetZ, overcastSmooth)
                    .putVec4((float) this.config.thickness, (float) this.config.renderDistance,
                            this.cellSize, (float) this.config.towerHeight)
                    .putVec4(LodDepth.uniform(lodDepth))
                    .putVec2(framebuffer.textureWidth, framebuffer.textureHeight);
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
        // sees the full scene (terrain, entities, vehicles).
        try (com.mojang.blaze3d.systems.RenderPass renderPass = RenderSystem.getDevice()
                .createCommandEncoder()
                .createRenderPass(() -> "NHC Voxel Clouds",
                        framebuffer.getColorAttachmentView(), OptionalInt.empty(),
                        framebuffer.getDepthAttachmentView(), OptionalDouble.empty())) {
            renderPass.setPipeline(PIPELINE);
            RenderSystem.bindDefaultUniforms(renderPass);
            renderPass.setUniform("DynamicTransforms", dynamicTransforms);
            renderPass.setIndexBuffer(indexBuffer, shapeIndexBuffer.getIndexType());
            renderPass.setUniform("CloudInfo", this.cloudInfoBuffer.getBlocking());
            renderPass.setUniform("VoxelData", this.cloudFacesBuffer.getBlocking());
            // without LoD depth the main depth view is bound as a dummy that
            // the shader never samples
            renderPass.bindTexture("DhDepth",
                    lodDepth != null ? lodDepth.view() : framebuffer.getDepthAttachmentView(),
                    RenderSystem.getSamplerCache().get(FilterMode.NEAREST));
            renderPass.drawIndexed(0, 0, 6 * this.instanceCount, 1);
        }
    }

    /**
     * true when the given world position is inside the volume of a cloud cell
     * of the geometry currently on screen
     */
    public boolean isInside(Vec3d pos) {
        if (this.builtCoverage < 0.0f) {
            return false; // geometry not built yet
        }
        float top = cellTop(
                (int) Math.floor((pos.x + this.lastDriftX) / this.cellSize),
                (int) Math.floor((pos.z + this.lastDriftZ) / this.cellSize));
        double y = pos.y - this.config.height;
        return top > 0.0f && y >= 0.0 && y <= top;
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

    /** noise of a world cell through one of the cache arrays (NaN = not computed yet) */
    private float cellNoise(float[] cache, int slot, int worldX, int worldZ, float feature, int octaves) {
        float v = cache[slot];
        if (Float.isNaN(v)) {
            v = this.noise.fbm2(worldX * (float) this.cellSize / feature,
                    worldZ * (float) this.cellSize / feature, octaves, 2.0f, 0.5f);
            cache[slot] = v;
        }
        return v;
    }

    /**
     * box top of a world cell in blocks above the layer bottom, or 0 when the
     * cell holds no cloud, for the weather state the geometry was built with
     */
    private float cellTop(int worldX, int worldZ) {
        int side = 2 * this.range + 1;
        int slot = Math.floorMod(worldZ, side) * side + Math.floorMod(worldX, side);
        long cell = (long) worldX << 32 | worldZ & 0xffffffffL;
        if (this.cachedCell[slot] != cell) {
            this.cachedCell[slot] = cell;
            this.cachedBase[slot] = Float.NaN;
            this.cachedLobe[slot] = Float.NaN;
            this.cachedTower[slot] = Float.NaN;
        }

        float overcast = this.builtOvercast;
        float threshold = 1.0f - this.builtCoverage;
        // overcast unevenness: a slow lobe field shifts the per-cell threshold up
        // and down, so a stormy full-coverage sky still has patches, gaps and
        // depth variation instead of one flat ceiling
        float lobeAmp = overcast * this.config.overcastVariation * 0.5f;
        if (lobeAmp > 0.0f) {
            float lobe = cellNoise(this.cachedLobe, slot, worldX, worldZ, LOBE_FEATURE, 3);
            threshold += lobeAmp * (lobe * 2.0f - 1.0f);
        }
        float v = cellNoise(this.cachedBase, slot, worldX, worldZ, FEATURE, 4);
        if (v <= threshold) {
            return 0.0f;
        }

        // continuous height: t drives an eased box top; cumulonimbus towers
        // add an eased extra column on top. deliberately NOT quantized to a
        // few integer levels: stepped heights read as flat plates next to
        // stepped blocks. storms make the ramp longer (deeper relief).
        float ramp = Math.max(0.05f, (1.0f - this.config.density) * 0.3f) * (1.0f + overcast * 0.6f);
        float t = Math.min(1.0f, (v - threshold) / ramp);
        float top = (float) this.config.thickness * (0.125f + 0.875f * heightEase(t));
        if (this.config.towerHeight > 0.0) {
            // cumulonimbus towers: rarer when the sky is calm, more common
            // in storms (the global overcast factor lowers the cutoff)
            float cutoff = 0.60f - 0.10f * overcast;
            float tower = cellNoise(this.cachedTower, slot, worldX, worldZ, TOWER_FEATURE, 3);
            if (tower > cutoff) {
                top += (float) this.config.towerHeight * heightEase(Math.min(1.0f, (tower - cutoff) / TOWER_RAMP));
            }
        }
        return top;
    }

    private void rebuildGeometry() {
        int range = this.range;
        int stride = 2 * range + 3; // grid plus the empty border
        float[] tops = this.cellTops;

        // pass 1: box height per cell inside the circular region
        for (int relZ = -range; relZ <= range; relZ++) {
            for (int relX = -range; relX <= range; relX++) {
                tops[(relZ + range + 1) * stride + relX + range + 1] =
                        relX * relX + relZ * relZ > range * range ? 0.0f
                                : cellTop(this.builtX + relX, this.builtZ + relZ);
            }
        }

        // pass 2: emit faces
        this.cloudFacesBuffer.rotate();
        try (GpuBuffer.MappedView mapped = RenderSystem.getDevice().createCommandEncoder()
                .mapBuffer(this.cloudFacesBuffer.getBlocking(), false, true)) {
            ByteBuffer buffer = mapped.data();
            int faces = 0;
            for (int relZ = -range; relZ <= range; relZ++) {
                for (int relX = -range; relX <= range; relX++) {
                    int idx = (relZ + range + 1) * stride + relX + range + 1;
                    float top = tops[idx];
                    if (top <= 0.0f) {
                        continue;
                    }
                    writeFace(buffer, relX, relZ, Direction.UP, top);
                    writeFace(buffer, relX, relZ, Direction.DOWN, top);
                    faces += 2;
                    // side walls: emitted when the neighbor is empty OR strictly
                    // lower. this guarantees the taller box's wall is drawn
                    // exactly once and no see-through gap remains between
                    // cells of different heights.
                    float wall = top - 1.0e-2f;
                    if (wall > tops[idx - stride]) {
                        writeFace(buffer, relX, relZ, Direction.NORTH, top);
                        faces++;
                    }
                    if (wall > tops[idx + stride]) {
                        writeFace(buffer, relX, relZ, Direction.SOUTH, top);
                        faces++;
                    }
                    if (wall > tops[idx - 1]) {
                        writeFace(buffer, relX, relZ, Direction.WEST, top);
                        faces++;
                    }
                    if (wall > tops[idx + 1]) {
                        writeFace(buffer, relX, relZ, Direction.EAST, top);
                        faces++;
                    }
                }
            }
            // the draw count is derived from instanceCount, so stale texels beyond
            // it are never sampled
            this.instanceCount = faces;
        }
    }

    /**
     * writes one 5-texel face entry. the box height travels as a 16-bit
     * fixed-point value (0.5 blocks per unit; the config limits keep it below
     * 16384): low three bits in the flags texel, next five in the fourth
     * texel, top eight in the fifth.
     */
    private static void writeFace(ByteBuffer buffer, int relX, int relZ, Direction direction, float top) {
        int q = Math.round(top * HEIGHT_SCALE);
        int flags = direction.getIndex() | ((q & 7) << FLAG_HEIGHT_SHIFT);
        if ((relX & 1) != 0) flags |= FLAG_EXTRA_X;
        if ((relZ & 1) != 0) flags |= FLAG_EXTRA_Z;
        buffer.put((byte) (relX >> 1));
        buffer.put((byte) (relZ >> 1));
        buffer.put((byte) flags);
        buffer.put((byte) (((q >>> 3) & 31) << EXTRA_HEIGHT_SHIFT));
        buffer.put((byte) (q >>> 8));
    }
}
