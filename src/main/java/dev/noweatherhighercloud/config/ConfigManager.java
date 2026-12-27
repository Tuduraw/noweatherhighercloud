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

    /** hard limits of the free-form numeric settings (JSON and settings screen) */
    public static final double HEIGHT_MIN = 0.0;
    public static final double HEIGHT_MAX = 65536.0;
    public static final double THICKNESS_MIN = 4.0;
    public static final double THICKNESS_MAX = 4096.0;
    public static final double TOWER_MIN = 0.0;
    public static final double TOWER_MAX = 4096.0;
    /**
     * the voxel renderer scales its cell size with the distance (LOD) so the
     * rebuild cost stays bounded; the volumetric renderer scales its raymarch
     * step count adaptively. very long distances are most useful together
     * with LoD-style rendering mods.
     */
    public static final int RENDER_DISTANCE_MIN = 32;
    public static final int RENDER_DISTANCE_MAX = 65536;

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
                if (parsed == null) {
                    parsed = new ModConfig(); // empty file
                }
                sanitize(parsed);
                config = parsed;
                LOGGER.info("Loaded config from {}", configPath);
            } else {
                if (configPath != null) {
                    save();
                }
                LOGGER.info("Created default config at {}", configPath);
            }
        } catch (Exception e) {
            // a typo made while hand-editing must not throw away the running
            // settings (at startup these are still the defaults)
            LOGGER.error("Failed to read config {}, keeping the current settings", configPath, e);
        }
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

    private static void sanitize(ModConfig cfg) {
        if (cfg.weather == null) cfg.weather = new ModConfig.Weather();
        if (cfg.clouds == null) cfg.clouds = new ModConfig.Clouds();
        ModConfig.Clouds clouds = cfg.clouds;
        int rd = clouds.renderDistance;
        clouds.renderDistance = Math.clamp(rd, RENDER_DISTANCE_MIN, RENDER_DISTANCE_MAX);
        if (clouds.renderDistance != rd) {
            LOGGER.warn("clouds.renderDistance {} is out of range ({}..{}) and was clamped",
                    rd, RENDER_DISTANCE_MIN, RENDER_DISTANCE_MAX);
        }
        clouds.coverage = (float) clamp(clouds.coverage, 0.0, 1.0);
        clouds.density = (float) clamp(clouds.density, 0.0, 1.0);
        clouds.overcastCoverage = (float) clamp(clouds.overcastCoverage, 0.0, 1.0);
        clouds.overcastVariation = (float) clamp(clouds.overcastVariation, 0.0, 1.0);
        clouds.height = clamp(clouds.height, HEIGHT_MIN, HEIGHT_MAX);
        clouds.thickness = clamp(clouds.thickness, THICKNESS_MIN, THICKNESS_MAX);
        clouds.towerHeight = clamp(clouds.towerHeight, TOWER_MIN, TOWER_MAX);
        clouds.volumetricDensity = clamp(clouds.volumetricDensity, 0.1, 4.0);
        if (cfg.weather.clearGradientBlocks < 0) cfg.weather.clearGradientBlocks = 0;
        if (clouds.style == null) clouds.style = ModConfig.Style.VOXEL;
        if (clouds.quality == null) clouds.quality = ModConfig.Quality.MEDIUM;
    }

    private static double clamp(double v, double min, double max) {
        return Double.isNaN(v) ? min : Math.clamp(v, min, max);
    }
}
