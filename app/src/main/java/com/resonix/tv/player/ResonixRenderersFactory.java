package com.resonix.tv.player;

import android.content.Context;
import android.os.Handler;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.metadata.MetadataOutput;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

/**
 * DefaultRenderersFactory whose audio sink contains our DSP processors.
 *
 * Kept in Java on purpose: Media3 changed the parameter list of buildAudioSink between
 * versions. Declaring both overloads (without @Override) compiles and works with either one.
 */
@UnstableApi
public final class ResonixRenderersFactory extends DefaultRenderersFactory {

    private final AudioProcessor[] processors;

    public ResonixRenderersFactory(Context context, AudioProcessor... processors) {
        super(context);
        this.processors = processors;
    }

    @Nullable
    protected AudioSink buildAudioSink(
            Context context, boolean enableFloatOutput, boolean enableAudioTrackPlaybackParams) {
        return createSink(context, enableFloatOutput);
    }

    @Nullable
    protected AudioSink buildAudioSink(
            Context context,
            boolean enableFloatOutput,
            boolean enableAudioTrackPlaybackParams,
            boolean enableOffload) {
        return createSink(context, enableFloatOutput);
    }

    /**
     * The normal renderers, but the text renderer is wrapped so that the subtitle delay can shift
     * its clock (see SubtitleTiming). Without @Override on purpose: if a Media3 version ever changes
     * this method, the player still builds and plays, only the subtitle delay would do nothing.
     */
    public Renderer[] createRenderers(
            Handler eventHandler,
            VideoRendererEventListener videoRendererEventListener,
            AudioRendererEventListener audioRendererEventListener,
            TextOutput textRendererOutput,
            MetadataOutput metadataRendererOutput) {
        Renderer[] renderers = super.createRenderers(
                eventHandler,
                videoRendererEventListener,
                audioRendererEventListener,
                textRendererOutput,
                metadataRendererOutput);
        for (int i = 0; i < renderers.length; i++) {
            if (renderers[i].getTrackType() == C.TRACK_TYPE_TEXT) {
                renderers[i] = SubtitleTiming.wrap(renderers[i]);
            }
        }
        return renderers;
    }

    private AudioSink createSink(Context context, boolean enableFloatOutput) {
        return new DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setAudioProcessors(processors)
                .build();
    }
}
