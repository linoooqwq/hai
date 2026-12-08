#version 450
// DrawTexture (gfx_vk_exec_draws.inc draw_tex): one triangle over the whole pass, cut to the draw's rectangle by the scissor; the fragment shader maps framebuffer pixels to source texels
void main() {
    vec2 p = vec2(gl_VertexIndex & 1, gl_VertexIndex >> 1) * 4.0 - 1.0;
    gl_Position = vec4(p, 0.0, 1.0);
}
