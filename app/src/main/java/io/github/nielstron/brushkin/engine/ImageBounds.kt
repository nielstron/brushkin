package io.github.nielstron.brushkin.engine

import android.graphics.Bitmap
import android.graphics.Rect

object ImageBounds {
    /** Trim a transparent or uniform-color border, using adjacent corners to identify the background. */
    fun content(image: Bitmap): Rect? {
        val w=image.width;val h=image.height
        if(w<=0 || h<=0)return null
        if(w==1 && h==1)return if(image.getPixel(0,0) ushr 24==0)null else Rect(0,0,1,1)
        val corners=intArrayOf(image.getPixel(0,0),image.getPixel(w-1,0),image.getPixel(0,h-1),image.getPixel(w-1,h-1))
        val adjacent=buildList(4){
            if(w>1)add(0 to 1)
            if(h>1)add(0 to 2)
            if(h>1)add(1 to 3)
            if(w>1)add(2 to 3)
        }
        val transparent=adjacent.any{(a,b)->corners[a] ushr 24==0 && corners[b] ushr 24==0}
        val background=adjacent.firstOrNull{(a,b)->corners[a]==corners[b]}?.let{(a,_)->corners[a]}
        if(!transparent && background==null)return Rect(0,0,w,h)
        var left=w;var top=h;var right=0;var bottom=0
        val row=IntArray(w)
        for(y in 0 until h){
            image.getPixels(row,0,w,0,y,w,1)
            for(x in 0 until w)if(if(transparent)row[x] ushr 24!=0 else row[x]!=background){
                left=minOf(left,x);top=minOf(top,y);right=maxOf(right,x+1);bottom=y+1
            }
        }
        return if(right>left && bottom>top)Rect(left,top,right,bottom)else null
    }

    /** All layer boundaries, including hidden/grouped layers and content beyond the current canvas. */
    fun layers(stack: Stack): Rect? {
        var result:Rect?=null
        for(layer in stack.all)if(!layer.isGroup){
            val bounds=Rect(layer.bounds ?: Rect(0,0,stack.width,stack.height))
            if(layer.bounds==null && layer.outside.isNotEmpty())LayerExtent.bounds(layer)?.let{bounds.union(it)}
            if(!bounds.isEmpty){if(result==null)result=bounds else result.union(bounds)}
        }
        return result
    }
}
