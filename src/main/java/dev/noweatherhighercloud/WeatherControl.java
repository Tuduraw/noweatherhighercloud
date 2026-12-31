package dev.noweatherhighercloud;

import dev.noweatherhighercloud.cloud.BiomeWetMap;
import dev.noweatherhighercloud.config.ConfigManager;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import org.jspecify.annotations.Nullable;

/**
 * central helper for the "clear sky above altitude" behavior.
 * computes a fade factor (1 = full vanilla weather, 0 = fully clear)
 * based on the camera entity's Y coordinate.
 */
public final class WeatherControl {
    private WeatherControl() {
    }

    /**
     * minimum number of blocks the clear-sky cutoff is raised INTO the cloud
     * layer interior (see {@link #effectiveCutoffY}), so that even with a
     * hard cutoff (gradient width 0) the switch happens inside the cloud
     * mass where the inside-clouds snow effect masks it
     */
    private static final double MIN_INSIDE_MARGIN = 8.0;

    /**
     * the altitude above which the sky is fully clear: the configured
     * {@code weather.clearAboveY}, but while the custom clouds are enabled
     * the cutoff is raised automatically so that it sits INSIDE the cloud
     * layer:
     * <ul>
     *   <li>never below the bottom of the layer ({@code clouds.height}) -
     *       otherwise the weather would turn clear at a fixed low altitude
     *       long before the player reaches a high cloud deck;</li>
     *   <li>raised a small margin into the layer interior so the whole
     *       transition band ({@code weather.clearGradientBlocks}) completes
     *       inside the cloud volume. the "snow inside clouds" effect
     *       ({@code clouds.snowInside}) then visually masks the clear-over:
     *       once the camera is inside the cloud mass precipitation is snow,
     *       so the switch to clear skies happens out of sight instead of
     *       thinning the rain a few blocks BELOW the cloud bottom face.</li>
     * </ul>
     * an explicitly configured {@code clearAboveY} above the layer keeps
     * priority (the correction only ever raises the cutoff).
     */
    private static double effectiveCutoffY() {
        ModConfig.Weather weather = ConfigManager.get().weather;
        ModConfig.Clouds clouds = ConfigManager.get().clouds;
        double cutoff = weather.clearAboveY;
        if (clouds.enabled) {
            // margin: at least MIN_INSIDE_MARGIN blocks into the layer (so a
            // hard cutoff already sits inside it) or one gradient band wide,
            // whichever is larger, but never past the layer bottom + thickness
            double margin = Math.min(clouds.thickness - 1.0,
                    Math.max(weather.clearGradientBlocks, MIN_INSIDE_MARGIN));
            cutoff = Math.max(cutoff, clouds.height + margin);
        }
        return cutoff;
    }

    /**
     * @return 1.0 when weather should behave exactly like vanilla,
     *         0.0 when the sky must be fully clear at the given Y,
     *         smoothstep in between (inside the gradient band).
     */
    public static float fadeAtY(double y) {
        ModConfig.Weather weather = ConfigManager.get().weather;
        if (!weather.enabled) {
            return 1.0f;
        }
        double cutoff = effectiveCutoffY();
        if (y >= cutoff) {
            return 0.0f;
        }
        double gradient = weather.clearGradientBlocks;
        if (gradient <= 0.0 || y <= cutoff - gradient) {
            return 1.0f;
        }
        return 1.0f - smoothstep((float) ((y - (cutoff - gradient)) / gradient));
    }

    /** cubic ease of {@code t}, clamped to 0..1 */
    public static float smoothstep(float t) {
        t = Math.clamp(t, 0.0f, 1.0f);
        return t * t * (3.0f - 2.0f * t);
    }

    /** fade factor based on the current camera entity (or 1.0 if unavailable) */
    public static float cameraFade() {
        Entity camera = MinecraftClient.getInstance().getCameraEntity();
        return camera == null ? 1.0f : fadeAtY(camera.getY());
    }

    /**
     * multiplier for the client's rain gradient: the altitude clear (no rain
     * above the cutoff) times the dry-biome clear (desert & co. never get
     * rain, so no rain darkening there either, even while the world weather
     * is rainy). neutral when both features of the mod are switched off.
     */
    public static float rainFade() {
        ModConfig config = ConfigManager.get();
        if (!config.weather.enabled && !config.clouds.enabled) {
            return 1.0f;
        }
        return cameraFade() * biomeRainFactor;
    }

    /** true when lightning rendering should be suppressed at the camera position */
    public static boolean shouldHideLightning() {
        ModConfig.Weather weather = ConfigManager.get().weather;
        return weather.enabled && weather.hideLightningAbove && cameraFade() <= 0.0f;
    }

    /**
     * raw (pre-altitude-fade) rain gradient, recorded by the WorldMixin before
     * the fade is applied. used to react to the world's weather state without
     * being affected by the "clear above altitude" behavior.
     */
    private static float rawRainGradient;

    public static void noteRawRainGradient(float gradient) {
        rawRainGradient = gradient;
    }

    /** the recorded raw rain gradient (see {@link #noteRawRainGradient}) */
    public static float rawRainGradient() {
        return rawRainGradient;
    }

    /**
     * biome precipitation factor: how much of the sky around the camera
     * "receives" the rain - 1.0 = fully wet (storm treatment), 0.0 = fully
     * dry (clear-weather look, desert & co.). vanilla drops no rain in dry
     * biomes even while the world weather is rainy; the rain gradient (sky
     * darkening) and the cloud overcast are scaled by this factor so those
     * biomes keep a clear look.
     *
     * <p>two target sources, selected by {@code clouds.biomeWeather}:
     * <ul>
     *   <li>ON (default): the spatially smoothed wet fraction around the
     *       camera ({@link BiomeWetMap#wetnessFraction}) - the whole sky
     *       still changes as ONE state (no per-cell holes over small dry
     *       biomes), but crossing a biome border ramps the factor over
     *       ~256 blocks of travel instead of flipping at the border. a
     *       deadzone shaping keeps scattered rivers inside dry terrain from
     *       ever reaching the wet extreme, so deserts read as clearly
     *       clear even where rivers cross them.</li>
     *   <li>OFF: the binary precipitation flag of the single biome under
     *       the camera (the original behavior).</li>
     * </ul>
     *
     * <p>either way the factor is advanced once per client tick toward the
     * last sampled target at a fixed rate, low-pass filtering both sources (the
     * ring sampling quantizes to 1/17 steps, and world changes can jump the
     * target).
     */
    private static float biomeRainFactor = 1.0f;
    /** how far the biome factor moves per client tick (full range in 20 ticks
     *  = 1 s; kept slow-ish because every quantized coverage/overcast step
     *  rebuilds the voxel geometry, and a fast ramp would stutter across the
     *  whole transition) */
    private static final float BIOME_FACTOR_STEP = 0.05f;

    /*
     * the biomes are only read again when something the result depends on has
     * changed: the camera moved to another biome cell (or, with biomeWeather
     * off, another block), another world or config, or new chunk / biome data.
     */
    private static float biomeTarget = 1.0f;
    @Nullable
    private static World sampledWorld;
    @Nullable
    private static ModConfig sampledConfig;
    @Nullable
    private static BlockPos sampledPos;
    private static boolean biomesDirty;

    /** new chunk or biome data arrived: read the biomes again on the next tick */
    public static void markBiomesDirty() {
        biomesDirty = true;
    }

    /** moves {@link #biomeRainFactor} toward the local weather state; call once per client tick */
    public static void updateBiomeFactor() {
        MinecraftClient client = MinecraftClient.getInstance();
        Entity camera = client.getCameraEntity();
        if (client.world == null || camera == null) {
            sampledWorld = null;
            biomeTarget = 1.0f;
        } else {
            ModConfig config = ConfigManager.get();
            BlockPos pos = BlockPos.ofFloored(camera.getX(), camera.getY(), camera.getZ());
            if (config.clouds.biomeWeather) {
                // the center of the 4-block biome cell, at a fixed height
                pos = new BlockPos((pos.getX() & ~3) + 2, 0, (pos.getZ() & ~3) + 2);
            }
            if (biomesDirty || client.world != sampledWorld || config != sampledConfig
                    || !pos.equals(sampledPos)) {
                biomesDirty = false;
                sampledWorld = client.world;
                sampledConfig = config;
                sampledPos = pos;
                biomeTarget = sampleBiomes(client.world, config.clouds, pos);
            }
        }
        biomeRainFactor = Math.clamp(biomeTarget,
                biomeRainFactor - BIOME_FACTOR_STEP, biomeRainFactor + BIOME_FACTOR_STEP);
    }

    private static float sampleBiomes(ClientWorld world, ModConfig.Clouds clouds, BlockPos pos) {
        if (clouds.biomeWeather) {
            // smoothed around the camera: center + two rings of biome
            // precipitation samples (see BiomeWetMap). sampled at the cloud
            // layer height - the overworld biome grid is column-based, the
            // altitude only matters for dimensions with vertical biome
            // variation.
            return BiomeWetMap.wetnessFraction(world, clouds.height, pos.getX(), pos.getZ());
        }
        Biome biome = world.getBiome(pos).value();
        return biome.hasPrecipitation() ? 1.0f : 0.0f;
    }

    /**
     * the rain-gradient part of {@link #overcastFactor()} without the
     * biome scaling: 0 = clear skies, 1 = fully overcast. derived
     * from the raw rain gradient (vanilla ramps it smoothly when weather
     * changes, so no extra smoothing is needed). returns 0 when
     * {@code clouds.weatherReactive} is disabled.
     */
    private static float rainOvercast() {
        ModConfig.Clouds clouds = ConfigManager.get().clouds;
        if (!clouds.weatherReactive) {
            return 0.0f;
        }
        // vanilla considers "raining" above 0.2; ramp to full overcast at 0.8
        return smoothstep((rawRainGradient - 0.2f) / 0.6f);
    }

    /**
     * 0 = clear skies, 1 = fully overcast. {@link #rainOvercast()} scaled by
     * the local biome precipitation factor (see {@link #biomeRainFactor}),
     * so dry biomes (desert & co.) keep clear-weather clouds even while it
     * rains elsewhere in the world.
     */
    public static float overcastFactor() {
        return rainOvercast() * biomeRainFactor;
    }

    /**
     * cloud coverage to actually render: blends the configured coverage toward
     * {@code clouds.overcastCoverage} as the weather turns rainy/stormy.
     */
    public static float effectiveCoverage(ModConfig.Clouds clouds) {
        float base = clouds.coverage;
        float factor = overcastFactor();
        if (factor <= 0.0f) {
            return base;
        }
        float target = Math.max(base, clouds.overcastCoverage);
        return base + (target - base) * factor;
    }
}
