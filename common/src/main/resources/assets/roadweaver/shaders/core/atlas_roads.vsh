#version 330
#extension GL_ARB_separate_shader_objects : require

layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    mat4 TextureMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
};

layout(std140) uniform AtlasViewport {
    vec2 HalfSize;
    float MapScale;
    float Overhead;
};

layout(location = 0) in vec3 Start;
layout(location = 1) in vec3 End;
layout(location = 2) in vec3 Stroke;
layout(location = 3) in vec4 Color;

layout(location = 0) out vec2 linePosition;
layout(location = 1) flat out vec4 extent;
layout(location = 2) flat out vec4 tint;

void main() {
    vec4 start = ModelViewMat * vec4(Start, 1.0);
    vec4 end = ModelViewMat * vec4(End, 1.0);
    vec2 delta = (end.xy - start.xy) * HalfSize;
    float run = length(delta);
    vec2 forward = run > 0.0001 ? delta / run : vec2(1.0, 0.0);
    vec2 normal = vec2(-forward.y, forward.x);
    float halfWidth = 0.5 * clamp(abs(Stroke.x) * MapScale * 0.36, 1.5, 5.0);
    float padding = halfWidth + 1.0;
    bool last = gl_VertexIndex >= 2;
    float along = last ? padding : -padding;
    float across = gl_VertexIndex % 2 == 0 ? -padding : padding;
    vec2 pixelOffset = forward * along + normal * across;
    vec4 endpoint = last ? end : start;
    float t = run > 0.0001 ? ((last ? run : 0.0) + along) / run : 0.0;
    float slopeDepth = mix(start.z, end.z, t);
    float depth = Stroke.x < 0.0 || Overhead > 0.5
        ? 0.01 : slopeDepth - 0.000008;
    gl_Position = vec4(endpoint.xy + pixelOffset / HalfSize, depth, 1.0);
    linePosition = vec2((last ? run : 0.0) + along, across);
    float dashScale = Stroke.x < 0.0 ? max(0.17, MapScale * 0.72) : 0.0;
    extent = vec4(run, halfWidth, Stroke.yz * dashScale);
    tint = Color;
}
