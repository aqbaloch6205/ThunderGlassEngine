package com.thunder.glass

/** Unlock animation styles. Setting: `thunder_glass_unlock_style` (0..6). */
object UnlockStyle {
    const val WATER = 0      // liquid water ripple + refraction (original)
    const val AURA = 1       // warm-to-violet glow ring from the finger / sensor
    const val AURORA = 2     // aurora ribbons rising from the bottom
    const val PRISM = 3      // chromatic-dispersion shockwave
    const val BLOOM = 4      // soft white bloom, glass ring and light sweep
    const val EDGE = 5       // rainbow light that travels around the screen edge
    const val RANDOM = 6     // a different style on every unlock

    const val COUNT = 7
    private val pool = intArrayOf(WATER, AURA, AURORA, PRISM, BLOOM, EDGE)

    val NAMES = arrayOf("Water", "Aura", "Aurora", "Prism", "Bloom", "Edge", "Random")

    /** A style from the random pool that differs from [except] (used by the picker preview). */
    fun randomStyle(except: Int): Int {
        val options = pool.filter { it != except }
        return options.random()
    }

    fun resolve(value: Int): Int = when {
        value == RANDOM -> pool.random()
        value in 0 until RANDOM -> value
        else -> WATER
    }
}

internal object UnlockStyleShader {

    const val RESOLUTION = "resolution"
    const val ORIGIN = "origin"
    const val PROGRESS = "progress"
    const val STRENGTH = "strength"
    const val STYLE = "style"
    const val DENSITY = "density"

    val SOURCE = """
        uniform float2 resolution;
        uniform float2 origin;
        uniform float progress;
        uniform float strength;
        uniform float style;
        uniform float density;

        float3 palette(float t) {
            return 0.5 + 0.5 * cos(6.28318 * (t + float3(0.0, 0.33, 0.67)));
        }

        float bell(float x) {
            return exp(-x * x);
        }

        half4 main(float2 p) {
            float d = length(p - origin);
            float2 far = max(origin, resolution - origin);
            float maxR = length(far);
            float e = 1.0 - pow(1.0 - clamp(progress, 0.0, 1.0), 3.0);
            float fadeIn = smoothstep(0.0, 0.06, progress);
            float fadeOut = 1.0 - smoothstep(0.62, 1.0, progress);
            float env = fadeIn * fadeOut;
            float thin = density * 2.2;
            float2 uv = p / resolution;

            float3 col = float3(0.0);
            float a = 0.0;

            if (style < 1.5) {
                // AURA: glowing ring plus a warm core
                float r = e * maxR * 1.05;
                float w = maxR * (0.07 + 0.12 * e);
                float ring = bell((d - r) / w);
                float core = exp(-d / (density * 60.0 + r * 0.25)) * (1.0 - e);
                col = mix(float3(1.0, 0.74, 0.46), float3(0.5, 0.42, 1.0), clamp(d / maxR, 0.0, 1.0));
                col = mix(col, float3(1.0), core * 0.6);
                a = (ring * 0.85 + core * 0.55) * env;
            } else if (style < 2.5) {
                // AURORA: ribbons that climb the screen
                float h = 1.0 - uv.y;
                float front = e * 1.5;
                float s = front - h;
                float band = 0.5 + 0.5 * sin(uv.x * 5.0 + progress * 7.0 + sin(uv.y * 3.0 + progress * 5.0) * 1.6);
                float band2 = 0.5 + 0.5 * sin(uv.x * 9.0 - progress * 5.0 + uv.y * 2.0);
                float shape = smoothstep(0.0, 0.25, s) * (1.0 - smoothstep(0.25, 0.8, s));
                col = palette(0.45 + h * 0.5 + band * 0.25);
                a = shape * (0.3 + 0.45 * band + 0.2 * band2) * env;
            } else if (style < 3.5) {
                // PRISM: red / green / blue rings pulled apart
                float r = e * maxR;
                float wd = thin * (1.0 + e * 2.5);
                float3 ringRgb = float3(
                    bell((d - r * 1.035) / wd),
                    bell((d - r) / wd),
                    bell((d - r * 0.965) / wd)
                );
                float halo = bell((d - r) / (maxR * 0.09)) * 0.2;
                col = clamp(ringRgb + halo * float3(0.8, 0.86, 1.0), 0.0, 1.0);
                a = max(max(col.r, col.g), col.b) * env;
                col = col / max(a / max(env, 0.0001), 0.0001);
                col = clamp(col, 0.0, 1.0);
            } else if (style < 4.5) {
                // BLOOM: soft flash, crisp glass ring, diagonal light sweep
                float r = e * maxR;
                float bloom = pow(1.0 - progress, 2.0) * exp(-d / (maxR * 0.38));
                float ring = smoothstep(thin * 2.2, 0.0, abs(d - r)) * (1.0 - progress);
                float diag = uv.x + uv.y * 0.6;
                float sweep = bell((diag - (progress * 2.4 - 0.7)) / 0.12) * 0.28;
                col = float3(0.95, 0.93, 1.0);
                a = clamp(bloom * 0.55 + ring * 0.7 + sweep, 0.0, 1.0) * fadeIn;
            } else {
                // EDGE: coloured light running around the screen border
                float de = min(min(p.x, resolution.x - p.x), min(p.y, resolution.y - p.y));
                float glow = exp(-de / (density * 26.0));
                float2 c = resolution * 0.5;
                float ang = atan(p.y - c.y, p.x - c.x) / 6.28318;
                float wave = 0.5 + 0.5 * cos(6.28318 * (ang - progress * 1.1));
                col = palette(ang + progress * 1.2);
                a = glow * (0.3 + 0.7 * wave) * sin(3.14159 * clamp(progress, 0.0, 1.0));
            }

            a = clamp(a * strength, 0.0, 1.0);
            return half4(half3(col * a), half(a));
        }
    """.trimIndent()
}
