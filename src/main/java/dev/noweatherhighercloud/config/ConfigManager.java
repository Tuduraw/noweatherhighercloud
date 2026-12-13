package dev.noweatherhighercloud.config;

import dev.noweatherhighercloud.NoWeatherHigherCloud;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * loads, saves and hot-reloads {@link ModConfig} from the config directory.
 * tick-based file polling is driven by {@code MinecraftClientMixin#tick}.
 */
public class ConfigManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(NoWeatherHigherCloud.MOD_ID);
    private static final String FILE_NAME = "noweatherhighercloud.json";

    private static ModConfig config = new ModConfig();
    private static Path configPath;
    private static long lastKnownModified;
    private static int ticksSinceCheck;

    public static void init() {
        configPath = FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
        load();
    }

    /** called once per client tick from a mixin; polls the config file every 5 seconds */
    public static void onClientTick() {
        if (++ticksSinceCheck >= 100) {
            ticksSinceCheck = 0;
            checkReload();
        }
    }

    public static void load() {
        try {
            if (configPath != null && Files.exists(configPath)) {
                // update the timestamp BEFORE parsing: a corrupt file must not
                // trigger a reload (and an error spam) every 5 seconds; it is
                // retried on the next actual edit instead
                lastKnownModified = Files.getLastModifiedTime(configPath).toMillis();
                String json = Files.readString(configPath);
                ModConfig parsed = ModConfig.GSON.fromJson(json, ModConfig.class);
                config = parsed != null ? parsed : new ModConfig();
                LOGGER.info("Loaded config from {}", configPath);
            } else {
                config = new ModConfig();
                if (configPath != null) {
                    save();
                }
                LOGGER.info("Created default config at {}", configPath);
            }
        } catch (Exception e) {
            LOGGER.error("Failed to read config {}, falling back to defaults", configPath, e);
            config = new ModConfig();
        }
        sanitize();
    }

    public static void save() {
        if (configPath == null) return;
        try {
            Files.createDirectories(configPath.getParent());
            Files.writeString(configPath, ModConfig.GSON.toJson(config),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            lastKnownModified = Files.getLastModifiedTime(configPath).toMillis();
        } catch (IOException e) {
            LOGGER.error("Failed to save config to {}", configPath, e);
        }
    }

    private static void checkReload() {
        try {
            if (configPath != null && Files.exists(configPath)) {
                long modified = Files.getLastModifiedTime(configPath).toMillis();
                if (modified != lastKnownModified) {
                    LOGGER.info("Config file changed, reloading");
                    load();
                }
            }
        } catch (IOException ignored) {
        }
    }

    public static ModConfig get() {
        return config;
    }

    /** deep copy of a config via its JSON form; used by the settings screen */
    public static ModConfig copy(ModConfig source) {
        return ModConfig.GSON.fromJson(ModConfig.GSON.toJson(source), ModConfig.class);
    }

    /**
     * commits a config edited in the in-game settings screen: sanitizes it,
     * installs it (the renderers pick up the fresh instance on the next
     * frame) and writes it to disk. a no-op when nothing actually changed,
     * so closing the screen without edits does not rebuild the clouds.
     */
    public static void apply(ModConfig newConfig) {
        if (newConfig == null) {
            return;
        }
        sanitize(newConfig);
        if (ModConfig.GSON.toJson(newConfig).equals(ModConfig.GSON.toJson(config))) {
            return;
        }
        config = newConfig;
        save();
        LOGGER.info("Config updated from the in-game settings screen");
    }

    private static void sanitize() {
        if (config == null) config = new ModConfig();
        sanitize(config);
    }

    private static void sanitize(ModConfig cfg) {
        if (cfg.weather == null) cfg.weather = new ModConfig.Weather();
        if (cfg.clouds == null) cfg.clouds = new ModConfig.Clouds();
        int rd = cfg.clouds.renderDistance;
        if (rd < 32 || rd > 65536) {
            LOGGER.warn("clouds.renderDistance {} is out of range (32..65536) and was clamped", rd);
        }
        // upper bound 65536: the voxel renderer scales its cell size with the
        // distance (LOD) so the rebuild cost stays bounded; the volumetric
        // renderer scales its raymarch step count adaptively. very long
        // distances are most useful together with LoD-style rendering mods.
        cfg.clouds.renderDistance = clampInt(rd, 32, 65536);
        cfg.clouds.coverage = clamp01(cfg.clouds.coverage);
        cfg.clouds.density = clamp01(cfg.clouds.density);
        cfg.clouds.overcastCoverage = clamp01(cfg.clouds.overcastCoverage);
        cfg.clouds.overcastVariation = clamp01(cfg.clouds.overcastVariation);
        // sanity bounds for the free-form numeric fields (the settings screen
        // allows typing values beyond the slider ranges, up to these limits)
        cfg.clouds.height = clampDouble(cfg.clouds.height, 0.0, 65536.0);
        cfg.clouds.thickness = clampDouble(cfg.clouds.thickness, 4.0, 4096.0);
        cfg.clouds.towerHeight = clampDouble(cfg.clouds.towerHeight, 0.0, 4096.0);
        cfg.clouds.volumetricDensity = clampDouble(cfg.clouds.volumetricDensity, 0.1, 4.0);
        if (cfg.weather.clearGradientBlocks < 0) cfg.weather.clearGradientBlocks = 0;
        if (cfg.clouds.style == null) cfg.clouds.style = ModConfig.Style.VOXEL;
        if (cfg.clouds.quality == null) cfg.clouds.quality = ModConfig.Quality.MEDIUM;
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static double clampDouble(double v, double min, double max) {
        if (Double.isNaN(v)) return min;
        return v < min ? min : (v > max ? max : v);
    }

    private static float clamp01(float v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }
}
