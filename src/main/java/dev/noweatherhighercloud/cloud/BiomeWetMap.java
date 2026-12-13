package dev.noweatherhighercloud.cloud;

import net.minecraft.client.world.ClientWorld;
import org.jspecify.annotations.Nullable;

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
 * <p>uses {@code BiomeAccess#getBiomeForNoiseGen}: a single-corner biome grid
 * lookup (pure noise evaluation, no chunk access), ~8x cheaper than the
 * interpolated {@code World#getBiome} and returning the same answer for a
 * binary flag like {@code hasPrecipitation} (both resolve to the nearest
 * 4-block biome grid cell). 17 samples per client tick cost well under
 * 0.1 ms, so no caching layer is needed (an earlier per-cell design with a
 * rolling grid / GPU texture was removed: biomes are not always wide, and
 * per-cell wetness made small dry biomes punch isolated holes in the cloud
 * deck).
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

    /**
     * biome precipitation factor (1.0 = wet, 0.0 = dry) at the given world
     * position. {@code y} should sit inside the cloud layer; the overworld
     * biome grid is column-based so the exact altitude barely matters, it is
     * sampled for correctness in dimensions with vertical biome variation.
     * a null world (not in a world yet) falls back to the neutral "wet"
     * factor, matching the legacy global behavior.
     */
    private static float binaryWet(@Nullable ClientWorld world, double y, double x, double z) {
        if (world == null) {
            return 1.0f;
        }
        return world.getBiomeAccess().getBiomeForNoiseGen(x, y, z).value().hasPrecipitation() ? 1.0f : 0.0f;
    }

    /**
     * spatially smoothed precipitation fraction (0..1) around a world xz
     * position: the share of {@link #binaryWet} samples that are wet, taken
     * at the center plus two concentric rings (offset by half a step so the
     * rings do not alias onto each other), shaped through the
     * {@link #WET_FLOOR}/{@link #WET_CEIL} deadzone. deep inside one biome
     * kind the result saturates at 0 or 1; a small dry pocket inside wet
     * terrain barely moves it (no holes in the deck), stray rivers inside
     * dry terrain stay fully clear, and crossing a real biome border ramps
     * it over ~2 * {@link #RING_OUTER} blocks.
     *
     * <p>called once per client tick by {@code WeatherControl}; the result
     * is additionally low-pass filtered there, so per-sample quantization
     * (a ring sample flipping wet/dry) never shows up as a visual pop.
     */
    public static float wetnessFraction(@Nullable ClientWorld world, double y, double x, double z) {
        if (world == null) {
            return 1.0f;
        }
        int wet = 0;
        int total = 0;
        if (binaryWet(world, y, x, z) > 0.5f) {
            wet++;
        }
        total++;
        for (int ring = 0; ring < 2; ring++) {
            double radius = ring == 0 ? RING_INNER : RING_OUTER;
            // half-step offset between the two rings
            double phase = ring * (Math.PI / RING_SAMPLES);
            for (int i = 0; i < RING_SAMPLES; i++) {
                double a = phase + i * (2.0 * Math.PI / RING_SAMPLES);
                if (binaryWet(world, y, x + Math.cos(a) * radius, z + Math.sin(a) * radius) > 0.5f) {
                    wet++;
                }
                total++;
            }
        }
        float ratio = (float) wet / (float) total;
        // deadzone + smoothstep shaping (see WET_FLOOR / WET_CEIL): stray wet
        // samples (rivers & co.) stay fully clear, real borders still ramp
        float t = (ratio - WET_FLOOR) / (WET_CEIL - WET_FLOOR);
        t = t < 0.0f ? 0.0f : (t > 1.0f ? 1.0f : t);
        return t * t * (3.0f - 2.0f * t);
    }
}