#version 330

layout(std140) uniform CloudInfo {
    vec4 CloudColor;
    vec3 CloudOffset;
    vec3 CellSize;
    vec4 Params;   // x = box thickness (blocks), y = fade end distance, z = seed, w = max tower height (blocks)
    vec4 Weather;  // x = overcast factor (0 = clear, 1 = fully overcast)
    vec4 DhInfo;   // x = framebuffer width, y = framebuffer height, z = LoD depth available (1) or not (0), w = LoD depth is reverse-Z (1) or forward-Z (0)
    mat4 WorldProj; // the world projection the depth attachment was written with
};

// the main depth buffer (terrain, entities). hardware depth testing is OFF
// for this pass because the pass draws with an extended-far-plane projection
// whose window depths are not comparable with the buffer's, so the shader
// compares depths manually instead.
uniform sampler2D SceneDepth;
// Distant Horizons' LoD depth texture. the OpenGL engine's buffer is
// REVERSE_Z (empty = 0.0, near = 1.0) unless an Iris shaderpack forces
// FORWARD_Z - the opposite of the main depth buffer - so DhInfo.w carries
// the 1.0 - x conversion factor. when DH is absent the renderer binds a
// dummy view and sets DhInfo.z = 0, so the sampler is never read.
uniform sampler2D DhDepth;

in vec4 vertexColor;
in vec3 vViewPos;

out vec4 fragColor;

void main() {
    vec2 screenUv = gl_FragCoord.xy / DhInfo.xy;
    // window depth of this fragment in the WORLD projection's space, i.e.
    // directly comparable with both depth buffers. the pass draws with an
    // extended-far projection (the world far plane is clamped by the
    // render-distance/LoD setup), so gl_FragCoord.z lives in a different
    // depth space - re-project the view-space position (vViewPos: pos is
    // camera-relative and ModelViewMat is the rotation-only position matrix)
    // with the world projection instead. fragments beyond the world far
    // plane come out with cloudZ > 1 and only survive against empty depth.
    vec4 clip = WorldProj * vec4(vViewPos, 1.0);
    float cloudZ = clip.z / clip.w * 0.5 + 0.5;
    // DH composites LoD terrain into the color buffer with depth test NONE
    // and depth write OFF, so the main depth buffer never contains LoD depth
    // and the hardware depth test cannot see LoD mountains. compare against
    // DH's own LoD depth (converted to the main buffer's forward-Z convention
    // via DhInfo.w) and discard fragments that sit behind the LoD surface.
    // the cloudZ <= 1.0 guard matters for the extended-far fragments: beyond
    // the world far plane the LoD depth reads empty (converted 1.0), and DH
    // draws its LoD with the same world projection, so nothing can occlude
    // there anyway - without the guard those fragments would be discarded as
    // if the empty LoD depth were geometry sitting at the far plane.
    if (DhInfo.z > 0.5 && cloudZ <= 1.0) {
        float lodDepth = texture(DhDepth, screenUv).r;
        lodDepth = mix(lodDepth, 1.0 - lodDepth, DhInfo.w);
        if (lodDepth < cloudZ) {
            discard;
        }
    }
    // manual main-depth occlusion (hardware depth testing is off for this
    // pass): SceneDepth holds forward-Z window depths in the same space as
    // cloudZ. 1.0 = nothing drawn = no occlusion.
    float sceneDepth = texture(SceneDepth, screenUv).r;
    if (sceneDepth < 1.0 && cloudZ > sceneDepth) {
        discard;
    }
    fragColor = vertexColor;
}
