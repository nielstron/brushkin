package io.github.nielstron.brushkin.export

/** Color management with the babl runtime that GEGL already brings (in the GEGL JNI library). */
object NativeIcc {
    init { System.loadLibrary("brushkin_gegl") }
    /** Convert the premultiplied pixels in place from an embedded RGB ICC profile to sRGB. */
    external fun applyRgbProfile(profile: ByteArray, bitmap: android.graphics.Bitmap): Boolean
}
