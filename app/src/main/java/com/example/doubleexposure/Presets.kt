package com.example.doubleexposure

import android.graphics.Color

/** Colour grade. Every field 0 = no change. The same maths runs in the shader (grade) and in MainActivity.applyLook. */
data class Look(
    val bri: Float = 0f,
    val con: Float = 0f,
    val sat: Float = 0f,
    val warm: Float = 0f,
    val fade: Float = 0f,
    val vig: Float = 0f,
    val split: Float = 0f      // >0 = cool shadows, warm highlights
) {
    val neutral get() = bri == 0f && con == 0f && sat == 0f && warm == 0f && fade == 0f && vig == 0f && split == 0f
    fun scaled(s: Float) = Look(bri * s, con * s, sat * s, warm * s, fade * s, vig * s, split * s)
}

enum class PresetGroup { DOUBLE, COLOR, LOOK }

class Preset(val name: String, val group: PresetGroup, val transform: (Params) -> Params)

/** Optional starting points. Nothing here is applied unless the user taps a preset. */
object Presets {
    private fun look(name: String, l: Look) =
        Preset(name, PresetGroup.LOOK) { it.copy(look = l, lookStrength = 1f) }

    val all = listOf(
        // double exposure
        Preset("Classic", PresetGroup.DOUBLE) {
            it.copy(key = Color.WHITE, tol = 0.25f, soft = 0.15f, opacity = 1f, fillMatching = false, blend = 0)
        },
        Preset("Fill the Light", PresetGroup.DOUBLE) {
            it.copy(key = Color.WHITE, tol = 0.3f, soft = 0.2f, opacity = 1f, fillMatching = true, blend = 0)
        },
        Preset("Fill the Dark", PresetGroup.DOUBLE) {
            it.copy(key = Color.BLACK, tol = 0.3f, soft = 0.2f, opacity = 1f, fillMatching = true, blend = 0)
        },
        Preset("Ghost", PresetGroup.DOUBLE) {
            it.copy(key = Color.WHITE, tol = 0f, soft = 0.01f, opacity = 0.5f, fillMatching = false, blend = 1)
        },
        Preset("Dream", PresetGroup.DOUBLE) {
            it.copy(key = Color.WHITE, tol = 0.1f, soft = 0.5f, opacity = 0.8f, fillMatching = false, blend = 1)
        },
        Preset("Texture", PresetGroup.DOUBLE) {
            it.copy(key = Color.WHITE, tol = 0f, soft = 0.01f, opacity = 0.7f, fillMatching = false, blend = 2)
        },
        // color pick
        Preset("Precise Pop", PresetGroup.COLOR) { it.copy(hueTol = 0.08f, strict = 0.85f, csoft = 0.1f) },
        Preset("Soft Pop", PresetGroup.COLOR) { it.copy(hueTol = 0.3f, strict = 0.5f, csoft = 0.6f) },
        Preset("Wide Pop", PresetGroup.COLOR) { it.copy(hueTol = 0.55f, strict = 0.4f, csoft = 0.4f) },
        // looks (work in both modes)
        look("Vivid", Look(con = 0.18f, sat = 0.35f, bri = 0.02f)),
        look("Vivid Warm", Look(con = 0.18f, sat = 0.35f, bri = 0.02f, warm = 0.3f)),
        look("Vivid Cool", Look(con = 0.18f, sat = 0.35f, bri = 0.02f, warm = -0.3f)),
        look("True to Life", Look(con = 0.05f, sat = 0.05f, warm = 0.15f)),
        look("Clean", Look(bri = 0.05f, con = 0.08f, sat = 0.1f, warm = -0.05f)),
        look("Bright & Airy", Look(bri = 0.15f, con = -0.15f, sat = -0.05f, warm = 0.05f, fade = 0.15f)),
        look("Soft Creamy", Look(bri = 0.1f, con = -0.2f, sat = -0.1f, warm = 0.15f, fade = 0.2f)),
        look("Golden Hour", Look(bri = 0.03f, con = 0.1f, sat = 0.15f, warm = 0.45f, fade = 0.1f, vig = 0.2f)),
        look("Sunset", Look(con = 0.15f, sat = 0.3f, warm = 0.6f, vig = 0.2f)),
        look("Warm Film", Look(con = 0.05f, sat = -0.1f, warm = 0.35f, fade = 0.35f, vig = 0.25f)),
        look("Faded Film", Look(con = -0.05f, sat = -0.25f, warm = 0.2f, fade = 0.45f, vig = 0.35f)),
        look("Matte", Look(con = 0.25f, sat = -0.2f, fade = 0.35f)),
        look("Old Money", Look(bri = -0.05f, con = 0.08f, sat = -0.3f, warm = 0.3f, fade = 0.28f, vig = 0.3f)),
        look("Dark Academia", Look(bri = -0.12f, con = 0.2f, sat = -0.35f, warm = 0.25f, fade = 0.2f, vig = 0.45f)),
        look("Moody", Look(bri = -0.1f, con = 0.25f, sat = -0.3f, warm = -0.1f, fade = 0.15f, vig = 0.4f)),
        look("Cinematic", Look(con = 0.2f, sat = 0.1f, fade = 0.1f, vig = 0.25f, split = 0.8f)),
        look("Teal Orange", Look(con = 0.2f, sat = 0.2f, vig = 0.2f, split = 1f)),
        look("Cool Blue", Look(bri = 0.03f, con = 0.1f, sat = -0.1f, warm = -0.35f)),
        look("Mono", Look(con = 0.2f, sat = -1f, vig = 0.15f)),
        look("Noir", Look(bri = -0.05f, con = 0.45f, sat = -1f, vig = 0.5f))
    )
}
