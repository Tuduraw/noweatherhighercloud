#version 330

in vec2 vNdc;

layout(std140) uniform CloudParams {
    mat4 InvProj;  // inverse of the world projection (view bobbing / hurt tilt /
                   // nausea baked in); camera-independent, entries stay O(1/near)
    mat4 RotT;     // transpose of the rotation-only position matrix:
                   // world dir = mat3(RotT) * view dir (GLSL has no mat4*vec3)
    vec3 CamPos;
    vec4 CloudA; // x = height, y = thickness, z = coverage, w = density
    vec4 CloudB; // x = time, yzw = sun direction
    vec4 Misc;   // x = march steps, y = noise frequency, z = volumetric density multiplier, w = max distance
    vec4 Weather; // x = overcast factor (0 = clear, 1 = fully overcast)
    vec4 DhInfo;  // x = framebuffer width, y = framebuffer height,
                  // z = LoD depth available (1) or not (0),
                  // w = LoD depth is reverse-Z (1) or forward-Z (0)
    vec4 Occlusion; // x = world near, y = world far, z = LoD near, w = LoD far (-1 = unknown)
};

// Distant Horizons LoD depth. the OpenGL engine's buffer is REVERSE_Z (empty
// = 0.0, near = 1.0) unless an Iris shaderpack forces FORWARD_Z - the opposite
// of the main depth buffer - so DhInfo.w carries the 1.0 - x conversion factor
// applied before the min() below. the sampler is only read when DhInfo.z = 1
// (DH present); otherwise the renderer binds the main depth view as a dummy
// that is never sampled.
uniform sampler2D DhDepth;

out vec4 fragColor;

const vec3 SUN_COLOR = vec3(1.0, 0.98, 0.92);
const vec3 SHADOW_COLOR = vec3(0.55, 0.62, 0.75);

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

float fbm(vec3 p) {
    float sum = 0.0;
    float amp = 0.5;
    for (int i = 0; i < 4; i++) {
        sum += noise3(p) * amp;
        p *= 2.03;
        amp *= 0.5;
    }
    // normalize to [0,1] (amp sum = 0.9375) so the mean is 0.5, matching the
    // VOXEL renderer's normalized fbm2 - identical coverage values then mean
    // identical horizontal cloud amounts in both styles
    return sum / 0.9375;
}

// view-space position of a window-depth sample (clip = ndc, depth*2-1, 1).
// keeping this camera-independent (InvProj only) is what makes the
// reconstruction numerically exact at any world coordinate: the old combined
// InvViewProj = (P * R * T(-cam))^-1 carried entries of ~|cam| * 10 whose
// float32 rounding cancelled catastrophically against p.w ~ 1/far at the far
// plane, making the reconstructed ray drift with the camera position. here
// every entry stays O(1/near) ~ 10, and the residual w-cancellation only
// rescales the vector radially - which normalize() removes exactly.
vec3 viewFromDepth(vec2 ndc, float depth) {
    vec4 p = InvProj * vec4(ndc, depth * 2.0 - 1.0, 1.0);
    return p.xyz / p.w;
}

float cloudDensity(vec3 p) {
    float h = (p.y - CloudA.x) / CloudA.y;
    if (h < 0.0 || h > 1.0) {
        return 0.0;
    }
    vec3 q = p * Misc.y;
    // wind drift, matching the VOXEL renderer's world-space drift rates exactly
    // (it translates its noise field at 1.0x windOffset in x and 0.35x in z):
    // at noise frequency 1/200 these q-space rates work out to the same
    // 1.0x / 0.35x blocks-per-windOffset, so switching styles keeps the clouds
    // moving at the same speed over the same world positions
    q.x += CloudB.x * 0.005;
    q.z += CloudB.x * 0.00175;
    float base = fbm(q);
    // puffy vertical profile: soft at the bottom, fading out near the top of
    // the slab (wide fade so the clouds use most of the configured thickness,
    // like the VOXEL boxes do)
    float profile = smoothstep(0.0, 0.25, h) * (1.0 - smoothstep(0.7, 1.0, h));
    // one global coverage (CloudA.z, already blended with the local biome
    // weather factor on the CPU - see WeatherControl.effectiveCoverage)
    float cover = 1.0 - CloudA.z;
    float d = (base - cover) * profile;
    return max(d, 0.0) * (1.0 + CloudA.w * 4.0);
}

// exact inverse of the standard perspective projection's window-depth
// mapping: a forward-Z projection with near n and far f turns a view
// distance Z into window depth d, and back again Z(d) = n*f / (f - d*(f-n)).
// the mapping is PROJECTIVE, not linear - a naive n + d*(f-n) is off by
// hundreds of blocks mid-range and misorders clouds against the depth
// buffers (the reported straight-line split through the cloud deck).
// d beyond the far plane degenerates the denominator -> treat as infinitely
// far so occlusion never kicks in for those fragments.
float toViewDist(float d, float n, float f) {
    float denom = f - d * (f - n);
    if (denom <= 1.0e-6) {
        return 1.0e9;
    }
    return n * f / denom;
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
    vec3 ro = CamPos;
    // ray direction: rotate the unit view-space direction into world space with
    // R^T (exact, orthonormal, and free of any camera translation - the ray
    // starts at the camera, so the translation cancels analytically). the
    // far-plane unprojection's homogeneous-w cancellation only rescales the
    // vector radially in float32; normalize() removes that error completely,
    // so the direction is camera-position independent and the clouds stay
    // world-anchored like the VOXEL style.
    vec3 rd = mat3(RotT) * normalize(viewFromDepth(vNdc, 1.0));

    // occlusion against Distant Horizons LoD terrain only. terrain and
    // entities are handled by the hardware depth test now (the fullscreen
    // quad sits exactly at the extended far plane and the whole frame
    // shares one projection), but DH composites LoD terrain into the color
    // buffer without ever touching the main depth buffer, so its depth must
    // still be sampled manually. the LoD buffer lives in DH's projection
    // space (clip planes = DH's own near/far), so its raw window depth is
    // converted to a physical view distance with DH's pair (Occlusion.z/.w,
    // via the projective inverse toViewDist) before the min(). the DhDepth
    // fetch is skipped when DH is absent or its planes are unknown (the
    // renderer then binds the main depth as a dummy and sets DhInfo.z = 0).
    vec2 screenUv = vNdc * 0.5 + 0.5;
    float sceneDist = Misc.w;
    if (DhInfo.z > 0.5 && Occlusion.z > 0.0) {
        float lodWin = texture(DhDepth, screenUv).r;
        lodWin = mix(lodWin, 1.0 - lodWin, DhInfo.w);
        // ~1.0 = empty (nothing rendered in that pixel): no occluder
        if (lodWin < 0.9995) {
            sceneDist = min(sceneDist, toViewDist(lodWin, Occlusion.z, Occlusion.w));
        }
    }

    // ray/slab intersection with [height, height + thickness]
    float tNear = 0.0;
    float tFar = min(Misc.w, sceneDist);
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

    vec3 sunDir = normalize(CloudB.yzw);
    // overcast weather mutes the sun and deepens the shadow side, so stormy
    // volumetric clouds lose the strong clear-sky white as well (Weather.x
    // already carries the local biome weather factor, see WeatherControl)
    vec3 sunCol = mix(SUN_COLOR, vec3(0.66, 0.70, 0.78), Weather.x);
    vec3 shadowCol = mix(SHADOW_COLOR, vec3(0.30, 0.35, 0.46), Weather.x);
    vec3 acc = vec3(0.0);
    float alpha = 0.0;

    for (int i = 0; i < 256; i++) {
        if (i >= steps || alpha >= 0.995 || t > tFar) {
            break;
        }
        vec3 p = ro + rd * t;
        float d = cloudDensity(p);
        if (d > 0.01) {
            float opticalDepth = marchOpticalDepth(p + sunDir * 4.0, sunDir, 48.0);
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
