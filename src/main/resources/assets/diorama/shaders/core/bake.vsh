#version 330
// Two dialects, picked per version: 26.3 compiles through SPIR-V and matches the values passed
// between stages by location; before it, OpenGL compiles this text as it is and binds by name.
// (Kept here rather than in the include, which isn't processed per version.)
//? if >=26.3 {
#extension GL_ARB_separate_shader_objects : require
#define LOC(n) layout(location = n)
#define VERTEX_INDEX gl_VertexIndex
#ifdef SKY_PASS
#define VOXEL_WALK
#endif

#include <diorama:bake.glsl>
//?} else {
/*#define LOC(n)
#define VERTEX_INDEX gl_VertexID
#ifdef SKY_PASS
#define VOXEL_WALK
#endif

#moj_import <diorama:bake.glsl>
*///?}

// One vertex per unique sky corner in SKY_PASS; one instance per block face in SHADOW / scene passes.
#ifdef SKY_PASS
LOC(0) in ivec4 SkyCorner;
#else
LOC(0) in vec4 Corner;
LOC(1) in ivec4 Cell;
#ifndef SHADOW
LOC(2) in vec4 Color;
LOC(3) in vec4 Occlusion;
LOC(4) in vec4 FaceLight;
// Packed indices of the face's four corners (nw, ne, sw, se) in the sky texture (20 bits each:
// c0 + low 12 bits of c2 in x, c1 + low 12 bits of c3 in y, high 8 bits of c2/c3 in Box.xy top bytes),
// or x == 0xFFFFFFFFu when sky occlusion isn't used.
LOC(5) in uvec2 SkyCorners;
// The piece of the cell the face covers, in 128ths: x0, y0, z0 a byte each in x, x1, y1, z1 in y.
// The whole cell for a cube; part of a box of a smaller block, as ShapeFaces packs it.
// Top bytes of x and y carry the high 8 bits of sky corner indices c2 and c3.
LOC(6) in ivec2 Box;
// Under a roof, the biome fog at the cube face's four corners, packed as four 24-bit RGB888 values
// across three uints (zero quantization loss).
LOC(7) in uvec3 Haze;
#else
LOC(2) in ivec2 Box;
#endif
#endif

const int FLAG_UNKNOWN = 1;
const int FLAG_WATER = 256;
const int SKY_WIDTH = 2048;
const int SKY_HEIGHT = 512;

#ifdef SKY_PASS
LOC(0) flat out float cornerSky;

// TileBaker.skyAt: the share of the sky seen from a block corner.
float sky_at(vec3 corner) {
    float open = 0.0;
    float total = 0.0;
    for (int r = 0; r < 13; r++) {
        vec3 d = SkyRays[r].xyz;
        if (!blocked(corner + d * 1e-3, d, 12.0, 36, false)) {
            open += SkyRays[r].w;
        }
        total += SkyRays[r].w;
    }
    return open / total;
}
#elif !defined(SHADOW)
uniform sampler2D Sky;

LOC(0) out vec3 localPos;
LOC(1) out vec2 faceUv;
LOC(2) flat out vec4 faceColor;
LOC(3) flat out vec4 faceOcclusion;
LOC(4) flat out vec4 faceLight;
LOC(5) flat out ivec2 faceInfo;
LOC(6) flat out vec4 faceSky;
LOC(7) flat out ivec3 faceCell;
LOC(8) flat out uvec3 faceHaze;

float sky_slot(int slot) {
    return texelFetch(Sky, ivec2(slot & (SKY_WIDTH - 1), slot >> 11), 0).r;
}
#endif

// The face's piece, low corner then high, in blocks within the cell.
void box_bounds(ivec2 box, out vec3 lo, out vec3 hi) {
    lo = vec3(float(box.x & 255), float((box.x >> 8) & 255), float((box.x >> 16) & 255)) / 128.0;
    hi = vec3(float(box.y & 255), float((box.y >> 8) & 255), float((box.y >> 16) & 255)) / 128.0;
}

// A face's corner c in tile-local blocks: on its box's face, the cell's face for a cube.
vec3 corner_position(int face, vec3 base, vec2 c, vec3 lo, vec3 hi) {
    if (face == 0) {
        // Top: corners nw, ne, sw, se.
        return base + vec3(mix(lo.x, hi.x, c.x), hi.y, mix(lo.z, hi.z, c.y));
    } else if (face == 1) {
        // South: top west, top east, bottom west, bottom east.
        return base + vec3(mix(lo.x, hi.x, c.x), mix(hi.y, lo.y, c.y), hi.z);
    } else if (face == 2) {
        // West, for the shadow map only.
        return base + vec3(lo.x, mix(lo.y, hi.y, c.x), mix(lo.z, hi.z, c.y));
    }
    // Floor: the bottom of the cell, or part of it.
    return base + vec3(mix(lo.x, hi.x, c.x), 0.0, mix(lo.z, hi.z, c.y));
}

void main() {
#ifdef SKY_PASS
    // One point per unique block corner, into its slot of the sky texture: adjacent faces share
    // corners, so deduplicating them on the CPU cuts sky_at() ray marches by ~2.6x.
    int slot = VERTEX_INDEX;
    gl_Position = vec4((float(slot & (SKY_WIDTH - 1)) + 0.5) / float(SKY_WIDTH) * 2.0 - 1.0, (float(slot >> 11) + 0.5) / float(SKY_HEIGHT) * 2.0 - 1.0, 0.0, 1.0);
    gl_PointSize = 1.0;
    cornerSky = sky_at(vec3(SkyCorner.xyz));
#else
    vec2 c = Corner.xy;
    int face = Cell.w & 15;
    int flags = Cell.w >> 4;
    vec3 base = vec3(Cell.xyz);
    vec3 lo;
    vec3 hi;
    box_bounds(Box, lo, hi);
    vec3 p = corner_position(face, base, c, lo, hi);
#ifdef SHADOW
    float su = dot(p, SunU.xyz) + SunU.w;
    float sv = dot(p, SunV.xyz) + SunV.w;
    float d = (dot(p, SunDir.xyz) - SunScale.z) / (SunScale.w - SunScale.z);
    gl_Position = vec4(su * SunScale.x - 1.0, sv * SunScale.y - 1.0, bake_ndc_depth(d), 1.0);
#else
    float v = p.z * Camera.x - p.y * Camera.y + Camera.z;
    float t = -(p.y * Camera.x + p.z * Camera.y) + Camera.w;
    float d = (DepthRange.y - t) / (DepthRange.y - DepthRange.x);
    // 128 blocks across the tile at 4 pixels each, plus a pixel all round for outlines; the
    // north edge lands on the first rows of the texture.
    gl_Position = vec4((p.x * 4.0 + 1.0) / 257.0 - 1.0, (v * 4.0 + 1.0) / 257.0 - 1.0, bake_ndc_depth(d), 1.0);
    localPos = p;
    // Where on the cube's face this corner is: occlusion and sky blend across the cube's face, at
    // the same place for a smaller block's face as TileBaker.shade reads them.
    faceUv = face == 1 ? vec2(mix(lo.x, hi.x, c.x), 1.0 - mix(hi.y, lo.y, c.y)) : vec2(mix(lo.x, hi.x, c.x), mix(lo.z, hi.z, c.y));
    faceColor = Color;
    faceOcclusion = Occlusion;
    faceLight = FaceLight;
    faceInfo = ivec2(face, flags);
    faceCell = Cell.xyz;
    faceHaze = Haze;
    faceSky = vec4(1.0);
    if (SkyCorners.x != 0xFFFFFFFFu) {
        int c0 = int(SkyCorners.x & 0xFFFFFu);
        int c1 = int(SkyCorners.y & 0xFFFFFu);
        int c2 = int((SkyCorners.x >> 20u) | ((uint(Box.x) >> 24u) << 12u));
        int c3 = int((SkyCorners.y >> 20u) | ((uint(Box.y) >> 24u) << 12u));
        faceSky = vec4(sky_slot(c0), sky_slot(c1), sky_slot(c2), sky_slot(c3));
    }
#endif
#endif
}
