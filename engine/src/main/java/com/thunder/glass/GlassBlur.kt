package com.thunder.glass

import android.graphics.RenderEffect
import android.graphics.Shader
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * One big blur sigma is unreliable on some GPUs/ROMs (large radii on a small, down-scaled capture
 * come out weak or not at all). Small sigmas are fine, so a large radius is split into several
 * chained passes: n passes of sigma s give sqrt(n) * s, so the total blur stays [radius].
 */
internal object GlassBlur {

    private const val MAX_SIGMA = 8f
    private const val MAX_PASSES = 16

    private fun single(sigma: Float): RenderEffect =
        RenderEffect.createBlurEffect(sigma, sigma, Shader.TileMode.CLAMP)

    fun effect(radius: Float): RenderEffect? {
        if (radius <= 0f) return null
        if (radius <= MAX_SIGMA) return single(radius)
        val ratio = radius / MAX_SIGMA
        val passes = ceil(ratio * ratio).toInt().coerceIn(2, MAX_PASSES)
        val sigma = radius / sqrt(passes.toFloat())
        var result = single(sigma)
        repeat(passes - 1) { result = RenderEffect.createChainEffect(single(sigma), result) }
        return result
    }
}
