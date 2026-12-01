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
layout(location = 3) in uint FaceData;

layout(location = 0) out vec4 tint;

const uint HEIGHTFIELD_TOP = 1u;
const uint HEIGHTFIELD_WALL_X = 2u;
const uint HEIGHTFIELD_WALL_Z = 3u;

void main() {
    bool across = (gl_VertexIndex & 1) != 0;
    bool up = gl_VertexIndex >= 2;
    uint shape = FaceData & 3u;
    float step = float((FaceData >> 24u) & 31u);
    vec3 position;
    if (shape == HEIGHTFIELD_TOP) {
        float elevation = up ? (across ? Maximum.z : Maximum.y)
            : (across ? Maximum.x : Minimum.y);
        position = vec3(Minimum.x + (across ? step : 0.0), elevation,
            Minimum.z + (up ? step : 0.0));
    } else if (shape == HEIGHTFIELD_WALL_X || shape == HEIGHTFIELD_WALL_Z) {
        float along = across ? 1.0 : 0.0;
        uint segment = FaceData >> 29u;
        if (segment != 0u) {
            float startGap = Minimum.y - Maximum.x;
            float endGap = Maximum.y - Maximum.z;
            float crossing = startGap / (startGap - endGap);
            along = segment == 1u ? along * crossing : mix(crossing, 1.0, along);
        }
        float elevation = up ? mix(Maximum.x, Maximum.z, along)
            : mix(Minimum.y, Maximum.y, along);
        vec2 axis = shape == HEIGHTFIELD_WALL_X ? vec2(1.0, 0.0) : vec2(0.0, 1.0);
        vec2 edge = Minimum.xz + (along * step) * axis;
        position = vec3(edge.x, elevation, edge.y);
    } else {
        bool horizontal = Minimum.y == Maximum.y;
        position = vec3(across ? Maximum.x : Minimum.x, up ? Maximum.y : Minimum.y,
            (horizontal ? up : across) ? Maximum.z : Minimum.z);
    }
    gl_Position = ModelViewMat * vec4(position, 1.0);
    tint = Color;
}

