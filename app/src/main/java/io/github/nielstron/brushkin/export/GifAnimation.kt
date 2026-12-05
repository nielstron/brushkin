package io.github.nielstron.brushkin.export

import android.graphics.Bitmap
import io.github.nielstron.brushkin.codec.NativeExport
import io.github.nielstron.brushkin.engine.Compositor
import io.github.nielstron.brushkin.engine.Stack

internal val FRAME_DELAY_REGEX = Regex("\\((\\d+)\\s*ms\\)", RegexOption.IGNORE_CASE)

internal fun frameDisposalMode(name: String, options: ImageExportOptions): FrameDisposal =
    if (options.forceDisposal) options.disposal else when {
        name.contains("(replace)", true) -> FrameDisposal.REPLACE
        name.contains("(combine)", true) -> FrameDisposal.COMBINE
        else -> options.disposal
    }

internal fun frameDelayMs(name: String, options: ImageExportOptions): Int =
    if (options.forceFrameDelay) options.frameDelay
    else FRAME_DELAY_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: options.frameDelay

private fun gifHandle(width:Int,height:Int,options:ImageExportOptions,animated:Boolean):Long {
    val comment=options.comment.takeIf{options.saveComment}.orEmpty()
    require(comment.all{it.code in 1..127}) { "GIF comments support ASCII characters only" }
    return NativeExport.gifStart(width,height,if(!animated || (!options.loopForever && options.repeats==1))-1 else if(options.loopForever)0 else options.repeats-1,comment)
}
private fun gifFrame(handle:Long,frame:Bitmap,options:ImageExportOptions,delay:Int,disposal:Int) {
    val pixels=IntArray(frame.width*frame.height);frame.getPixels(pixels,0,frame.width,0,0,frame.width,frame.height)
    NativeExport.gifAdd(handle,pixels,frame.width,frame.height,delay,disposal,options.interlace)
}
fun encodeStaticGif(source:Bitmap,options:ImageExportOptions):ByteArray {
    val handle=gifHandle(source.width,source.height,options,false)
    try {gifFrame(handle,source,options,0,0);return NativeExport.gifFinish(handle)}finally{NativeExport.gifClose(handle)}
}
fun encodeGifAnimation(stack:Stack,options:ImageExportOptions):ByteArray {
    val handle=gifHandle(stack.width,stack.height,options,true)
    var accumulated=emptyList<io.github.nielstron.brushkin.engine.Layer>()
    try {
        for (layer in stack.layers) {
            accumulated=if(frameDisposalMode(layer.name, options)==FrameDisposal.COMBINE)accumulated+layer.copy(visible=true) else listOf(layer.copy(visible=true))
            val frame=Compositor.flatten(stack.copy(layers=accumulated))
            val delay=frameDelayMs(layer.name, options)
            // Every emitted frame is already a full-canvas composite of accumulated layers, so clearing
            // to background (2) before the next frame avoids ghosting through transparent regions and on loop wrap.
            try{gifFrame(handle,frame,options,delay,2)}finally{frame.recycle()}
        }
        return NativeExport.gifFinish(handle)
    } finally {NativeExport.gifClose(handle)}
}
