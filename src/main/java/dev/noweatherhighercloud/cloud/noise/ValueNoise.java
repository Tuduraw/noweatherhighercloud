package dev.noweatherhighercloud.cloud.noise;

/**
 * small, fast, seedable 2D value-noise utility used for procedural cloud
 * shapes. pure java, no minecraft dependencies.
 */
public final class ValueNoise {
    private final long seed;

    public ValueNoise(long seed) {
        this.seed = seed;
    }

    /** 32-bit integer hash (murmur3 finalizer), returns [0,1) */
    private float hash2(int x, int z) {
        int h = x * 0x27d4eb2d ^ z * 0x165667b1 ^ (int) seed ^ (int) (seed >>> 32);
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        h *= 0x846ca68b;
        h ^= h >>> 16;
        return (h & 0xffffff) / (float) 0x1000000;
    }

    private static float smooth(float t) {
        // quintic fade: 6t^5 - 15t^3 + 10t^7
        return t * t * t * (t * (t * 6 - 15) + 10);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    /** 2D value noise in [0,1] */
    public float noise2(float x, float z) {
        int x0 = (int) Math.floor(x);
        int z0 = (int) Math.floor(z);
        float fx = smooth(x - x0);
        float fz = smooth(z - z0);

        float v00 = hash2(x0, z0);
        float v10 = hash2(x0 + 1, z0);
        float v01 = hash2(x0, z0 + 1);
        float v11 = hash2(x0 + 1, z0 + 1);

        float ix0 = lerp(v00, v10, fx);
        float ix1 = lerp(v01, v11, fx);
        return lerp(ix0, ix1, fz);
    }

    /** 2D fractal brownian motion in [0,1] */
    public float fbm2(float x, float z, int octaves, float lacunarity, float gain) {
        float sum = 0;
        float amp = 1;
        float norm = 0;
        float fx = x;
        float fz = z;
        for (int i = 0; i < octaves; i++) {
            sum += noise2(fx, fz) * amp;
            norm += amp;
            amp *= gain;
            fx *= lacunarity;
            fz *= lacunarity;
        }
        return sum / norm;
    }
}
