@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH

/** How many AlarmKit alarms one id can hold at once: the slots of [alarmKitIdentifier]. */
public const val ALARM_KIT_SLOTS: Int = 4

/**
 * The AlarmKit UUID, upper-case, behind the app's [id] in one slot, for the app's own Swift intents and
 * widget. It is derived from the id alone, so nothing has to be stored.
 *
 * An id has [ALARM_KIT_SLOTS] slots because a replacement is armed beside the alarm it replaces, and an
 * alarm that alerts or is snoozed keeps its slot. Which slot an alarm landed in is not fixed: compare a
 * UUID from [IosAlarmRinging.alarms] against every slot.
 *
 * @param slot in `0 until ALARM_KIT_SLOTS`.
 * @throws IllegalArgumentException for a slot out of range.
 */
public fun alarmKitIdentifier(id: String, slot: Int = 0): String {
    require(slot in 0 until ALARM_KIT_SLOTS) { "slot must be in 0 until $ALARM_KIT_SLOTS, was $slot." }
    val input: ByteArray = "kmptoolkit.alarm:$slot:$id".encodeToByteArray()
    val digest = UByteArray(CC_SHA256_DIGEST_LENGTH)
    input.usePinned { pinned ->
        digest.usePinned { out ->
            CC_SHA256(pinned.addressOf(0), input.size.toUInt(), out.addressOf(0))
        }
    }
    val bytes: ByteArray = digest.asByteArray().copyOf(16)
    // RFC 9562: version 8 (custom) and the variant bits.
    bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x80).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
    val hex: String = bytes.joinToString("") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0').uppercase()
    }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
        "${hex.substring(16, 20)}-${hex.substring(20)}"
}
