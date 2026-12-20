#version 330

layout(std140) uniform CloudInfo {
    vec4 CloudColor;
    vec3 CloudOffset;
    vec3 CellSize;
    vec4 Params;   // x = box thickness (blocks), y = fade end distance, w = max tower height (blocks)
    vec4 Weather;  // x = overcast factor (0 = clear, 1 = fully overcast)
    vec4 DhInfo;   // x = framebuffer width, y = framebuffer height, z = LoD depth available (1) or not (0), w = LoD depth is reverse-Z (1) or forward-Z (0)
    vec4 Occlusion; // x = world near, y = world far, z = LoD near, w = LoD far (-1 = unknown)
};

// Distant Horizons' LoD depth texture. the OpenGL engine's buffer is
// REVERSE_Z (empty = 0.0, near = 1.0) unless an Iris shaderpack forces
// FORWARD_Z - the opposite of the main depth buffer - so DhInfo.w carries
// the 1.0 - x conversion factor. when DH is absent the renderer binds a
// dummy view and sets DhInfo.z = 0, so the sampler is never read.
uniform sampler2D DhDepth;

in vec4 vertexColor;

out vec4 fragColor;

// exact inverse of the standard perspective projection's window-depth
// mapping: a forward-Z projection with near n and far f turns a view
// distance Z into window depth d, and back again Z(d) = n*f / (f - d*(f-n)).
// the mapping is PROJECTIVE, not linear - a naive n + d*(f-n) is off by
// hundreds of blocks mid-range (e.g. ~1024 instead of ~1 at d = 0.5 for
// n = 0.5, f = 2048) and misorders clouds against the depth buffers.
// d beyond the far plane degenerates the denominator -> treat as infinitely
// far so those fragments only survive against empty depth.
float toViewDist(float d, float n, float f) {
    float denom = f - d * (f - n);
    if (denom <= 1.0e-6) {
        return 1.0e9;
    }
    return n * f / denom;
}

void main() {
    vec2 screenUv = gl_FragCoord.xy / DhInfo.xy;
    // window depth of this fragment in the WORLD projection's space: the
    // pass draws with the same (far-plane-extended) world projection the
    // scene was drawn with, so gl_FragCoord.z IS that depth - terrain and
    // entities already occlude the clouds through the hardware depth test;
    // only DH's LoD depth needs the manual test below (DH composites LoD
    // terrain without ever touching the main depth buffer). beyond the world
    // far plane the fragment never reaches this shader at all (clipped), and
    // there LoD terrain can still occlude - handled by the LoD test's own
    // distance comparison.
    float cloudZ = gl_FragCoord.z;
    // Occlusion.x <= 0: the world projection could not be parsed into a
    // near/far pair (a mod handed us a non-perspective matrix), so the
    // distance conversion below is impossible - skip the LoD test and keep
    // the (hardware) scene occlusion instead of comparing unknown spaces.
    if (Occlusion.x > 0.0) {
        // physical view distance of this fragment: convert the world
        // projection's forward-Z window depth back to view distance with
        // that projection's own near/far (projective inverse, see
        // toViewDist)
        float cloudDist = toViewDist(cloudZ, Occlusion.x, Occlusion.y);
        // DH composites LoD terrain into the color buffer with depth test
        // NONE and depth write OFF, so the main depth buffer never contains
        // LoD depth and the hardware depth test cannot see LoD mountains.
        // DH's own depth buffer, however, was written with DH's projection:
        // a copy of the world projection with the clip planes rewritten to
        // DH's near/far (DH's far = its LoD radius, typically several times
        // the world far), so its raw window depths are NOT comparable with
        // cloudZ - comparing them directly discards clouds that are actually
        // in front of the LoD surface (the reported straight-line split
        // through the cloud deck). convert both sides to physical view
        // distances with their own near/far pairs first (projective inverse,
        // see toViewDist); that comparison is projection-space independent
        // and also works beyond the world far plane, where LoD terrain can
        // still exist.
        if (DhInfo.z > 0.5 && Occlusion.z > 0.0) {
            float lodWin = texture(DhDepth, screenUv).r;
            lodWin = mix(lodWin, 1.0 - lodWin, DhInfo.w);
            // ~1.0 = empty (nothing rendered in that pixel): no occluder
            if (lodWin < 0.9995) {
                float lodDist = toViewDist(lodWin, Occlusion.z, Occlusion.w);
                if (lodDist < cloudDist) {
                    discard;
                }
            }
        }
    }
    fragColor = vertexColor;
}
