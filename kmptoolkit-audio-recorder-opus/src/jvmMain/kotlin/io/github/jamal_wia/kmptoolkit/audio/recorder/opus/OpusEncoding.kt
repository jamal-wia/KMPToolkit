@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.opus

import io.github.jamal_wia.kmptoolkit.audio.recorder.DesktopEncoder
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * Opus (.opus) recording on desktop. Pass it to the recorder:
 * `createAudioRecorder(encoders = listOf(OpusEncoding))`, then ask for an
 * `EncodedOutput(id, Codec.Opus())`.
 *
 * It takes 8000, 12000, 16000, 24000 and 48000 Hz, mono or stereo (the rates Opus has; ask the recorder for one of
 * them), and honours the bit rate, the application and the complexity of `Codec.Opus`. The file is an Ogg Opus stream
 * (RFC 7845) written page by page, so a file cut off by a crash keeps every whole page.
 *
 * The encoder is Concentus, a pure-Java port of libopus under the BSD-3-Clause licence.
 *
 * @since 8.0.0
 */
public object OpusEncoding : DesktopEncoder(ConcentusEncoderPort)
