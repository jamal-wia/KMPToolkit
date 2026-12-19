package io.github.jamal_wia.kmptoolkit.video.player

/**
 * The system refused to start playing the loaded source; the source itself is fine and stays loaded, so
 * [VideoPlayer.play] may be called again later. Reported through [VideoPlayer.playRefusalFlow], never through
 * [VideoPlayerState.Error], which is how a refusal is told apart from a video that cannot be played.
 *
 * Today only the iOS player reports it, when the audio session cannot be activated (during a phone call, for
 * example). The constructor is public so a consumer's own engines and fakes can build one.
 *
 * @property domain the platform's error domain, or `null` when it gave none.
 * @property code the platform's error code, or `null` when it gave none.
 * @since 8.0.0
 */
public class PlaybackRefusedException(
    public val domain: String? = null,
    public val code: Long? = null,
    cause: Throwable? = null,
) : IllegalStateException("The system refused to start playback (domain=$domain, code=$code)", cause)
