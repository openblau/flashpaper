package com.joeblau.flashpaper.core.fx

import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Complete GPU shader suite ported 1:1 from `apple/Flashpaper/Types/Root/Flashpaper.metal`:
 * - AGSL (`RuntimeShader`, Android 13+ / API 33+) for Compose launch sheet burn and single-pass
 *   `RenderEffect` live-view card dissolve.
 * - OpenGL ES 3.0 (`#version 300 es`, API 29+) vertex, fragment, MRT card dissolve, and
 *   hardware-instanced 156-spark ember billboard shaders with bit-exact Murmur3 `uint` PRNG.
 */
object BurnShaderSource {

    /**
     * Android 13+ (API 33+) AGSL RuntimeShader port of `paperFragment` in `Flashpaper.metal`.
     *
     * Uniforms:
     * - `uFrame`: `xy = viewport px`, `z = elapsed burn time in [0, 1.26)`, `w = paper aspect ratio (941 / 1672)`
     * - `uPaperSize`: `xy = paper bitmap dimensions in px`
     * - `uFireSize`: `xy = fire bitmap dimensions in px`
     * - `uPaper`: `BitmapShader(paper, CLAMP, CLAMP)` with `FILTER_MODE_LINEAR`
     * - `uFire`: `BitmapShader(fire, MIRROR, CLAMP)` with `FILTER_MODE_LINEAR`
     */
    const val LAUNCH_BURN_AGSL: String = """
uniform float4 uFrame;
uniform float2 uPaperSize;
uniform float2 uFireSize;
uniform shader uPaper;
uniform shader uFire;

float hash2(float2 p) {
    float3 p3 = fract(float3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float noise(float2 p) {
    float2 cell = floor(p);
    float2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = hash2(cell);
    float b = hash2(cell + float2(1.0, 0.0));
    float c = hash2(cell + float2(0.0, 1.0));
    float d = hash2(cell + float2(1.0, 1.0));
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

float front(float x, float t) {
    float y = t * 1.44 - 0.155;
    return y + 0.175 * (noise(float2(x * 5.0 + 7.0, y * 2.8)) - 0.5)
             + 0.056 * (noise(float2(x * 17.0, y * 5.1)) - 0.5);
}

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / max(uFrame.xy, float2(1.0));
    float aspect = uFrame.x / max(uFrame.y, 1.0);
    float t = uFrame.z;
    float2 p = float2(uv.x * aspect, uv.y);
    float edge = front(p.x, t);
    float distance = p.y - edge;

    if (distance < -0.38) {
        return half4(0.0);
    }

    if (distance > 0.15 || t < 0.03) {
        float paperAspect = max(uFrame.w, 0.001);
        float2 aspectScale = min(float2(aspect / paperAspect, paperAspect / aspect), float2(1.0));
        float2 paperUV = (uv - 0.5) * aspectScale + 0.5;
        float3 sheet = float3(uPaper.eval(paperUV * uPaperSize).rgb);
        return half4(half3(sheet), half(1.0));
    }

    float heat = smoothstep(0.03, 0.124, t);
    float3 clampedSurface = float3(0.0);
    float coverage = 0.0;
    float core = 0.0;

    // Coarse-band guard: skip uPaper.eval + paper noise/char/coals/rim when distance < -0.09
    // (where coverage == 0.0 and core < 1/255).
    if (distance >= -0.09) {
        float paperAspect = max(uFrame.w, 0.001);
        float2 aspectScale = min(float2(aspect / paperAspect, paperAspect / aspect), float2(1.0));
        float2 paperUV = (uv - 0.5) * aspectScale + 0.5;
        float3 sheet = float3(uPaper.eval(paperUV * uPaperSize).rgb);
        float fibre = noise(p * 385.0);
        float roughness = 0.026 * (noise(p * 43.0) - 0.5)
                        + 0.012 * (noise(p * 110.0) - 0.5)
                        + 0.005 * (fibre - 0.5);
        float d = distance + roughness;
        coverage = smoothstep(-0.001, 0.001, d);
        float coals = noise(float2(p.x * 82.0, p.y * 59.0 - t * 6.0));
        float warmth = exp(-max(d, 0.0) * 33.0) * heat;
        float3 toast = mix(float3(0.065, 0.019, 0.009) * (0.3 + fibre), sheet, smoothstep(0.005, 0.023, d));
        float3 surface = mix(sheet, toast, heat);
        surface *= 1.0 - warmth * float3(0.18, 0.68, 0.90);
        surface += float3(0.73, 0.22, 0.025) * warmth * (0.6 + coals * 0.7)
                 * smoothstep(0.002, 0.019, d);
        float rim = exp(-abs(d) * (390.0 + fibre * 240.0));
        surface += heat * rim * float3(2.4, 0.82, 0.09) * (0.25 + coals * 1.5);
        clampedSurface = clamp(surface, float3(0.0), float3(1.0));
        // Coarse-band guard: skip flame noise x4 + uFire.eval + exp when distance > 0.03
        // (where |roughness| <= 0.0215 guarantees coverage == 1.0).
        if (distance > 0.03) {
            return half4(half3(clampedSurface), half(1.0));
        }
        core = exp(-max(-d, 0.0) * 116.0) * (0.26 + coals);
    }

    float h = max(-distance, 0.0);
    float2 flow = float2(p.x, p.y + t * 0.68);
    float curl = noise(flow * float2(13.0, 7.0) + 5.0) - 0.5;
    float curl2 = noise(flow * float2(32.0, 15.0) + 2.8 * curl) - 0.5;
    float warp = curl * 0.83 + curl2 * 0.22;
    float streak = noise(float2(p.x * 45.0 + warp * 3.2, flow.y * 9.0 + t));
    float flicker = noise(float2(p.x * 16.0 + warp * 1.4, t * 4.1));
    float reach = max(0.042 + 0.20 * flicker + 0.068 * (streak - 0.5), 0.002);
    float2 fireUV = float2(
        p.x * 2.4 + t * 0.35 + warp * (0.09 + h * 0.9),
        0.78 - h * 3.3 + warp * 0.19
    );
    float3 flames = float3(uFire.eval(fireUV * uFireSize).rgb);
    float body = 1.0 - smoothstep(0.0, reach, h);
    float fuel = saturate(1.26 - h / reach + 0.26 * (streak - 0.5));
    float intensity = (flames.r * 0.51 + flames.g * 0.85 + 0.13 * streak) * fuel;
    float veil = smoothstep(0.09, 0.88, intensity);
    float3 light = flames * (0.69 + body * 0.52) + float3(0.50, 0.10, 0.012) * body * body;
    light += float3(1.95, 1.05, 0.23) * core;
    float flameAlpha = saturate(veil + core) * heat;
    float3 color = mix(min(light, float3(1.0)) * flameAlpha, clampedSurface, coverage);
    float outAlpha = mix(flameAlpha, 1.0, coverage);
    return half4(half3(clamp(color, float3(0.0), float3(outAlpha))), half(outAlpha));
}
"""

    /**
     * Android 13+ (API 33+) AGSL RuntimeShader port of `cardFragment` in `Flashpaper.metal`.
     * Designed for `RenderEffect.createRuntimeShaderEffect(shader, "uContent")`: masks the live
     * card stack (`uContent`) and composites the glowing edge, `Fire.png` trails, and center
     * convergence flash in a single synchronized GPU pass so edge and glow are never a frame apart.
     *
     * Uniforms:
     * - `uContent`: live composable content bound by `RenderEffect.createRuntimeShaderEffect`
     * - `uFire`: `BitmapShader(fire, MIRROR, CLAMP)` with `FILTER_MODE_LINEAR`
     * - `uFrame`: `xy = viewport px`, `z = shader burn time in [0, 1.26)`, `w = -cardSeed`
     * - `uFireSize`: `xy = fire bitmap dimensions in px`
     */
    const val CARD_DISSOLVE_AGSL: String = """
uniform shader uContent;
uniform shader uFire;
uniform float4 uFrame;
uniform float2 uFireSize;

float3 saturate3(float3 x) {
    return clamp(x, float3(0.0), float3(1.0));
}

float hash2(float2 p) {
    float3 p3 = fract(float3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float seedHash(float seed, float salt) {
    return hash2(float2(mod(seed, 256.0) + salt * 19.31, floor(seed / 256.0) + salt * 7.13));
}

float noise(float2 p) {
    float2 cell = floor(p);
    float2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = hash2(cell);
    float b = hash2(cell + float2(1.0, 0.0));
    float c = hash2(cell + float2(0.0, 1.0));
    float d = hash2(cell + float2(1.0, 1.0));
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

float2 lastPatch(float seed) {
    return float2(0.5) + 0.14 * (float2(seedHash(seed, 0.0), seedHash(seed, 1.0)) - 0.5);
}

float ignitionAt(float2 uv, float aspect, float seed, float depth, float base) {
    float2 p = uv * float2(aspect, 1.0) + 13.0 * float2(seedHash(seed, 2.0), seedHash(seed, 3.0));
    float2 warp = float2(noise(p * 5.7), noise(p * 6.8 + 3.1)) - 0.5;
    p += 0.085 * warp;
    float uneven = 0.32 * (noise(p * 6.0) - 0.5)
                 + 0.15 * (noise(p * 17.0) - 0.5)
                 + 0.067 * (noise(p * 46.0) - 0.5)
                 + 0.025 * (noise(p * 137.0) - 0.5);
    return base + uneven * (0.42 + 0.58 * sin(depth * 3.14159));
}

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / max(uFrame.xy, float2(1.0));
    float aspect = uFrame.x / max(uFrame.y, 1.0);
    float t = uFrame.z;
    float seed = max(-uFrame.w, 1.0);

    if (t <= 0.0) {
        return uContent.eval(fragCoord);
    }

    float2 center = lastPatch(seed);
    float2 denom = float2(
        uv.x > center.x ? (1.0 - center.x) : center.x,
        uv.y > center.y ? (1.0 - center.y) : center.y
    );
    float2 edge = abs(uv - center) / max(denom, float2(0.001));
    float2 q = edge - 0.68;
    float depth = saturate(0.32 - length(max(q, float2(0.0))) - min(max(q.x, q.y), 0.0));
    float base = 0.054 + 0.92 * depth;
    // Exact analytical bound: |uneven| <= 0.281, so base - t > 0.442 => d > 0.16
    // and base - t < -0.602 => d < -0.32 without evaluating any of the 6 noise() calls.
    if (base - t > 0.442) {
        return uContent.eval(fragCoord);
    }
    if (base - t < -0.602) {
        return half4(0.0);
    }

    float d = ignitionAt(uv, aspect, seed, depth, base) - t;
    if (d > 0.16) {
        return uContent.eval(fragCoord);
    }
    if (d < -0.32) {
        return half4(0.0);
    }

    float2 p = uv * float2(aspect, 1.0);
    float2 flow = p + float2(seedHash(seed, 4.0), 0.57 * t);
    float curl = noise(flow * float2(16.0, 9.0)) - 0.5;
    float flicker = noise(flow * float2(43.0, 20.0) + 2.5 * curl);
    float rise = max(-d, 0.0);
    float2 fireUV = float2(
        flow.x * 3.5 + 0.33 * curl + 0.1 * flicker,
        0.81 - 3.9 * rise + 0.2 * curl
    );
    float3 flame = float3(uFire.eval(fireUV * uFireSize).rgb);
    float trail = (1.0 - smoothstep(0.0, 0.11 + 0.17 * flicker, rise))
                * (1.0 - smoothstep(-0.005, 0.018, d));
    float core = exp(-abs(d) * 87.0) * (0.8 + 0.6 * flicker);
    float glow = exp(-abs(d) * 26.0);
    float flash = 0.0;
    if (t > 0.79 && t < 1.14) {
        float2 delta = (uv - center) * float2(aspect, 1.0);
        flash = exp(-dot(delta, delta) * 83.0)
              * smoothstep(0.79, 0.96, t)
              * (1.0 - smoothstep(0.96, 1.14, t));
    }
    float heat = smoothstep(0.0, 0.06, t) * (1.0 - smoothstep(1.08, 1.23, t));
    float alpha = saturate(core + 0.56 * glow + trail * (0.13 + flame.r) + flash) * heat;
    float3 color = float3(1.0, 0.30, 0.022)
                 + float3(0.0, 0.51, 0.18) * core
                 + flame * trail * 0.76
                 + float3(0.0, 0.71, 0.82) * flash;

    half4 content = half4(0.0);
    if (d > -0.009) {
        float remaining = smoothstep(-0.009, 0.009, d);
        content = uContent.eval(fragCoord) * half(remaining);
    }
    float3 premulLight = saturate3(color) * alpha;
    float3 outRgb = clamp(premulLight + float3(content.rgb) * (1.0 - alpha), float3(0.0), float3(1.0));
    float outAlpha = clamp(alpha + float(content.a) * (1.0 - alpha), 0.0, 1.0);
    return half4(half3(clamp(outRgb, float3(0.0), float3(outAlpha))), half(outAlpha));
}
"""

    /**
     * OpenGL ES 3.0 fullscreen-triangle vertex shader matching `paperVertex` in `Flashpaper.metal`.
     * Vertices `(-1, -1)`, `(3, -1)`, `(-1, 3)` cover clip space without vertex buffers.
     */
    const val BURN_VERTEX_GLSL: String = """#version 300 es
precision highp float;

void main() {
    gl_Position = vec4(
        gl_VertexID == 1 ? 3.0 : -1.0,
        gl_VertexID == 2 ? 3.0 : -1.0,
        0.0,
        1.0
    );
}
"""

    /**
     * OpenGL ES 3.0 fragment shader matching `paperFragment` in `Flashpaper.metal` bit-for-bit,
     * including exact 32-bit Murmur3 integer finalizer `hash(uint)`, 2D Hermite value noise,
     * downward burn front, fibre roughness islands, thermal char/coal glow, and buoyant `Fire.png` ribbons.
     */
    const val BURN_FRAGMENT_GLSL: String = """#version 300 es
precision highp float;
precision highp int;

uniform vec4 uFrame;
uniform sampler2D uPaper;
uniform sampler2D uFire;

layout(location = 0) out vec4 fragColor;

float saturate(float x) {
    return clamp(x, 0.0, 1.0);
}

float hash(uint n) {
    n ^= n >> 16u;
    n *= 0x7feb352du;
    n ^= n >> 15u;
    n *= 0x846ca68bu;
    n ^= n >> 16u;
    return float(n) * (1.0 / 4294967296.0);
}

float noise(vec2 p) {
    ivec2 cell = ivec2(floor(p));
    uint first = uint(cell.x) + uint(cell.y) * 7919u;
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(
        mix(hash(first), hash(first + 1u), f.x),
        mix(hash(first + 7919u), hash(first + 7920u), f.x),
        f.y
    );
}

float front(float x, float t) {
    float y = t * 1.44 - 0.155;
    return y + 0.175 * (noise(vec2(x * 5.0 + 7.0, y * 2.8)) - 0.5)
             + 0.056 * (noise(vec2(x * 17.0, y * 5.1)) - 0.5);
}

void main() {
    vec2 uv = vec2(gl_FragCoord.x / uFrame.x, 1.0 - gl_FragCoord.y / uFrame.y);
    float aspect = uFrame.x / uFrame.y;
    float t = uFrame.z;
    vec2 p = vec2(uv.x * aspect, uv.y);
    float edge = front(p.x, t);
    float distance = p.y - edge;

    if (distance < -0.38) {
        fragColor = vec4(0.0);
        return;
    }

    if (distance > 0.15 || t < 0.03) {
        vec2 paperUV = (uv - 0.5) * min(vec2(aspect / uFrame.w, uFrame.w / aspect), vec2(1.0)) + 0.5;
        vec3 sheet = texture(uPaper, paperUV).rgb;
        fragColor = vec4(sheet, 1.0);
        return;
    }

    float heat = smoothstep(0.03, 0.124, t);
    vec3 clampedSurface = vec3(0.0);
    float coverage = 0.0;
    float core = 0.0;

    // Coarse-band guard: skip uPaper fetch + paper noise/char/coals/rim when distance < -0.09
    // (where coverage == 0.0 and core < 1/255).
    if (distance >= -0.09) {
        vec2 paperUV = (uv - 0.5) * min(vec2(aspect / uFrame.w, uFrame.w / aspect), vec2(1.0)) + 0.5;
        vec3 sheet = texture(uPaper, paperUV).rgb;
        float fibre = noise(p * 385.0);
        float roughness = 0.026 * (noise(p * 43.0) - 0.5)
                        + 0.012 * (noise(p * 110.0) - 0.5)
                        + 0.005 * (fibre - 0.5);
        float d = distance + roughness;
        coverage = smoothstep(-0.001, 0.001, d);
        float coals = noise(vec2(p.x * 82.0, p.y * 59.0 - t * 6.0));
        float warmth = exp(-max(d, 0.0) * 33.0) * heat;
        vec3 toast = mix(vec3(0.065, 0.019, 0.009) * (0.3 + fibre), sheet, smoothstep(0.005, 0.023, d));
        vec3 surface = mix(sheet, toast, heat);
        surface *= 1.0 - warmth * vec3(0.18, 0.68, 0.90);
        surface += vec3(0.73, 0.22, 0.025) * warmth * (0.6 + coals * 0.7)
                 * smoothstep(0.002, 0.019, d);
        float rim = exp(-abs(d) * (390.0 + fibre * 240.0));
        surface += heat * rim * vec3(2.4, 0.82, 0.09) * (0.25 + coals * 1.5);
        clampedSurface = clamp(surface, vec3(0.0), vec3(1.0));
        // Coarse-band guard: skip flame noise x4 + uFire fetch + exp when distance > 0.03
        // (where coverage == 1.0).
        if (distance > 0.03) {
            fragColor = vec4(clampedSurface, 1.0);
            return;
        }
        core = exp(-max(-d, 0.0) * 116.0) * (0.26 + coals);
    }

    float h = max(-distance, 0.0);
    vec2 flow = vec2(p.x, p.y + t * 0.68);
    float curl = noise(flow * vec2(13.0, 7.0) + 5.0) - 0.5;
    float curl2 = noise(flow * vec2(32.0, 15.0) + 2.8 * curl) - 0.5;
    float warp = curl * 0.83 + curl2 * 0.22;
    float streak = noise(vec2(p.x * 45.0 + warp * 3.2, flow.y * 9.0 + t));
    float flicker = noise(vec2(p.x * 16.0 + warp * 1.4, t * 4.1));
    float reach = max(0.042 + 0.20 * flicker + 0.068 * (streak - 0.5), 0.002);
    vec2 fireUV = vec2(
        p.x * 2.4 + t * 0.35 + warp * (0.09 + h * 0.9),
        0.78 - h * 3.3 + warp * 0.19
    );
    vec3 flames = texture(uFire, fireUV).rgb;
    float body = 1.0 - smoothstep(0.0, reach, h);
    float fuel = saturate(1.26 - h / reach + 0.26 * (streak - 0.5));
    float intensity = (flames.r * 0.51 + flames.g * 0.85 + 0.13 * streak) * fuel;
    float veil = smoothstep(0.09, 0.88, intensity);
    vec3 light = flames * (0.69 + body * 0.52) + vec3(0.50, 0.10, 0.012) * body * body;
    light += vec3(1.95, 1.05, 0.23) * core;
    float flameAlpha = saturate(veil + core) * heat;
    vec3 color = mix(min(light, vec3(1.0)) * flameAlpha, clampedSurface, coverage);
    fragColor = vec4(color, mix(flameAlpha, 1.0, coverage));
}
"""

    /**
     * OpenGL ES 3.0 MRT card dissolve fragment shader matching `cardFragment` in `Flashpaper.metal`.
     * Writes luminous flames to `location = 0` (`outLight`) and remaining live-view alpha mask to
     * `location = 1` (`outRemaining`) in a single render pass.
     */
    const val CARD_MRT_FRAGMENT_GLSL: String = """#version 300 es
precision highp float;
precision highp int;

uniform vec4 uFrame;
uniform sampler2D uFire;

layout(location = 0) out vec4 outLight;
layout(location = 1) out vec4 outRemaining;

float saturate(float x) {
    return clamp(x, 0.0, 1.0);
}

vec3 saturate3(vec3 x) {
    return clamp(x, vec3(0.0), vec3(1.0));
}

float hash(uint n) {
    n ^= n >> 16u;
    n *= 0x7feb352du;
    n ^= n >> 15u;
    n *= 0x846ca68bu;
    n ^= n >> 16u;
    return float(n) * (1.0 / 4294967296.0);
}

float noise(vec2 p) {
    ivec2 cell = ivec2(floor(p));
    uint first = uint(cell.x) + uint(cell.y) * 7919u;
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(
        mix(hash(first), hash(first + 1u), f.x),
        mix(hash(first + 7919u), hash(first + 7920u), f.x),
        f.y
    );
}

vec2 lastPatch(uint seed) {
    return vec2(0.5) + 0.14 * (vec2(hash(seed), hash(seed + 1u)) - 0.5);
}

float ignitionAt(vec2 uv, float aspect, uint seed, float depth, float base) {
    vec2 p = uv * vec2(aspect, 1.0) + 13.0 * vec2(hash(seed + 2u), hash(seed + 3u));
    vec2 warp = vec2(noise(p * 5.7), noise(p * 6.8 + 3.1)) - 0.5;
    p += 0.085 * warp;
    float uneven = 0.32 * (noise(p * 6.0) - 0.5)
                 + 0.15 * (noise(p * 17.0) - 0.5)
                 + 0.067 * (noise(p * 46.0) - 0.5)
                 + 0.025 * (noise(p * 137.0) - 0.5);
    return base + uneven * (0.42 + 0.58 * sin(depth * 3.14159));
}

void main() {
    vec2 uv = vec2(gl_FragCoord.x / uFrame.x, 1.0 - gl_FragCoord.y / uFrame.y);
    float aspect = uFrame.x / uFrame.y;
    float t = uFrame.z;
    uint seed = floatBitsToUint(-uFrame.w);

    if (t <= 0.0) {
        outLight = vec4(0.0);
        outRemaining = vec4(1.0);
        return;
    }

    vec2 center = lastPatch(seed);
    vec2 denom = vec2(
        uv.x > center.x ? (1.0 - center.x) : center.x,
        uv.y > center.y ? (1.0 - center.y) : center.y
    );
    vec2 edge = abs(uv - center) / max(denom, vec2(0.001));
    vec2 q = edge - 0.68;
    float depth = saturate(0.32 - length(max(q, vec2(0.0))) - min(max(q.x, q.y), 0.0));
    float base = 0.054 + 0.92 * depth;
    if (base - t > 0.442) {
        outLight = vec4(0.0);
        outRemaining = vec4(1.0);
        return;
    }
    if (base - t < -0.602) {
        outLight = vec4(0.0);
        outRemaining = vec4(0.0);
        return;
    }

    float d = ignitionAt(uv, aspect, seed, depth, base) - t;
    if (d > 0.16) {
        outLight = vec4(0.0);
        outRemaining = vec4(1.0);
        return;
    }
    if (d < -0.32) {
        outLight = vec4(0.0);
        outRemaining = vec4(0.0);
        return;
    }

    vec2 p = uv * vec2(aspect, 1.0);
    vec2 flow = p + vec2(hash(seed + 4u), 0.57 * t);
    float curl = noise(flow * vec2(16.0, 9.0)) - 0.5;
    float flicker = noise(flow * vec2(43.0, 20.0) + 2.5 * curl);
    float rise = max(-d, 0.0);
    vec2 fireUV = vec2(
        flow.x * 3.5 + 0.33 * curl + 0.1 * flicker,
        0.81 - 3.9 * rise + 0.2 * curl
    );
    vec3 flame = texture(uFire, fireUV).rgb;
    float trail = (1.0 - smoothstep(0.0, 0.11 + 0.17 * flicker, rise))
                * (1.0 - smoothstep(-0.005, 0.018, d));
    float core = exp(-abs(d) * 87.0) * (0.8 + 0.6 * flicker);
    float glow = exp(-abs(d) * 26.0);
    float flash = 0.0;
    if (t > 0.79 && t < 1.14) {
        vec2 delta = (uv - center) * vec2(aspect, 1.0);
        flash = exp(-dot(delta, delta) * 83.0)
              * smoothstep(0.79, 0.96, t)
              * (1.0 - smoothstep(0.96, 1.14, t));
    }
    float heat = smoothstep(0.0, 0.06, t) * (1.0 - smoothstep(1.08, 1.23, t));
    float alpha = saturate(core + 0.56 * glow + trail * (0.13 + flame.r) + flash) * heat;
    vec3 color = vec3(1.0, 0.30, 0.022)
               + vec3(0.0, 0.51, 0.18) * core
               + flame * trail * 0.76
               + vec3(0.0, 0.71, 0.82) * flash;
    outLight = vec4(saturate3(color) * alpha, alpha);
    outRemaining = vec4(d > -0.009 ? smoothstep(-0.009, 0.009, d) : 0.0);
}
"""

    /**
     * OpenGL ES 3.0 single-target luminous overlay variant of `cardFragment` for rendering on
     * a transparent surface above a masked live view on API 29-32.
     */
    const val CARD_OVERLAY_FRAGMENT_GLSL: String = """#version 300 es
precision highp float;
precision highp int;

uniform vec4 uFrame;
uniform sampler2D uFire;

layout(location = 0) out vec4 fragColor;

float saturate(float x) {
    return clamp(x, 0.0, 1.0);
}

vec3 saturate3(vec3 x) {
    return clamp(x, vec3(0.0), vec3(1.0));
}

float hash(uint n) {
    n ^= n >> 16u;
    n *= 0x7feb352du;
    n ^= n >> 15u;
    n *= 0x846ca68bu;
    n ^= n >> 16u;
    return float(n) * (1.0 / 4294967296.0);
}

float noise(vec2 p) {
    ivec2 cell = ivec2(floor(p));
    uint first = uint(cell.x) + uint(cell.y) * 7919u;
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(
        mix(hash(first), hash(first + 1u), f.x),
        mix(hash(first + 7919u), hash(first + 7920u), f.x),
        f.y
    );
}

vec2 lastPatch(uint seed) {
    return vec2(0.5) + 0.14 * (vec2(hash(seed), hash(seed + 1u)) - 0.5);
}

float ignitionAt(vec2 uv, float aspect, uint seed, float depth, float base) {
    vec2 p = uv * vec2(aspect, 1.0) + 13.0 * vec2(hash(seed + 2u), hash(seed + 3u));
    vec2 warp = vec2(noise(p * 5.7), noise(p * 6.8 + 3.1)) - 0.5;
    p += 0.085 * warp;
    float uneven = 0.32 * (noise(p * 6.0) - 0.5)
                 + 0.15 * (noise(p * 17.0) - 0.5)
                 + 0.067 * (noise(p * 46.0) - 0.5)
                 + 0.025 * (noise(p * 137.0) - 0.5);
    return base + uneven * (0.42 + 0.58 * sin(depth * 3.14159));
}

void main() {
    vec2 uv = vec2(gl_FragCoord.x / uFrame.x, 1.0 - gl_FragCoord.y / uFrame.y);
    float aspect = uFrame.x / uFrame.y;
    float t = uFrame.z;
    uint seed = floatBitsToUint(-uFrame.w);

    if (t <= 0.0) {
        fragColor = vec4(0.0);
        return;
    }

    vec2 center = lastPatch(seed);
    vec2 denom = vec2(
        uv.x > center.x ? (1.0 - center.x) : center.x,
        uv.y > center.y ? (1.0 - center.y) : center.y
    );
    vec2 edge = abs(uv - center) / max(denom, vec2(0.001));
    vec2 q = edge - 0.68;
    float depth = saturate(0.32 - length(max(q, vec2(0.0))) - min(max(q.x, q.y), 0.0));
    float base = 0.054 + 0.92 * depth;
    if (base - t > 0.442 || base - t < -0.602) {
        fragColor = vec4(0.0);
        return;
    }

    float d = ignitionAt(uv, aspect, seed, depth, base) - t;
    if (d > 0.16 || d < -0.32) {
        fragColor = vec4(0.0);
        return;
    }

    vec2 p = uv * vec2(aspect, 1.0);
    vec2 flow = p + vec2(hash(seed + 4u), 0.57 * t);
    float curl = noise(flow * vec2(16.0, 9.0)) - 0.5;
    float flicker = noise(flow * vec2(43.0, 20.0) + 2.5 * curl);
    float rise = max(-d, 0.0);
    vec2 fireUV = vec2(
        flow.x * 3.5 + 0.33 * curl + 0.1 * flicker,
        0.81 - 3.9 * rise + 0.2 * curl
    );
    vec3 flame = texture(uFire, fireUV).rgb;
    float trail = (1.0 - smoothstep(0.0, 0.11 + 0.17 * flicker, rise))
                * (1.0 - smoothstep(-0.005, 0.018, d));
    float core = exp(-abs(d) * 87.0) * (0.8 + 0.6 * flicker);
    float glow = exp(-abs(d) * 26.0);
    float flash = 0.0;
    if (t > 0.79 && t < 1.14) {
        vec2 delta = (uv - center) * vec2(aspect, 1.0);
        flash = exp(-dot(delta, delta) * 83.0)
              * smoothstep(0.79, 0.96, t)
              * (1.0 - smoothstep(0.96, 1.14, t));
    }
    float heat = smoothstep(0.0, 0.06, t) * (1.0 - smoothstep(1.08, 1.23, t));
    float alpha = saturate(core + 0.56 * glow + trail * (0.13 + flame.r) + flash) * heat;
    vec3 color = vec3(1.0, 0.30, 0.022)
               + vec3(0.0, 0.51, 0.18) * core
               + flame * trail * 0.76
               + vec3(0.0, 0.71, 0.82) * flash;
    fragColor = vec4(saturate3(color) * alpha, alpha);
}
"""

    /**
     * OpenGL ES 3.0 hardware-instanced ember billboard vertex shader (`instanceCount = 156`,
     * `GL_TRIANGLE_STRIP`, `vertexCount = 4`) matching `emberVertex` in `Flashpaper.metal` 1:1.
     */
    const val EMBER_VERTEX_GLSL: String = """#version 300 es
precision highp float;
precision highp int;

uniform vec4 uFrame;

out vec2 vLocal;
out float vBrightness;
out float vStretch;

float saturate(float x) {
    return clamp(x, 0.0, 1.0);
}

float hash(uint n) {
    n ^= n >> 16u;
    n *= 0x7feb352du;
    n ^= n >> 15u;
    n *= 0x846ca68bu;
    n ^= n >> 16u;
    return float(n) * (1.0 / 4294967296.0);
}

float noise(vec2 p) {
    ivec2 cell = ivec2(floor(p));
    uint first = uint(cell.x) + uint(cell.y) * 7919u;
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(
        mix(hash(first), hash(first + 1u), f.x),
        mix(hash(first + 7919u), hash(first + 7920u), f.x),
        f.y
    );
}

float front(float x, float t) {
    float y = t * 1.44 - 0.155;
    return y + 0.175 * (noise(vec2(x * 5.0 + 7.0, y * 2.8)) - 0.5)
             + 0.056 * (noise(vec2(x * 17.0, y * 5.1)) - 0.5);
}

vec2 lastPatch(uint seed) {
    return vec2(0.5) + 0.14 * (vec2(hash(seed), hash(seed + 1u)) - 0.5);
}

float ignitionAt(vec2 uv, float aspect, uint seed) {
    vec2 center = lastPatch(seed);
    vec2 denom = vec2(
        uv.x > center.x ? (1.0 - center.x) : center.x,
        uv.y > center.y ? (1.0 - center.y) : center.y
    );
    vec2 edge = abs(uv - center) / max(denom, vec2(0.001));
    vec2 q = edge - 0.68;
    float depth = saturate(0.32 - length(max(q, vec2(0.0))) - min(max(q.x, q.y), 0.0));
    vec2 p = uv * vec2(aspect, 1.0) + 13.0 * vec2(hash(seed + 2u), hash(seed + 3u));
    vec2 warp = vec2(noise(p * 5.7), noise(p * 6.8 + 3.1)) - 0.5;
    p += 0.085 * warp;
    float uneven = 0.32 * (noise(p * 6.0) - 0.5)
                 + 0.15 * (noise(p * 17.0) - 0.5)
                 + 0.067 * (noise(p * 46.0) - 0.5)
                 + 0.025 * (noise(p * 137.0) - 0.5);
    return 0.054 + 0.92 * depth + uneven * (0.42 + 0.58 * sin(depth * 3.14159));
}

void main() {
    const vec2 corners[4] = vec2[4](
        vec2(-1.0, -1.0),
        vec2(1.0, -1.0),
        vec2(-1.0, 1.0),
        vec2(1.0, 1.0)
    );
    vec2 local = corners[gl_VertexID];
    uint seed = uint(gl_InstanceID) * 9u + 17u;
    float aspect = uFrame.x / uFrame.y;
    float birth;
    vec2 origin;
    if (uFrame.w < 0.0) {
        uint cardSeed = floatBitsToUint(-uFrame.w);
        seed += cardSeed;
        vec2 uv = vec2(hash(seed), hash(seed + 2u));
        birth = max(0.02, ignitionAt(uv, aspect, cardSeed));
        origin = uv * vec2(aspect, 1.0);
    } else {
        birth = 0.107 + hash(seed) * 0.708;
        float x = hash(seed + 2u) * aspect;
        origin = vec2(x, front(x, birth));
    }

    float minimumLife = 0.14 + 0.12 * smoothstep(0.54, 0.75, birth);
    float lifetime = mix(minimumLife, 0.44, hash(seed + 1u));
    if (uFrame.w < 0.0) {
        lifetime = min(lifetime, 1.25 - birth);
    }
    float age = uFrame.z - birth;
    if (age < 0.0 || age >= lifetime) {
        gl_Position = vec4(2.0, 2.0, 0.0, 1.0);
        vLocal = local;
        vBrightness = 0.0;
        vStretch = 1.0;
        return;
    }

    float phase = hash(seed + 3u) * 6.283;
    vec2 velocity = vec2((hash(seed + 4u) - 0.5) * 0.48, -0.21 - hash(seed + 5u) * 0.65);
    vec2 pos = origin + velocity * age;
    pos.x += 0.045 * age * sin(phase + age * 16.0);
    pos.y += 0.25 * age * age;

    float progress = age / lifetime;
    float size = (0.003 + 0.008 * pow(hash(seed + 6u), 3.0)) * (1.0 - progress * 0.55);
    vec2 tangent = normalize(velocity + vec2(0.12 * cos(phase + age * 16.0), age * 0.5));
    pos += size * (tangent * local.y * 1.7 + vec2(-tangent.y, tangent.x) * local.x);
    float fade = (1.0 - smoothstep(0.28, 1.0, progress)) * (0.79 + 0.21 * sin(age * 52.0 + phase));

    gl_Position = vec4(pos.x / aspect * 2.0 - 1.0, 1.0 - pos.y * 2.0, 0.0, 1.0);
    vLocal = local;
    vBrightness = fade;
    vStretch = 1.0 + hash(seed + 7u);
}
"""

    /**
     * OpenGL ES 3.0 ember billboard fragment shader matching `emberFragment` in `Flashpaper.metal`.
     * Outputs premultiplied RGBA for `GL_ONE, GL_ONE_MINUS_SRC_ALPHA` blending.
     */
    const val EMBER_FRAGMENT_GLSL: String = """#version 300 es
precision highp float;

in vec2 vLocal;
in float vBrightness;
in float vStretch;

layout(location = 0) out vec4 fragColor;

float saturate(float x) {
    return clamp(x, 0.0, 1.0);
}

vec3 saturate3(vec3 x) {
    return clamp(x, vec3(0.0), vec3(1.0));
}

void main() {
    vec2 xy = vLocal * vec2(1.0, 1.0 / vStretch);
    float r2 = dot(xy, xy);
    float core = exp(-r2 * 90.0);
    float glow = exp(-r2 * 10.0) * 0.48;
    vec3 color = vec3(2.1, 1.12, 0.31) * core + vec3(1.0, 0.18, 0.014) * glow;
    fragColor = vec4(
        saturate3(color) * vBrightness,
        saturate(core * 1.8 + glow * 0.6) * vBrightness
    );
}
"""
}

/**
 * Deterministic spark particle evaluated from the exact `emberVertex` formula in `Flashpaper.metal`.
 *
 * @property normalizedX Horizontal position in viewport UV space `[0, 1]` (may drift slightly outside).
 * @property normalizedY Vertical position in viewport UV space `[0, 1]` (top-left origin).
 * @property size Base radius relative to viewport height.
 * @property tangentX Unit tangent X component along velocity vector.
 * @property tangentY Unit tangent Y component along velocity vector.
 * @property brightness Flickering alpha/luminance multiplier in `[0, 1]`.
 * @property stretch Elongation factor in `[1, 2)`.
 */
data class EmberParticle(
    val id: Int,
    val normalizedX: Float,
    val normalizedY: Float,
    val size: Float,
    val tangentX: Float,
    val tangentY: Float,
    val brightness: Float,
    val stretch: Float,
    val age: Float,
    val lifetime: Float,
)

/**
 * Pure Kotlin mirror of Apple's `Flashpaper.metal` + `FlashpaperLaunchView.swift` choreography,
 * PRNG, noise, burn contour, rounded-corner card ignition field, and ember kinematics.
 * Fully unit-testable on the JVM without Android framework dependencies.
 */
object BurnChoreography {
    /** Total launch paper burn reveal duration (`FlashpaperRenderer.duration`). */
    const val LAUNCH_DURATION_SEC: Float = 1.26f
    const val LAUNCH_DURATION_MS: Long = 1_260L

    /** Launch overlay disables touch interception at `0.86s` so the camera is immediately interactive. */
    const val LAUNCH_INTERACTION_HANDOFF_SEC: Float = 0.86f
    const val LAUNCH_INTERACTION_HANDOFF_MS: Long = 860L

    /** Active-time deadline (`1.65s`) bounding foreground cold GPU startup + full burn reveal. */
    const val LAUNCH_SAFETY_DEADLINE_MS: Long = 1_650L

    /** Launch audio fades linearly over the final `60ms` before camera microphone restoration. */
    const val LAUNCH_AUDIO_FADE_WINDOW_SEC: Float = 0.06f

    /** Silent accelerated Playback-to-Camera card dissolve duration (`FlashpaperCardDissolve.duration`). */
    const val CARD_DISSOLVE_DURATION_SEC: Float = 0.52f
    const val CARD_DISSOLVE_DURATION_MS: Long = 520L

    /** Reduce Motion / Dim Flashing Lights / cold-GPU alpha dissolve duration (`0.18s`). */
    const val REDUCE_MOTION_FADE_DURATION_SEC: Float = 0.18f
    const val REDUCE_MOTION_FADE_DURATION_MS: Long = 180L

    /** Exact number of instanced ember spark billboards in both launch and card modes. */
    const val EMBER_INSTANCE_COUNT: Int = 156

    /** Maximum drawable longest edge for launch reveal (`1800px`) and card dissolve (`1400px`). */
    const val LAUNCH_MAX_DRAWABLE_EDGE_PX: Int = 1_800
    const val CARD_MAX_DRAWABLE_EDGE_PX: Int = 1_400

    /** Exact aspect ratio of `Ivory.jpg` and `Charcoal.jpg` (`941 x 1672`). */
    const val SHEET_ASPECT_RATIO: Float = 941f / 1672f

    /** Card dissolve random seed bounds (`Float.random(in: 1 ... 65536)`). */
    const val CARD_SEED_MIN: Float = 1f
    const val CARD_SEED_MAX: Float = 65_536f

    /** Hardware burn haptic timing constants (`FlashpaperFeedback`). */
    const val HAPTIC_IGNITION_START_SEC: Float = 0.07f
    const val HAPTIC_RUMBLE_WINDOW_END_SEC: Float = 0.22f
    const val HAPTIC_FALLBACK_WINDOW_END_SEC: Float = 0.40f
    const val HAPTIC_RUMBLE_DURATION_MS: Long = 780L

    /** Exact 32-bit Murmur3 integer finalizer matching `hash(uint)` in `Flashpaper.metal`. */
    fun hash(n: UInt): Float {
        var x = n
        x = x xor (x shr 16)
        x *= 0x7feb352du
        x = x xor (x shr 15)
        x *= 0x846ca68bu
        x = x xor (x shr 16)
        return x.toDouble().toFloat() * (1.0f / 4294967296.0f)
    }

    /** Exact 2D Hermite value noise matching `noise(float2)` in `Flashpaper.metal`. */
    fun noise(x: Float, y: Float): Float {
        val floorX = floor(x)
        val floorY = floor(y)
        val cellX = floorX.toInt()
        val cellY = floorY.toInt()
        val first = cellX.toUInt() + cellY.toUInt() * 7919u
        val fxRaw = x - floorX
        val fyRaw = y - floorY
        val fx = fxRaw * fxRaw * (3f - 2f * fxRaw)
        val fy = fyRaw * fyRaw * (3f - 2f * fyRaw)
        val bottom = lerp(hash(first), hash(first + 1u), fx)
        val top = lerp(hash(first + 7919u), hash(first + 7920u), fx)
        return lerp(bottom, top, fy)
    }

    /** Standard GLSL/Metal Hermite `smoothstep(edge0, edge1, x)`. */
    fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x < edge0) 0f else 1f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Normalized animation progress in `[0, 1]` for elapsed seconds and total duration. */
    fun progressForElapsed(elapsedSec: Float, totalSec: Float = LAUNCH_DURATION_SEC): Float {
        if (!elapsedSec.isFinite() || totalSec <= 0f) return 1f
        return (elapsedSec / totalSec).coerceIn(0f, 1f)
    }

    /**
     * Maps accelerated card dissolve wall-clock elapsed time (`0..0.52s`) onto the shader time
     * domain (`0..1.26s`, ~2.423x speed).
     */
    fun cardShaderTime(elapsedSec: Float): Float =
        progressForElapsed(elapsedSec, CARD_DISSOLVE_DURATION_SEC) * LAUNCH_DURATION_SEC

    /** Remaining seconds until the launch overlay passes touch events to the app underneath. */
    fun timeUntilInteraction(elapsedSec: Float): Float =
        LAUNCH_INTERACTION_HANDOFF_SEC - elapsedSec

    /**
     * Linear 60ms fade-out gain multiplier for launch audio before camera mic handoff.
     * Returns `1f` when `remaining >= 0.06s`, ramps linearly to `0f` as `remaining -> 0`.
     */
    fun audioHandoffGain(timeUntilInteractionSec: Float): Float = when {
        timeUntilInteractionSec <= 0f -> 0f
        timeUntilInteractionSec < LAUNCH_AUDIO_FADE_WINDOW_SEC ->
            (timeUntilInteractionSec / LAUNCH_AUDIO_FADE_WINDOW_SEC).coerceIn(0f, 1f)
        else -> 1f
    }

    /**
     * Ease-out opacity curve (`1 -> 0`) over `0.18s` for Reduce Motion / fallback dissolve.
     */
    fun reduceMotionAlpha(
        elapsedSec: Float,
        durationSec: Float = REDUCE_MOTION_FADE_DURATION_SEC,
    ): Float {
        val p = progressForElapsed(elapsedSec, durationSec)
        val eased = 1f - (1f - p) * (1f - p)
        return (1f - eased).coerceIn(0f, 1f)
    }

    /**
     * Downward launch burn front `front(x, t)` matching `Flashpaper.metal:29-33`.
     */
    fun front(x: Float, timeSec: Float): Float {
        val y = timeSec * 1.44f - 0.155f
        return y + 0.175f * (noise(x * 5f + 7f, y * 2.8f) - 0.5f) +
            0.056f * (noise(x * 17f, y * 5.1f) - 0.5f)
    }

    /**
     * Evaluates the downward burn front vertical coordinate (top-left UV space) at normalized
     * `progress` in `[0, 1]`.
     */
    fun burnFrontY(
        progress: Float,
        normalizedX: Float = 0.5f,
        aspect: Float = SHEET_ASPECT_RATIO,
    ): Float {
        val timeSec = progress.coerceIn(0f, 1f) * LAUNCH_DURATION_SEC
        return front(normalizedX * aspect, timeSec)
    }

    internal fun lastPatchX(seed: UInt): Float = 0.5f + 0.14f * (hash(seed) - 0.5f)

    internal fun lastPatchY(seed: UInt): Float = 0.5f + 0.14f * (hash(seed + 1u) - 0.5f)

    /** Randomized final burn convergence point matching `lastPatch(uint)` in `Flashpaper.metal`. */
    fun lastPatch(seed: UInt): Pair<Float, Float> = lastPatchX(seed) to lastPatchY(seed)

    /**
     * Zero-allocation internal helper for batch evaluation of `ignitionAt` where the per-seed
     * convergence center `(cx, cy)` and noise offsets `(offsetX, offsetY)` are precomputed once.
     */
    internal fun ignitionAtPrecomputed(
        u: Float,
        v: Float,
        aspect: Float,
        cx: Float,
        cy: Float,
        offsetX: Float,
        offsetY: Float,
    ): Float {
        val denomX = if (u > cx) 1f - cx else cx
        val denomY = if (v > cy) 1f - cy else cy
        val edgeX = abs(u - cx) / max(denomX, 0.001f)
        val edgeY = abs(v - cy) / max(denomY, 0.001f)
        val qx = edgeX - 0.68f
        val qy = edgeY - 0.68f
        val ox = max(qx, 0f)
        val oy = max(qy, 0f)
        val outsideLen = sqrt(ox * ox + oy * oy)
        val insideDist = min(max(qx, qy), 0f)
        val depth = (0.32f - outsideLen - insideDist).coerceIn(0f, 1f)

        var px = u * aspect + offsetX
        var py = v + offsetY
        val warpX = noise(px * 5.7f, py * 5.7f) - 0.5f
        val warpY = noise(px * 6.8f + 3.1f, py * 6.8f + 3.1f) - 0.5f
        px += 0.085f * warpX
        py += 0.085f * warpY

        val uneven = 0.32f * (noise(px * 6f, py * 6f) - 0.5f) +
            0.15f * (noise(px * 17f, py * 17f) - 0.5f) +
            0.067f * (noise(px * 46f, py * 46f) - 0.5f) +
            0.025f * (noise(px * 137f, py * 137f) - 0.5f)
        return 0.054f + 0.92f * depth + uneven * (0.42f + 0.58f * sin(depth * 3.14159f))
    }

    /**
     * Stationary 4-octave FBM rounded-corner card ignition time matching `ignitionAt` in
     * `Flashpaper.metal:104-116` without `Pair` or `Double` allocations.
     */
    fun ignitionAt(u: Float, v: Float, aspect: Float, seed: UInt): Float =
        ignitionAtPrecomputed(
            u = u,
            v = v,
            aspect = aspect,
            cx = lastPatchX(seed),
            cy = lastPatchY(seed),
            offsetX = 13f * hash(seed + 2u),
            offsetY = 13f * hash(seed + 3u),
        )

    /** Caps the longest drawable edge to `maxEdgePx` (`1800px` launch / `1400px` card dissolve). */
    fun scaledDrawableSize(widthPx: Int, heightPx: Int, maxEdgePx: Int): Pair<Int, Int> {
        if (widthPx <= 0 || heightPx <= 0 || maxEdgePx <= 0) return 1 to 1
        val longest = max(widthPx, heightPx)
        if (longest <= maxEdgePx) return widthPx to heightPx
        val scale = maxEdgePx.toFloat() / longest.toFloat()
        return max(1, (widthPx * scale).roundToInt()) to max(1, (heightPx * scale).roundToInt())
    }

    /** Generates a fresh card dissolve seed matching Apple's `Float.random(in: 1 ... 65536)`. */
    fun randomCardSeed(random: Random = Random.Default): Float =
        CARD_SEED_MIN + random.nextFloat() * (CARD_SEED_MAX - CARD_SEED_MIN)

    /**
     * Evaluates active shimmering spark particles at normalized `progress` in `[0, 1]` using the
     * exact `emberVertex` simulation from `Flashpaper.metal:163-200`.
     *
     * @param seed In card mode (`cardMode = true`), positive seed in `[1, 65536]` converted via
     *   IEEE-754 bits (matching `as_type<uint>(-frame.w)`). In launch mode, optional extra uint
     *   seed offset (`0f` = exact Apple launch seed `id * 9u + 17u`).
     * @param count Number of ember instances to simulate (default `156`).
     * @param progress Normalized burn progress in `[0, 1]` mapped onto `0..1.26s`.
     * @param aspect Viewport width/height aspect ratio.
     * @param cardMode `false` for downward launch sheet burn, `true` for 4-edge card dissolve.
     */
    fun emberParticles(
        seed: Float = 0f,
        count: Int = EMBER_INSTANCE_COUNT,
        progress: Float,
        aspect: Float = SHEET_ASPECT_RATIO,
        cardMode: Boolean = false,
    ): List<EmberParticle> {
        if (count <= 0) return emptyList()
        val safeAspect = max(aspect, 0.01f)
        val timeSec = progress.coerceIn(0f, 1f) * LAUNCH_DURATION_SEC
        val cardSeedBits = if (cardMode) {
            seed.coerceIn(CARD_SEED_MIN, CARD_SEED_MAX).toBits().toUInt()
        } else {
            seed.toInt().coerceAtLeast(0).toUInt()
        }

        val cx = if (cardMode) lastPatchX(cardSeedBits) else 0f
        val cy = if (cardMode) lastPatchY(cardSeedBits) else 0f
        val offX = if (cardMode) 13f * hash(cardSeedBits + 2u) else 0f
        val offY = if (cardMode) 13f * hash(cardSeedBits + 3u) else 0f

        val active = ArrayList<EmberParticle>(count / 2)
        for (id in 0 until count) {
            var particleSeed = id.toUInt() * 9u + 17u
            val birth: Float
            val originX: Float
            val originY: Float

            if (cardMode) {
                particleSeed += cardSeedBits
                val u = hash(particleSeed)
                val v = hash(particleSeed + 2u)
                birth = max(0.02f, ignitionAtPrecomputed(u, v, safeAspect, cx, cy, offX, offY))
                originX = u * safeAspect
                originY = v
            } else {
                particleSeed += cardSeedBits
                birth = 0.107f + hash(particleSeed) * 0.708f
                val x = hash(particleSeed + 2u) * safeAspect
                originX = x
                originY = front(x, birth)
            }

            val minimumLife = 0.14f + 0.12f * smoothstep(0.54f, 0.75f, birth)
            var lifetime = lerp(minimumLife, 0.44f, hash(particleSeed + 1u))
            if (cardMode) {
                lifetime = min(lifetime, 1.25f - birth)
            }

            val age = timeSec - birth
            if (age < 0f || age >= lifetime || lifetime <= 0f) continue

            val phase = hash(particleSeed + 3u) * 6.283f
            val vx = (hash(particleSeed + 4u) - 0.5f) * 0.48f
            val vy = -0.21f - hash(particleSeed + 5u) * 0.65f

            val wobbleArg = phase + age * 16f
            val posX = originX + vx * age + 0.045f * age * sin(wobbleArg)
            val posY = originY + vy * age + 0.25f * age * age

            val lifeProgress = age / lifetime
            val h6 = hash(particleSeed + 6u)
            val size = (0.003f + 0.008f * (h6 * h6 * h6)) * (1f - lifeProgress * 0.55f)
            val rawTx = vx + 0.12f * cos(wobbleArg)
            val rawTy = vy + age * 0.5f
            val tLen = sqrt(rawTx * rawTx + rawTy * rawTy).coerceAtLeast(1e-5f)
            val tx = rawTx / tLen
            val ty = rawTy / tLen

            val fade = (1f - smoothstep(0.28f, 1f, lifeProgress)) *
                (0.79f + 0.21f * sin(age * 52f + phase))
            val stretch = 1f + hash(particleSeed + 7u)

            active.add(
                EmberParticle(
                    id = id,
                    normalizedX = posX / safeAspect,
                    normalizedY = posY,
                    size = size,
                    tangentX = tx,
                    tangentY = ty,
                    brightness = fade.coerceIn(0f, 1f),
                    stretch = stretch,
                    age = age,
                    lifetime = lifetime,
                ),
            )
        }
        return active
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}

/**
 * Zero-allocation struct-of-arrays ember simulation precomputed once per
 * `(seed, count, aspect, cardMode)`.
 *
 * Precomputes every time-invariant spark parameter (`birth`, `lifetime`, `originX`, `originY`,
 * `phase`, `vx`, `vy`, `baseSize`, `stretch`) into primitive [FloatArray]s so per-frame updates
 * via [forEachActive] perform zero heap allocations and skip all 4-octave FBM/noise work.
 */
class EmberField(
    val seed: Float = 0f,
    val count: Int = BurnChoreography.EMBER_INSTANCE_COUNT,
    aspect: Float = BurnChoreography.SHEET_ASPECT_RATIO,
    val cardMode: Boolean = false,
) {
    val safeAspect: Float = max(aspect, 0.01f)

    @PublishedApi
    internal val invAspect: Float = 1f / safeAspect

    @PublishedApi
    internal val birth: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal val lifetime: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal val originX: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal val originY: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal val phase: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal val vx: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal val vy: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal val baseSize: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal val stretch: FloatArray = FloatArray(count.coerceAtLeast(0))

    @PublishedApi
    internal var minBirth: Float = Float.POSITIVE_INFINITY

    @PublishedApi
    internal var maxEnd: Float = Float.NEGATIVE_INFINITY

    init {
        val n = birth.size
        if (n > 0) {
            val cardSeedBits = if (cardMode) {
                seed.coerceIn(BurnChoreography.CARD_SEED_MIN, BurnChoreography.CARD_SEED_MAX)
                    .toBits()
                    .toUInt()
            } else {
                seed.toInt().coerceAtLeast(0).toUInt()
            }
            val cx = if (cardMode) BurnChoreography.lastPatchX(cardSeedBits) else 0f
            val cy = if (cardMode) BurnChoreography.lastPatchY(cardSeedBits) else 0f
            val offX = if (cardMode) 13f * BurnChoreography.hash(cardSeedBits + 2u) else 0f
            val offY = if (cardMode) 13f * BurnChoreography.hash(cardSeedBits + 3u) else 0f

            for (id in 0 until n) {
                val particleSeed = id.toUInt() * 9u + 17u + cardSeedBits
                val b: Float
                val ox: Float
                val oy: Float
                if (cardMode) {
                    val u = BurnChoreography.hash(particleSeed)
                    val v = BurnChoreography.hash(particleSeed + 2u)
                    b = max(
                        0.02f,
                        BurnChoreography.ignitionAtPrecomputed(u, v, safeAspect, cx, cy, offX, offY),
                    )
                    ox = u * safeAspect
                    oy = v
                } else {
                    b = 0.107f + BurnChoreography.hash(particleSeed) * 0.708f
                    val x = BurnChoreography.hash(particleSeed + 2u) * safeAspect
                    ox = x
                    oy = BurnChoreography.front(x, b)
                }

                val minLife = 0.14f + 0.12f * BurnChoreography.smoothstep(0.54f, 0.75f, b)
                var life = minLife + (0.44f - minLife) * BurnChoreography.hash(particleSeed + 1u)
                if (cardMode) {
                    life = min(life, 1.25f - b)
                }

                birth[id] = b
                lifetime[id] = life
                originX[id] = ox
                originY[id] = oy
                phase[id] = BurnChoreography.hash(particleSeed + 3u) * 6.283f
                vx[id] = (BurnChoreography.hash(particleSeed + 4u) - 0.5f) * 0.48f
                vy[id] = -0.21f - BurnChoreography.hash(particleSeed + 5u) * 0.65f
                val h6 = BurnChoreography.hash(particleSeed + 6u)
                baseSize[id] = 0.003f + 0.008f * (h6 * h6 * h6)
                stretch[id] = 1f + BurnChoreography.hash(particleSeed + 7u)

                if (life > 0f) {
                    if (b < minBirth) minBirth = b
                    val end = b + life
                    if (end > maxEnd) maxEnd = end
                }
            }
        }
    }

    /**
     * Evaluates every active spark at normalized [progress] in `[0, 1]` for a viewport of
     * `[widthPx] x [heightPx]` and invokes [block] inline with zero heap allocations.
     */
    inline fun forEachActive(
        progress: Float,
        widthPx: Float = 1f,
        heightPx: Float = 1f,
        block: (
            x: Float,
            y: Float,
            radiusPx: Float,
            stretch: Float,
            angleDeg: Float,
            alpha: Float,
            brightness: Float,
        ) -> Unit,
    ) {
        val timeSec = emberTimeSec(progress)
        if (timeSec < minBirth || timeSec >= maxEnd) return
        val n = birth.size
        val radToDeg = (180.0 / PI).toFloat()
        for (id in 0 until n) {
            val life = lifetime[id]
            if (life <= 0f) continue
            val age = timeSec - birth[id]
            if (age < 0f || age >= life) continue

            val ph = phase[id]
            val vxi = vx[id]
            val vyi = vy[id]
            val wobbleArg = ph + age * 16f
            val posX = originX[id] + vxi * age + 0.045f * age * sin(wobbleArg)
            val posY = originY[id] + vyi * age + 0.25f * age * age

            val lifeProgress = age / life
            val size = baseSize[id] * (1f - lifeProgress * 0.55f)
            val rawTx = vxi + 0.12f * cos(wobbleArg)
            val rawTy = vyi + age * 0.5f
            val tLen = sqrt(rawTx * rawTx + rawTy * rawTy).coerceAtLeast(1e-5f)
            val tx = rawTx / tLen
            val ty = rawTy / tLen

            val brightness = ((1f - BurnChoreography.smoothstep(0.28f, 1f, lifeProgress)) *
                (0.79f + 0.21f * sin(age * 52f + ph))).coerceIn(0f, 1f)
            if (brightness <= 0.01f) continue

            val x = posX * invAspect * widthPx
            val y = posY * heightPx
            val radiusPx = max(1.4f, size * heightPx)
            val angleDeg = atan2(ty, tx) * radToDeg - 90f
            block(x, y, radiusPx, stretch[id], angleDeg, brightness, brightness)
        }
    }

    companion object {
        /** Shader-domain time (`0..1.26s`) at which [forEachActive] evaluates sparks for [progress]. */
        fun emberTimeSec(progress: Float): Float =
            progress.coerceIn(0f, 1f) * BurnChoreography.LAUNCH_DURATION_SEC
    }
}

/**
 * Single control point on the hardware burn rumble intensity modulation curve (`FlashpaperFeedback`).
 */
data class BurnHapticControlPoint(
    val relativeTimeSec: Float,
    val intensity: Float,
)

/**
 * Exact 9-point intensity modulation curve and event parameters from `FlashpaperFeedback.pattern()`.
 */
object BurnHapticCurve {
    const val IGNITION_INTENSITY: Float = 0.68f
    const val IGNITION_SHARPNESS: Float = 0.42f
    const val RUMBLE_BASE_INTENSITY: Float = 0.75f
    const val RUMBLE_SHARPNESS: Float = 0.18f
    const val DURATION_SEC: Float = 0.78f
    const val DURATION_MS: Long = 780L

    val controlPoints: List<BurnHapticControlPoint> = listOf(
        BurnHapticControlPoint(0.00f, 0.82f),
        BurnHapticControlPoint(0.06f, 0.95f),
        BurnHapticControlPoint(0.12f, 0.82f),
        BurnHapticControlPoint(0.23f, 1.00f),
        BurnHapticControlPoint(0.38f, 0.76f),
        BurnHapticControlPoint(0.50f, 0.96f),
        BurnHapticControlPoint(0.61f, 0.80f),
        BurnHapticControlPoint(0.66f, 0.88f),
        BurnHapticControlPoint(0.78f, 0.00f),
    )

    /** Linearly interpolates the 9-point intensity curve at `timeSec` in `[0, 0.78]`. */
    fun intensityAt(timeSec: Float): Float {
        if (timeSec <= 0f) return controlPoints.first().intensity
        if (timeSec >= DURATION_SEC) return 0f
        for (i in 0 until controlPoints.lastIndex) {
            val a = controlPoints[i]
            val b = controlPoints[i + 1]
            if (timeSec in a.relativeTimeSec..b.relativeTimeSec) {
                val span = (b.relativeTimeSec - a.relativeTimeSec).coerceAtLeast(1e-4f)
                val frac = (timeSec - a.relativeTimeSec) / span
                return (a.intensity + (b.intensity - a.intensity) * frac).coerceIn(0f, 1f)
            }
        }
        return 0f
    }

    /**
     * Generates Android `VibrationEffect.createWaveform(timings, amplitudes, -1)` arrays sampled
     * at `stepMs` intervals across the exact `780ms` curve (including the opening ignition transient).
     */
    fun toWaveformTimingsAndAmplitudes(stepMs: Long = 20L): Pair<LongArray, IntArray> {
        val safeStep = stepMs.coerceAtLeast(10L)
        val count = ((DURATION_MS + safeStep - 1L) / safeStep).toInt()
        val timings = LongArray(count) { idx ->
            val start = idx * safeStep
            min(safeStep, DURATION_MS - start)
        }
        val amplitudes = IntArray(count) { idx ->
            val midSec = (idx * safeStep + timings[idx] * 0.5f) / 1000f
            val curve = intensityAt(midSec)
            val base = if (idx == 0) {
                max(IGNITION_INTENSITY, RUMBLE_BASE_INTENSITY * curve)
            } else {
                RUMBLE_BASE_INTENSITY * curve
            }
            (base.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        }
        return timings to amplitudes
    }
}

/**
 * Exact state machine mirroring `FlashpaperFeedback.State` in `FlashpaperLaunchView.swift`.
 */
enum class BurnHapticState {
    PREPARING,
    READY,
    PLAYING,
    FINISHED,
    FALLBACK,
    FAILED,
    STOPPED,
}

/**
 * Hardware-timed launch burn vibration controller mirroring `FlashpaperFeedback`:
 * - Waits until `t >= 0.07s` so vibration aligns with paper ignition.
 * - Starts full `780ms` burn sequence if ready before `t < 0.22s`.
 * - Falls back to single `HapticCue.BURN_IGNITE` transient if delayed into `[0.22s, 0.40s)`.
 * - Cancels cleanly on tap-to-skip or backgrounding so pending vibrations never fire late.
 */
class BurnHapticController(
    private val hapticsEngine: HapticsEngine?,
) {
    var state: BurnHapticState = BurnHapticState.PREPARING
        private set

    private var playbackStartedAtSec: Float? = null

    fun prepare(supportsHardwareHaptics: Boolean = hapticsEngine != null) {
        if (state != BurnHapticState.PREPARING) return
        state = if (supportsHardwareHaptics && hapticsEngine != null) {
            BurnHapticState.READY
        } else {
            BurnHapticState.FALLBACK
        }
    }

    fun update(elapsedSec: Float) {
        if (state == BurnHapticState.PLAYING) {
            val started = playbackStartedAtSec ?: elapsedSec
            if (elapsedSec - started >= BurnHapticCurve.DURATION_SEC) {
                state = BurnHapticState.FINISHED
            }
            return
        }
        if (elapsedSec < BurnChoreography.HAPTIC_IGNITION_START_SEC) return
        if (state == BurnHapticState.PREPARING && elapsedSec < BurnChoreography.HAPTIC_RUMBLE_WINDOW_END_SEC) {
            return
        }
        if (state == BurnHapticState.READY &&
            hapticsEngine != null &&
            elapsedSec < BurnChoreography.HAPTIC_RUMBLE_WINDOW_END_SEC
        ) {
            hapticsEngine.playBurnSequence(BurnChoreography.HAPTIC_RUMBLE_DURATION_MS)
            playbackStartedAtSec = elapsedSec
            state = BurnHapticState.PLAYING
            return
        }
        if (state == BurnHapticState.PREPARING ||
            state == BurnHapticState.READY ||
            state == BurnHapticState.FALLBACK
        ) {
            state = BurnHapticState.FAILED
            if (elapsedSec < BurnChoreography.HAPTIC_FALLBACK_WINDOW_END_SEC) {
                hapticsEngine?.play(HapticCue.BURN_IGNITE)
            }
        }
    }

    fun stop() {
        state = BurnHapticState.STOPPED
        playbackStartedAtSec = null
        hapticsEngine?.cancelBurnSequence()
    }
}
