#version 330
#extension GL_ARB_separate_shader_objects : require

layout(location = 0) in vec2 linePosition;
layout(location = 1) flat in vec4 extent;
layout(location = 2) flat in vec4 tint;
layout(location = 0) out vec4 fragColor;

void main() {
    float along = clamp(linePosition.x, 0.0, extent.x);
    vec2 offset = vec2(linePosition.x - along, linePosition.y);
    if (dot(offset, offset) > extent.y * extent.y) {
        discard;
    }
    float alpha = 1.0;
    if (extent.w > extent.z) {
        float phase = mix(extent.z, extent.w, along / max(extent.x, 0.0001));
        float dashEdge = abs(mod(phase + 4.0, 8.0) - 4.0) - 2.55;
        alpha *= 1.0 - smoothstep(-0.40, 0.40, dashEdge);
    }
    if (alpha <= 0.004) {
        discard;
    }
    fragColor = vec4(tint.rgb, tint.a * alpha);
}

