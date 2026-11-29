package io.github.nielstron.brushkin.export

object NativeDecode {
    init { System.loadLibrary("brushkin_export") }
    /** Convert the premultiplied pixels in place from an embedded RGB ICC profile to sRGB. */
    external fun applyRgbProfile(profile: ByteArray, bitmap: android.graphics.Bitmap): Boolean
    /** Header [width,height,loop count], followed by [delay milliseconds,ARGB pixels] per frame. */
    external fun gif(data: ByteArray): Array<IntArray>
    /** Single-frame fallback for the Android bitmap decoder. Null for an animation. */
    external fun gifStill(data: ByteArray): Array<IntArray>?
    external fun webp(data: ByteArray): Array<IntArray>
    /** Width and height followed by ARGB pixels; libjpeg's scaled decode obeys the existing import limits. */
    external fun jpeg(data: ByteArray, maxDimension: Int, maxPixels: Long): IntArray
    /** Converts 16-bit grayscale or translucent palette entries to sRGB before quantizing and premultiplying. */
    external fun colorPng(data: ByteArray, width: Int, height: Int): android.graphics.Bitmap?
    /** [count, then directory, width, height per page]; count is -1 for a DNG. */
    external fun tiffPages(data: ByteArray): IntArray
    /** Width and height followed by ARGB pixels, shrunk by a whole factor to obey the limits. */
    external fun tiff(data: ByteArray, directory: Int, maxDimension: Int, maxPixels: Long): IntArray
}
