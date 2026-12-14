package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * The identification packet of Opus in Ogg (RFC 7845 § 5.1), for mono or stereo. [preSkip] is in 48 kHz samples,
 * [inputSampleRate] is informational.
 *
 * @throws IllegalArgumentException when [channelCount] is not 1 or 2 or [preSkip] is not in 0..65535.
 * @since 8.0.0
 */
@ToolkitInternalApi
public fun opusHead(channelCount: Int, preSkip: Int, inputSampleRate: Int): ByteArray {
    require(channelCount in 1..2) { "channelCount must be 1 or 2, was $channelCount" }
    require(preSkip in 0..0xFFFF) { "preSkip must be in 0..65535, was $preSkip" }
    val head = ByteArray(19)
    "OpusHead".forEachIndexed { index, char -> head[index] = char.code.toByte() }
    head[8] = 1
    head[9] = channelCount.toByte()
    head[10] = preSkip.toByte()
    head[11] = (preSkip shr 8).toByte()
    for (byte in 0 until 4) head[12 + byte] = (inputSampleRate shr (8 * byte)).toByte()
    // Output gain 0 (16..17) and channel mapping family 0 (18).
    return head
}

/**
 * The comment packet of Opus in Ogg (RFC 7845 § 5.2) with [vendor] and no comments.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public fun opusTags(vendor: String): ByteArray {
    val name: ByteArray = vendor.encodeToByteArray()
    val tags = ByteArray(8 + 4 + name.size + 4)
    "OpusTags".forEachIndexed { index, char -> tags[index] = char.code.toByte() }
    for (byte in 0 until 4) tags[8 + byte] = (name.size shr (8 * byte)).toByte()
    name.copyInto(tags, 12)
    return tags
}
