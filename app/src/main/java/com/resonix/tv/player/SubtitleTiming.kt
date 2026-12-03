package com.resonix.tv.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * "Subtitle delay". ExoPlayer has no setting for it, so the player's text renderer is wrapped:
 * every time it is asked to show the subtitles for the playback position P, it is told P minus the
 * delay instead. A positive delay therefore shows each line later, a negative one earlier. It
 * works for subtitle files next to the movie and for subtitles inside the movie alike.
 * Everything else the renderer is asked is passed on unchanged.
 */
@OptIn(UnstableApi::class)
object SubtitleTiming {

    /** Milliseconds: + shows the subtitles later, - earlier. May change while a movie plays. */
    @Volatile
    var delayMs: Int = 0

    /** Called from [ResonixRenderersFactory] for the text renderer. */
    @JvmStatic
    fun wrap(renderer: Renderer): Renderer {
        val longType = java.lang.Long.TYPE
        val handler = InvocationHandler { _, method, args ->
            val values: Array<Any?> = args ?: emptyArray()
            val parameters = method.parameterTypes
            // render(positionUs, elapsedRealtimeUs) is the only Renderer method with two long numbers.
            val isRender = parameters.size == 2 && parameters[0] == longType && parameters[1] == longType
            if (isRender && delayMs != 0) {
                values[0] = (values[0] as Long) - delayMs * 1000L
            }
            try {
                method.invoke(renderer, *values)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
        return Proxy.newProxyInstance(
            Renderer::class.java.classLoader,
            arrayOf<Class<*>>(Renderer::class.java),
            handler,
        ) as Renderer
    }
}
