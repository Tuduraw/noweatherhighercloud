package dev.noweatherhighercloud.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * holds all user-configurable settings for the mod.
 * serialized to config/noweatherhighercloud.json
 */
public class ModConfig {
    public static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .create();

    public Weather weather = new Weather();
    public Clouds clouds = new Clouds();

    public static class Weather {
        /** master toggle for the "clear sky above altitude" behavior */
        public boolean enabled = true;

        /** Y coordinate above which rain/snow rendering is disabled (always clear) */
        public double clearAboveY = 250.0;

        /** width of the smooth transition (in blocks) below clearAboveY; 0 = hard cutoff */
        public double clearGradientBlocks = 6.0;

        /** also suppress lightning bolt rendering above clearAboveY */
        public boolean hideLightningAbove = true;
    }

    public static class Clouds {
        /** master toggle for the custom cloud rendering */
        public boolean enabled = true;

        /** which rendering technique to use */
        public Style style = Style.VOXEL;

        /** base (bottom) altitude of the cloud layer */
        public double height = 244.0;

        /** vertical thickness of the cloud layer */
        public double thickness = 40.0;

        /**
         * When true, this mod cancels the vanilla cloud layer so that only the custom clouds are drawn.
         *
         * When false (default), this mod does NOT touch vanilla cloud rendering at all. This is the
         * conflict-safe default: cloud rendering is a common target of rendering mods (Sodium, etc.),
         * and a mixin that cancels vanilla clouds can clash with them. If you leave this false and still
         * want the vanilla clouds gone, hide them individually via the vanilla video setting
         * (Options > Video Settings > Clouds > OFF) or via your rendering mod's own cloud settings.
         *
         * Note: the custom clouds below are drawn in an independent pass controlled only by
         * {@code clouds.enabled}; they are unaffected by this option and by the vanilla Clouds setting.
         */
        public boolean hideVanillaClouds = false;

        /** cloud amount, 0..1 (higher = more coverage) */
        public float coverage = 0.5f;

        /** cloud density / hardness, 0..1 (higher = denser, sharper edges) */
        public float density = 0.6f;

        /**
         * when true, cloud coverage automatically grows toward overcastCoverage
         * while it rains or storms in the world, and stays at the configured
         * coverage when the sky is clear.
         */
        public boolean weatherReactive = true;

        /**
         * when true (and {@code weatherReactive} is true), the overcast look
         * follows the biome weather around the camera with smooth spatial
         * transitions: the whole sky still changes as ONE state (no holes
         * over small dry biomes), but the biome precipitation fraction is
         * sampled over rings within ~128 blocks around the camera (full
         * border transition ~256 blocks of travel), with a deadzone that
         * keeps scattered rivers inside dry terrain fully clear. when false,
         * a single binary factor from the biome directly under the camera is
         * used (the original behavior). only meaningful while
         * {@code weatherReactive} is true (with it false the overcast
         * factor is always 0).
         */
        public boolean biomeWeather = true;

        /** coverage approached at full overcast (used when weatherReactive is true) */
        public float overcastCoverage = 0.95f;

        /**
         * how uneven the overcast deck becomes while weatherReactive pushes the
         * coverage up (0..1). higher values carve patches and gaps into the
         * otherwise near-full sky so storms do not look like one flat ceiling.
         */
        public float overcastVariation = 0.5f;

        /**
         * maximum extra height (in blocks) of cumulonimbus-like towers rising
         * above the cloud layer (VOXEL style). 0 disables towers. towers appear
         * in clusters and become more common while it storms.
         */
        public double towerHeight = 72.0;

        /**
         * while the camera is inside the volume of a custom cloud (shaped by
         * the actual cloud geometry, including cumulonimbus towers - not just
         * the altitude band), precipitation is rendered as snow regardless of
         * the world's weather: the inside of the cloud always looks snowy.
         * works above the "clear above" altitude and even in otherwise
         * precipitation-free biomes (deserts etc.). only active while
         * {@code clouds.enabled} is true.
         */
        public boolean snowInside = true;

        /** render distance in blocks around the camera */
        public int renderDistance = 256;

        /** wind drift speed; 0 = static clouds */
        public double windSpeed = 0.3;

        /** raymarch quality, mainly affects the VOLUMETRIC style */
        public Quality quality = Quality.MEDIUM;

        /** noise seed; 0 = built-in default (the world seed is not known client-side) */
        public long seed = 0;

        /**
         * when true (default) and Distant Horizons is installed, clouds are
         * also occluded by LoD terrain: DH composites LoD into the color
         * buffer without writing the main depth buffer, so this mod reads
         * DH's own LoD depth texture (via reflection, no hard dependency)
         * and depth-compares against it. disable if a future DH version
         * changes its internals and clouds ever misbehave at long distance.
         */
        public boolean lodOcclusion = true;

        /**
         * density/opacity multiplier for the VOLUMETRIC style only
         * (0.1..4.0, 1.0 = neutral). the soft volumetric look reads lighter
         * than the solid VOXEL boxes at identical coverage/density values;
         * raise this (or lower density/coverage) to bring the two styles
         * closer together, lower it for thinner wispy clouds.
         */
        public double volumetricDensity = 1.0;
    }

    public enum Style {
        /** blocky, low-cost "3D-ified vanilla" clouds */
        VOXEL,
        /** screen-space raymarched volumetric clouds (higher cost, higher fidelity) */
        VOLUMETRIC
    }

    public enum Quality {
        LOW,
        MEDIUM,
        HIGH
    }
}