#version 330
#extension GL_ARB_separate_shader_objects : require

// Built-in pipelines are compiled during startup before shader imports are available.
layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    mat4 TextureMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
};

layout(location = 0) in vec3 Minimum;
layout(location = 1) in vec3 Maximum;
layout(location = 2) in vec4 Color;

layout(location = 0) out vec4 tint;

void main() {
    bool across = (gl_VertexIndex & 1) != 0;
    bool up = gl_VertexIndex >= 2;
    bool horizontal = Minimum.y == Maximum.y;
    vec3 position = vec3(across ? Maximum.x : Minimum.x, up ? Maximum.y : Minimum.y,
        (horizontal ? up : across) ? Maximum.z : Minimum.z);
    gl_Position = ModelViewMat * vec4(position, 1.0);
    tint = Color;
}
