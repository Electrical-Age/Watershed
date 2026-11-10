#version 330
#extension GL_ARB_separate_shader_objects : require

// Watershed's cloud puffs: textured, tinted, no fog (they show past the view distance). With Fabulous graphics the
// translucent pass is order-independent (OIT): the same shader runs its depth-bounds, transmittance and accumulate
// stages, as vanilla's beacon beam does (nero 2026-11-10: Fabulous crashed on a render type without OIT pipelines).
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:oit.glsl>

uniform sampler2D Sampler0;

layout(location = 0) in vec2 texCoord0;
layout(location = 1) in vec4 vertexColor;

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#endif

void main() {
    vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
    if (color.a == 0.0) {
        discard;
    }
    #ifdef OIT_ALPHA_ONLY
    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
    #else
    #ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
    #endif
    fragColor = color;
    #endif
}
