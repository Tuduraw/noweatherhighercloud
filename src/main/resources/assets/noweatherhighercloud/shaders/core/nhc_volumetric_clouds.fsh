#version 330

in vec2 vNdc;

layout(std140) uniform CloudParams {
    mat4 InvProj;  // inverse of the world projection (view bobbing / hurt tilt /
                   // nausea baked in); camera-independent, entries stay O(1/near)
    mat4 RotT;     // transpose of the rotation-only position matrix:
                   // world dir = mat3(RotT) * view dir
    vec4 CamPos;   // xyz = camera position, w = overcast factor (0 = clear, 1 = fully overcast)
    vec4 CloudA;   // x = height, y = thickness, z = coverage, w = density
    vec4 Misc;     // x = march steps, y = noise frequency, z = volumetric density multiplier, w = max distance
    vec4 LodDepth; // Distant Horizons LoD depth: x = scale, y = bias, z = near, w = far; z = 0: not available
    vec2 NoiseOffset; // noise-space xz offset: wind drift + seed
};

// main depth buffer (terrain, entities); not attached to this pass
uniform sampler2D SceneDepth;
// Distant Horizons' LoD depth texture; only read when LodDepth.z > 0
// (otherwise the main depth is bound as a dummy)
uniform sampler2D DhDepth;

out vec4 fragColor;

const vec3 SUN_COLOR = vec3(1.0, 0.98, 0.92);
const vec3 SHADOW_COLOR = vec3(0.55, 0.62, 0.75);
const vec3 SUN_DIR = normalize(vec3(0.45, 0.75, 0.3));

float hash13(vec3 p) {
    p = fract(p * 0.3183099 + vec3(0.1, 0.2, 0.3));
    p *= 17.0;
    return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
}

float noise3(vec3 x) {
    vec3 i = floor(x);
    vec3 f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    return mix(
        mix(mix(hash13(i + vec3(0.0, 0.0, 0.0)), hash13(i + vec3(1.0, 0.0, 0.0)), f.x),
            mix(hash13(i + vec3(0.0, 1.0, 0.0)), hash13(i + vec3(1.0, 1.0, 0.0)), f.x), f.y),
        mix(mix(hash13(i + vec3(0.0, 0.0, 1.0)), hash13(i + vec3(1.0, 0.0, 1.0)), f.x),
            mix(hash13(i + vec3(0.0, 1.0, 1.0)), hash13(i + vec3(1.0, 1.0, 1.0)), f.x), f.y),
        f.z);
}

// 4-octave fbm normalized to [0,1] (amp sum = 0.9375), so the mean is 0.5
// like the VOXEL renderer's fbm2 - identical coverage values then mean
// identical horizontal cloud amounts in both styles. returns 0 as soon as the
// remaining octaves can no longer lift the result above minValue: most march
// samples hit empty sky and stop after one or two octaves.
float fbm(vec3 p, float minValue) {
    float sum = 0.0;
    float amp = 0.5;
    float remaining = 0.9375;
    for (int i = 0; i < 4; i++) {
        sum += noise3(p) * amp;
        remaining -= amp;
        if (sum + remaining <= minValue * 0.9375) {
            return 0.0;
        }
        p *= 2.03;
        amp *= 0.5;
    }
    return sum / 0.9375;
}

float cloudDensity(vec3 p) {
    float h = (p.y - CloudA.x) / CloudA.y;
    if (h <= 0.0 || h >= 1.0) {
        return 0.0;
    }
    vec3 q = p * Misc.y;
    q.xz += NoiseOffset;
    // one global coverage (CloudA.z, already blended with the local biome
    // weather factor on the CPU - see WeatherControl.effectiveCoverage)
    float cover = 1.0 - CloudA.z;
    float base = fbm(q, cover);
    // puffy vertical profile: soft at the bottom, fading out near the top of
    // the slab (wide fade so the clouds use most of the configured thickness,
    // like the VOXEL boxes do)
    float profile = smoothstep(0.0, 0.25, h) * (1.0 - smoothstep(0.7, 1.0, h));
    return max((base - cover) * profile, 0.0) * (1.0 + CloudA.w * 4.0);
}

// view distance (along the camera's forward axis) stored in DH's depth buffer,
// or a huge value where DH drew nothing. scale/bias normalize DH's current
// depth direction to e = 0 (far plane, empty) .. 1 (near plane); empty texels
// come out as exactly 0 or below. working with e instead of 1 - e keeps full
// float precision for distant terrain.
float lodViewDist(vec2 uv) {
    float e = texture(DhDepth, uv).r * LodDepth.x + LodDepth.y;
    if (e <= 0.0) {
        return 1.0e9;
    }
    return LodDepth.z * LodDepth.w / (LodDepth.w * e + LodDepth.z * (1.0 - e));
}

float marchOpticalDepth(vec3 ro, vec3 rd, float maxT) {
    float sum = 0.0;
    float stepLen = maxT / 4.0;
    float t = stepLen * 0.5;
    for (int i = 0; i < 4; i++) {
        sum += cloudDensity(ro + rd * t) * stepLen;
        t += stepLen;
    }
    return sum;
}

void main() {
    vec3 ro = CamPos.xyz;
    // view-space ray through this pixel. unprojecting any depth gives a point
    // on it; its xyz before the homogeneous divide is the ray scaled to one
    // block of view distance. the world direction only needs the rotation, so
    // it is independent of the camera position and the clouds stay
    // world-anchored like the VOXEL style (a combined inverse view-projection
    // loses that to float32 rounding at large coordinates).
    vec3 viewRay = (InvProj * vec4(vNdc, 1.0, 1.0)).xyz;
    vec3 rd = mat3(RotT) * normalize(viewRay);

    // march only up to the first solid surface. the terrain may well lie BEHIND
    // the clouds (looking down from above, or at a far mountain through them),
    // so a plain depth test cannot do this: it would drop the whole pixel.
    vec2 screenUv = vNdc * 0.5 + 0.5;
    float sceneDist = Misc.w;
    float depth = texture(SceneDepth, screenUv).r;
    if (depth < 1.0) {
        vec4 surface = InvProj * vec4(vNdc, depth * 2.0 - 1.0, 1.0);
        sceneDist = min(sceneDist, length(surface.xyz) / max(surface.w, 1.0e-7));
    }
    // DH never writes its LoD terrain to the main depth buffer. its view
    // distance is measured along the forward axis; length(viewRay) converts
    // that to a distance along this pixel's ray.
    if (LodDepth.z > 0.0) {
        sceneDist = min(sceneDist, lodViewDist(screenUv) * length(viewRay));
    }

    // ray/slab intersection with [height, height + thickness]
    float tNear = 0.0;
    float tFar = sceneDist;
    if (abs(rd.y) > 0.0001) {
        float t0 = (CloudA.x - ro.y) / rd.y;
        float t1 = (CloudA.x + CloudA.y - ro.y) / rd.y;
        tNear = max(tNear, min(t0, t1));
        tFar = min(tFar, max(t0, t1));
    } else if (ro.y < CloudA.x || ro.y > CloudA.x + CloudA.y) {
        fragColor = vec4(0.0);
        return;
    }
    if (tFar <= tNear) {
        fragColor = vec4(0.0);
        return;
    }

    // adaptive step count: the per-quality base step count (Misc.x) is calibrated
    // for ~512 blocks of march; longer rays (large renderDistance settings, or
    // looking at the sky with a long draw distance) scale the step count up so
    // the noise field stays properly sampled instead of turning into stretched,
    // crawling blobs while the camera moves. capped by the 256-iteration loop
    // below; pixels stopped early by terrain depth keep the cheap base count.
    int baseSteps = int(Misc.x);
    float marchLen = max(tFar - tNear, 1.0);
    int steps = int(clamp(float(baseSteps) * clamp(marchLen / 512.0, 1.0, 8.0), float(baseSteps), 256.0));
    float stepLen = marchLen / float(steps);
    // per-pixel dither to break up marching banding
    float jitter = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
    float t = tNear + stepLen * jitter;

    // overcast weather mutes the sun and deepens the shadow side, so stormy
    // volumetric clouds lose the strong clear-sky white as well (CamPos.w
    // already carries the local biome weather factor, see WeatherControl)
    vec3 sunCol = mix(SUN_COLOR, vec3(0.66, 0.70, 0.78), CamPos.w);
    vec3 shadowCol = mix(SHADOW_COLOR, vec3(0.30, 0.35, 0.46), CamPos.w);
    vec3 acc = vec3(0.0);
    float alpha = 0.0;

    for (int i = 0; i < 256; i++) {
        if (i >= steps || alpha >= 0.995 || t > tFar) {
            break;
        }
        vec3 p = ro + rd * t;
        float d = cloudDensity(p);
        if (d > 0.01) {
            float opticalDepth = marchOpticalDepth(p + SUN_DIR * 4.0, SUN_DIR, 48.0);
            float light = exp(-opticalDepth * 0.08);
            vec3 c = mix(shadowCol, sunCol, light);
            float a = 1.0 - exp(-d * stepLen * 0.10 * Misc.z);
            acc += c * a * (1.0 - alpha);
            alpha += a * (1.0 - alpha);
        }
        t += stepLen;
    }

    fragColor = vec4(acc, alpha);
}
