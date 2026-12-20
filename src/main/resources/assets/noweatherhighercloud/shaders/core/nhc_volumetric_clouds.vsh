#version 330

out vec2 vNdc;

void main() {
    // fullscreen triangle: vertices (0,0), (2,0), (0,2) in a 0..2 space
    vec2 pos = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    vNdc = pos * 2.0 - 1.0;
    // pin the quad to the far plane (window depth 1.0): the pass runs with a
    // LEQUAL hardware depth test against the scene depth, so raymarched
    // clouds are hidden behind terrain and entities automatically and never
    // hide anything themselves
    gl_Position = vec4(vNdc, 1.0, 1.0);
}
