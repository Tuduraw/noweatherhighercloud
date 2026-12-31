package dev.noweatherhighercloud.cloud;

import dev.noweatherhighercloud.WeatherControl;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.biome.source.BiomeCoords;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;

/**
 * biome precipitation lookups behind the biome-linked weather transitions
 * ({@code clouds.biomeWeather}): 1.0 where the biome at a position receives
 * precipitation (plains & co.), 0.0 where it is dry (desert & co.).
 *
 * <p>the cloud/weather code never asks for a single exact point any more:
 * {@link #wetnessFraction} averages the binary answers over a ring of
 * samples around the camera, so the overcast treatment stays a SINGLE global
 * sky state (no per-cell holes over small dry biomes) while biome borders
 * produce a gradual, position-driven transition instead of a pop: the
 * fraction ramps over roughly twice the outer ring's radius (~256 blocks)
 * as the camera approaches and crosses a border, and a deadzone shaping
 * keeps scattered rivers inside dry terrain from ever reaching the wet
 * extreme. on top of that, {@code WeatherControl} low-pass filters the
 * result over ~1 s of game time, so even fast movement never snaps the
 * sky.
 *
 * <p>reads the 4-block biome grid of the loaded chunks directly, ~8x cheaper
 * than the interpolated {@code World#getBiome} and equivalent for a binary
 * flag like {@code hasPrecipitation}. samples in chunks the client has not
 * loaded are ignored: the world reports those as plains (= wet), which would
 * keep a desert from ever reading as dry with a view distance below the outer
 * ring's 8 chunks. the 17 samples are cheap, so there is no
 * per-sample cache (an earlier per-cell design with a rolling grid /
 * GPU texture was removed: biomes are not always wide, and per-cell wetness
 * made small dry biomes punch isolated holes in the cloud deck).
 */
public final class BiomeWetMap {
    private BiomeWetMap() {
    }

    /** inner sample ring radius (blocks): local response right next to the camera */
    private static final double RING_INNER = 48.0;
    /** outer sample ring radius (blocks): sets the full transition width -
     *  roughly 2x this value (~256 blocks of travel from the first to the
     *  last sample flipping) when crossing a straight biome border. kept
     *  compact on purpose: real terrain mixes rivers and other small
     *  precipitation biomes into dry ones at high frequency, so a wide ring
     *  never reaches the dry extreme near a desert (the user-visible
     *  "clearly clear over the desert" state). */
    private static final double RING_OUTER = 128.0;
    /** samples per ring */
    private static final int RING_SAMPLES = 8;

    /**
     * wet-fraction shaping window. the raw sample fraction over dry terrain
     * rarely sits at exactly 0 - scattered rivers / stream edges inside a
     * desert keep a few samples wet. fractions below {@link #WET_FLOOR}
     * therefore map to fully clear and fractions above {@link #WET_CEIL} to
     * fully overcast, with a smoothstep in between: the sky still ramps
     * gradually across a real biome border, but stray wet samples no longer
     * keep the whole region permanently hazy.
     */
    private static final float WET_FLOOR = 0.15f;
    private static final float WET_CEIL = 0.85f;

    /** sample positions relative to the camera (x, z pairs): center + both rings */
    private static final double[] OFFSETS = buildOffsets();

    private static double[] buildOffsets() {
        double[] offsets = new double[2 * (1 + 2 * RING_SAMPLES)];
        int n = 2; // the first pair stays (0, 0): the center
        for (int ring = 0; ring < 2; ring++) {
            double radius = ring == 0 ? RING_INNER : RING_OUTER;
            // half-step offset so the rings do not alias onto each other
            double phase = ring * (Math.PI / RING_SAMPLES);
            for (int i = 0; i < RING_SAMPLES; i++) {
                double a = phase + i * (2.0 * Math.PI / RING_SAMPLES);
                offsets[n++] = Math.cos(a) * radius;
                offsets[n++] = Math.sin(a) * radius;
            }
        }
        return offsets;
    }

    /**
     * spatially smoothed precipitation fraction (0..1) around a world xz
     * position: the share of loaded samples (center plus two concentric
     * rings) whose biome receives precipitation, shaped through the
     * {@link #WET_FLOOR}/{@link #WET_CEIL} deadzone. deep inside one biome
     * kind the result saturates at 0 or 1; a small dry pocket inside wet
     * terrain barely moves it (no holes in the deck), stray rivers inside
     * dry terrain stay fully clear, and crossing a real biome border ramps
     * it over ~2 * {@link #RING_OUTER} blocks. {@code y} should sit inside
     * the cloud layer; it only matters in dimensions with vertical biome
     * variation. with nothing loaded yet the result is the neutral 1 (wet).
     *
     * <p>called by {@code WeatherControl} when the camera changes biome cell or
     * new data arrives; the result is additionally low-pass filtered there, so per-sample quantization
     * (a ring sample flipping wet/dry) never shows up as a visual pop.
     */
    public static float wetnessFraction(ClientWorld world, double y, double x, double z) {
        int biomeY = BiomeCoords.fromBlock(MathHelper.floor(y));
        int wet = 0;
        int total = 0;
        for (int i = 0; i < OFFSETS.length; i += 2) {
            int biomeX = BiomeCoords.fromBlock(MathHelper.floor(x + OFFSETS[i]));
            int biomeZ = BiomeCoords.fromBlock(MathHelper.floor(z + OFFSETS[i + 1]));
            Chunk chunk = world.getChunk(BiomeCoords.toChunk(biomeX), BiomeCoords.toChunk(biomeZ),
                    ChunkStatus.BIOMES, false);
            if (chunk == null) {
                continue;
            }
            total++;
            if (chunk.getBiomeForNoiseGen(biomeX, biomeY, biomeZ).value().hasPrecipitation()) {
                wet++;
            }
        }
        if (total == 0) {
            return 1.0f;
        }
        return WeatherControl.smoothstep(((float) wet / total - WET_FLOOR) / (WET_CEIL - WET_FLOOR));
    }
}
