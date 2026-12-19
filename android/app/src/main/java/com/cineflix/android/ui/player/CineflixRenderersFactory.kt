package com.cineflix.android.ui.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.createCineflixSafeFfmpegAudioRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.createCineflixSafeFfmpegVideoRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import java.util.ArrayList
import java.util.Locale

/**
 * Custom RenderersFactory para Cineflix:
 * 1. Prioriza decodificación de vídeo por hardware (`MediaCodec`) con fallback consciente de perfil
 *    para Dolby Vision (Profile 7/8 -> HEVC, Profile 9 -> AVC, Profile 5 nunca a HEVC verde/morado)
 *    y registra [CineflixSafeFfmpegVideoRenderer] como respaldo seguro (sanea cabeceras `avcC` únicas):
 *    - En modo automático, vídeos <=1080p de 10-bit no soportados por el chip (ej. H.264 Hi10P) pasan
 *      automáticamente a FFmpeg, mientras que vídeos 4K mantienen prioridad de hardware para no saturar CPU.
 *    - En modo forzado (`isSoftwareVideoPreferred() == true`), FFmpeg se coloca primero para cualquier resolución.
 * 2. Usa [CineflixSafeFfmpegAudioRenderer] (con salida PCM 16-bit garantizada y matrices de downmix 5.1/7.1 -> estéreo
 *    en `DefaultAudioSink` cuando el modo software está activo) para decodificar `E-AC3`, `AC3`, `DTS`, `TrueHD`, etc.
 */
class CineflixRenderersFactory(
    context: Context,
    private val isSoftwareAudioPreferred: () -> Boolean,
    private val isSoftwareVideoPreferred: () -> Boolean = { false }
) : NextRenderersFactory(context) {

    companion object {
        internal fun createStereoDownmixMatrix(inputChannelCount: Int): ChannelMixingMatrix {
            val coeffs = when (inputChannelCount) {
                1 -> floatArrayOf(
                    1.0f, 1.0f // Mono -> L, R
                )
                2 -> floatArrayOf(
                    1.0f, 0.0f, // FL -> L
                    0.0f, 1.0f  // FR -> R
                )
                3 -> floatArrayOf(
                    0.5858f, 0.0f,    // FL -> L
                    0.0f,    0.5858f, // FR -> R
                    0.4142f, 0.4142f  // FC -> L, R
                )
                4 -> floatArrayOf(
                    0.5858f, 0.0f,    // FL -> L
                    0.0f,    0.5858f, // FR -> R
                    0.4142f, 0.0f,    // BL -> L
                    0.0f,    0.4142f  // BR -> R
                )
                5 -> floatArrayOf(
                    0.45f, 0.0f,  // FL -> L
                    0.0f,  0.45f, // FR -> R
                    0.40f, 0.40f, // FC -> L, R
                    0.32f, 0.0f,  // SL -> L
                    0.0f,  0.32f  // SR -> R
                )
                6 -> floatArrayOf(
                    0.42f, 0.0f,  // FL -> L
                    0.0f,  0.42f, // FR -> R
                    0.42f, 0.42f, // FC -> L, R (diálogos claros)
                    0.15f, 0.15f, // LFE -> L, R
                    0.30f, 0.0f,  // SL -> L
                    0.0f,  0.30f  // SR -> R
                )
                7 -> floatArrayOf(
                    0.38f, 0.0f,  // FL -> L
                    0.0f,  0.38f, // FR -> R
                    0.38f, 0.38f, // FC -> L, R
                    0.12f, 0.12f, // LFE -> L, R
                    0.20f, 0.20f, // BC -> L, R
                    0.25f, 0.0f,  // SL -> L
                    0.0f,  0.25f  // SR -> R
                )
                8 -> floatArrayOf(
                    0.36f, 0.0f,  // FL -> L
                    0.0f,  0.36f, // FR -> R
                    0.38f, 0.38f, // FC -> L, R
                    0.12f, 0.12f, // LFE -> L, R
                    0.22f, 0.0f,  // BL -> L
                    0.0f,  0.22f, // BR -> R
                    0.22f, 0.0f,  // SL -> L
                    0.0f,  0.22f  // SR -> R
                )
                else -> FloatArray(inputChannelCount * 2) { idx ->
                    val inCh = idx / 2
                    val outCh = idx % 2
                    when {
                        inCh == 0 && outCh == 0 -> 0.4f
                        inCh == 1 && outCh == 1 -> 0.4f
                        inCh == 2 -> 0.35f
                        inCh % 2 == outCh -> 0.2f
                        else -> 0.0f
                    }
                }
            }
            return ChannelMixingMatrix(inputChannelCount, 2, coeffs)
        }

        internal fun createConfiguredChannelMixingProcessor(): ChannelMixingAudioProcessor {
            return ChannelMixingAudioProcessor().apply {
                for (inputCh in 1..16) {
                    putChannelMixingMatrix(createStereoDownmixMatrix(inputCh))
                }
            }
        }
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink {
        val builder = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        if (isSoftwareAudioPreferred()) {
            builder.setAudioProcessors(arrayOf(createConfiguredChannelMixingProcessor()))
        }
        return builder.build()
    }

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>
    ) {
        // Hardware MediaCodec video renderer with profile-aware Dolby Vision fallback:
        //  - Profile 5 (dvhe.05/dvh1.05) has no HDR10 base layer -> never route to HEVC (green/purple)
        //  - Profile 9 (dvav/dva1) uses AVC base layer -> route to H.264
        //  - Profile 7/8/4 or missing codecs string -> route to HEVC (then H.264)
        // Paired with CineflixSafeFfmpegVideoRenderer as automatic <=1080p 10-bit fallback (or forced SW).
        val videoRenderer = object : MediaCodecVideoRenderer(
            context,
            getCodecAdapterFactory(),
            mediaCodecSelector,
            allowedVideoJoiningTimeMs,
            true,
            eventHandler,
            eventListener,
            MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY
        ) {
            override fun getDecoderInfos(
                mediaCodecSelector: MediaCodecSelector,
                format: Format,
                requiresSecureDecoder: Boolean
            ): MutableList<MediaCodecInfo> {
                val primary = super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder)
                if (primary.isNotEmpty() || format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) {
                    return primary
                }
                val codecs = format.codecs?.lowercase(Locale.ROOT).orEmpty()
                if (codecs.startsWith("dvhe.05") || codecs.startsWith("dvh1.05")) {
                    return ArrayList()
                }
                if (codecs.startsWith("dvav") || codecs.startsWith("dva1")) {
                    return ArrayList(
                        mediaCodecSelector.getDecoderInfos(
                            MimeTypes.VIDEO_H264,
                            requiresSecureDecoder,
                            false
                        )
                    )
                }
                val hevcDecoders = mediaCodecSelector.getDecoderInfos(
                    MimeTypes.VIDEO_H265,
                    requiresSecureDecoder,
                    false
                )
                return if (hevcDecoders.isNotEmpty()) {
                    ArrayList(hevcDecoders)
                } else {
                    ArrayList(
                        mediaCodecSelector.getDecoderInfos(
                            MimeTypes.VIDEO_H264,
                            requiresSecureDecoder,
                            false
                        )
                    )
                }
            }
        }
        val swVideoRenderer = createCineflixSafeFfmpegVideoRenderer(
            allowedJoiningTimeMs = allowedVideoJoiningTimeMs,
            eventHandler = eventHandler,
            eventListener = eventListener,
            maxDroppedFramesToNotify = MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
            isSoftwareVideoPreferred = isSoftwareVideoPreferred
        )
        if (isSoftwareVideoPreferred()) {
            out.add(swVideoRenderer)
            out.add(videoRenderer)
        } else {
            out.add(videoRenderer)
            out.add(swVideoRenderer)
        }
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>
    ) {
        val preferSw = isSoftwareAudioPreferred()
        if (preferSw) {
            out.add(createCineflixSafeFfmpegAudioRenderer(eventHandler, eventListener, audioSink))
            out.add(
                MediaCodecAudioRenderer(
                    context,
                    getCodecAdapterFactory(),
                    mediaCodecSelector,
                    true,
                    eventHandler,
                    eventListener,
                    audioSink
                )
            )
        } else {
            out.add(
                MediaCodecAudioRenderer(
                    context,
                    getCodecAdapterFactory(),
                    mediaCodecSelector,
                    true,
                    eventHandler,
                    eventListener,
                    audioSink
                )
            )
            out.add(createCineflixSafeFfmpegAudioRenderer(eventHandler, eventListener, audioSink))
        }
    }
}
