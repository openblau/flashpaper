// Flashpaper.metal

#include <metal_stdlib>
using namespace metal;

// xy = drawable size, z = seconds since ignition, w = paper texture aspect ratio.
typedef float4 Frame;

static float hash(uint n) {
    n ^= n >> 16;
    n *= 0x7feb352du;
    n ^= n >> 15;
    n *= 0x846ca68bu;
    n ^= n >> 16;
    return float(n) * (1.0f / 4294967296.0f);
}

static float noise(float2 p) {
    int2 cell = int2(floor(p));
    uint first = uint(cell.x) + uint(cell.y) * 7919u;
    float2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(first), hash(first + 1u), f.x),
               mix(hash(first + 7919u), hash(first + 7920u), f.x), f.y);
}

// The sheet burns downward. The ripples left and right advance at different rates.
// Both the fire and the spark births follow this same contour.
static float front(float x, float t) {
    float y = t * 1.44 - 0.155;
    return y + 0.175 * (noise(float2(x * 5.0 + 7.0, y * 2.8)) - 0.5)
             + 0.056 * (noise(float2(x * 17.0, y * 5.1)) - 0.5);
}

vertex float4 paperVertex(uint index [[vertex_id]]) {
    return float4(index == 1 ? 3.0 : -1.0, index == 2 ? 3.0 : -1.0, 0, 1);
}

fragment half4 paperFragment(float4 pixel [[position]], constant Frame &frame [[buffer(0)]],
                             texture2d<float> paper [[texture(0)]], texture2d<float> fire [[texture(1)]]) {
    constexpr sampler linearSampler(filter::linear, address::clamp_to_edge);
    constexpr sampler flameSampler(filter::linear, s_address::mirrored_repeat, t_address::clamp_to_edge);
    float2 uv = pixel.xy / frame.xy;
    float aspect = frame.x / frame.y;
    float2 paperUV = (uv - 0.5) * min(float2(aspect / frame.w, frame.w / aspect), 1.0) + 0.5;
    float t = frame.z;
    float2 p = float2(uv.x * aspect, uv.y);
    float edge = front(p.x, t);
    float distance = p.y - edge;
    // Most fragments need only the untouched paper or the transparent app behind it.
    if (distance < -0.38) return half4(0);
    float3 sheet = paper.sample(linearSampler, paperUV).rgb;
    if (distance > 0.15 || t < 0.03) return half4(half3(sheet), 1);

    // Stationary fibre noise determines when individual patches catch. Small isolated
    // islands of scorched paper survive for a few frames after the main front passes.
    float fibre = noise(p * 385.0);
    float roughness = 0.026 * (noise(p * 43.0) - 0.5)
                    + 0.012 * (noise(p * 110.0) - 0.5)
                    + 0.005 * (fibre - 0.5);
    float d = distance + roughness;
    float heat = smoothstep(0.03, 0.124, t);
    float coverage = smoothstep(-0.001, 0.001, d);
    float coals = noise(float2(p.x * 82.0, p.y * 59.0 - t * 6.0));
    float warmth = exp(-max(d, 0.0f) * 33.0) * heat;
    float3 toast = mix(float3(0.065, 0.019, 0.009) * (0.3 + fibre), sheet, smoothstep(0.005, 0.023, d));
    float3 surface = mix(sheet, toast, heat);
    surface *= 1.0 - warmth * float3(0.18, 0.68, 0.90);
    surface += float3(0.73, 0.22, 0.025) * warmth * (0.6 + coals * 0.7)
             * smoothstep(0.002, 0.019, d);
    float rim = exp(-abs(d) * (390.0 + fibre * 240.0));
    surface += heat * rim * float3(2.4, 0.82, 0.09) * (0.25 + coals * 1.5);

    // Buoyancy carries the smaller eddies up against the downward spread of the fire.
    // Use the icon's actual flame ribbons as an emissive texture inside the turbulent field.
    float h = max(-distance, 0.0f);
    float2 flow = float2(p.x, p.y + t * 0.68);
    float curl = noise(flow * float2(13, 7) + 5.0) - 0.5;
    float curl2 = noise(flow * float2(32, 15) + 2.8 * curl) - 0.5;
    float warp = curl * 0.83 + curl2 * 0.22;
    float streak = noise(float2(p.x * 45.0 + warp * 3.2, flow.y * 9.0 + t));
    float flicker = noise(float2(p.x * 16.0 + warp * 1.4, t * 4.1));
    float reach = 0.042 + 0.20 * flicker + 0.068 * (streak - 0.5);
    float2 fireUV = float2(p.x * 2.4 + t * 0.35 + warp * (0.09 + h * 0.9), 0.78 - h * 3.3 + warp * 0.19);
    float3 flames = fire.sample(flameSampler, fireUV).rgb;
    float body = 1.0 - smoothstep(0.0, reach, h);
    float fuel = saturate(1.26 - h / reach + 0.26 * (streak - 0.5));
    float intensity = (flames.r * 0.51 + flames.g * 0.85 + 0.13 * streak) * fuel;
    float veil = smoothstep(0.09, 0.88, intensity);
    float3 light = flames * (0.69 + body * 0.52) + float3(0.50, 0.10, 0.012) * body * body;
    float core = exp(-max(-d, 0.0f) * 116.0) * (0.26 + coals);
    light += float3(1.95, 1.05, 0.23) * core;
    float flameAlpha = saturate(veil + core) * heat;
    float3 color = mix(min(light, 1.0) * flameAlpha, surface, coverage);
    return half4(half3(color), half(mix(flameAlpha, 1.0, coverage)));
}

struct Spark {
    float4 position [[position]];
    float2 local;
    float brightness;
    float stretch;
};

vertex Spark emberVertex(uint vertexID [[vertex_id]], uint id [[instance_id]], constant Frame &frame [[buffer(0)]]) {
    const float2 corners[] = {float2(-1, -1), float2(1, -1), float2(-1, 1), float2(1, 1)};
    float2 local = corners[vertexID];
    uint seed = id * 9u + 17u;
    float birth = 0.107 + hash(seed) * 0.708;
    // Later sparks hang in the air a little longer. All fade before the 1.26s reveal ends.
    float minimumLife = 0.14 + 0.12 * smoothstep(0.54, 0.75, birth);
    float lifetime = mix(minimumLife, 0.44f, hash(seed + 1u));
    float age = frame.z - birth;
    if (age < 0.0 || age >= lifetime) return {float4(2, 2, 0, 1), local, 0, 1};

    float aspect = frame.x / frame.y;
    float x = hash(seed + 2u) * aspect;
    float phase = hash(seed + 3u) * 6.283;
    float2 velocity = float2((hash(seed + 4u) - 0.5) * 0.48, -0.21 - hash(seed + 5u) * 0.65);
    float2 pos = float2(x, front(x, birth)) + velocity * age;
    pos.x += 0.045 * age * sin(phase + age * 16.0);
    pos.y += 0.25 * age * age;

    float progress = age / lifetime;
    float size = (0.003 + 0.008 * pow(hash(seed + 6u), 3.0)) * (1.0 - progress * 0.55);
    float2 tangent = normalize(velocity + float2(0.12 * cos(phase + age * 16.0), age * 0.5));
    pos += size * (tangent * local.y * 1.7 + float2(-tangent.y, tangent.x) * local.x);
    float fade = (1.0 - smoothstep(0.28, 1.0, progress)) * (0.79 + 0.21 * sin(age * 52.0 + phase));
    return {float4(pos.x / aspect * 2.0 - 1.0, 1.0 - pos.y * 2.0, 0, 1), local, fade, 1.0 + hash(seed + 7u)};
}

fragment half4 emberFragment(Spark spark [[stage_in]]) {
    float2 xy = spark.local * float2(1.0, 1.0 / spark.stretch);
    float r2 = dot(xy, xy);
    float core = exp(-r2 * 90.0);
    float glow = exp(-r2 * 10.0) * 0.48;
    float3 color = float3(2.1, 1.12, 0.31) * core + float3(1.0, 0.18, 0.014) * glow;
    return half4(half3(saturate(color) * spark.brightness), half(saturate(core * 1.8 + glow * 0.6) * spark.brightness));
}
