@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * A codec a desktop recorder can use in addition to its own, passed to `createAudioRecorder(encoders = ...)`. The one
 * that exists today is `OpusEncoding` of the `kmptoolkit-audio-recorder-opus` artifact; only modules of this suite
 * implement it.
 *
 * @since 8.0.0
 */
@SubclassOptInRequired(ToolkitInternalApi::class)
public abstract class DesktopEncoder(
    /** The encoder behind this add-on. */
    @property:ToolkitInternalApi public val port: EncoderPort,
)
