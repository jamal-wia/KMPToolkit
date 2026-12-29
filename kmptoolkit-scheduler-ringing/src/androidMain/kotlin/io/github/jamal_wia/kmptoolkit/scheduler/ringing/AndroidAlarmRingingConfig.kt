package io.github.jamal_wia.kmptoolkit.scheduler.ringing

/**
 * The identifiers the ringing uses in the app's name. None has a default the app could collide with.
 *
 * @param channel the notification channel of a ringing alarm. It is silent: the service makes the sound.
 * @param fallbackChannel the channel used when the service may not start; it has the alarm sound, so
 *   that the system plays it. Its id must differ from [channel]'s.
 * @param notificationId id of the ringing notifications. The one of the oldest ringing alarm is posted
 *   without a tag, the others with the alarm's id as their tag: use this id for nothing else.
 * @param smallIcon drawable resource of the notifications' small icon.
 * @param snoozeIdSuffix a snooze of the alarm `id` is armed under `id + snoozeIdSuffix`, so
 *   `<another alarm's id> + snoozeIdSuffix` is reserved: an app alarm with such an id is replaced by
 *   that other alarm's snooze and removed by its cancel. Keep it the same across app versions, or a
 *   snooze armed under the old one can no longer be cancelled.
 */
public data class AndroidAlarmRingingConfig(
    val channel: RingChannel,
    val fallbackChannel: RingChannel,
    val notificationId: Int,
    val smallIcon: Int,
    val snoozeIdSuffix: String = SnoozeIds.DEFAULT_SUFFIX,
) {
    init {
        require(channel.id != fallbackChannel.id) { "The ringing and the fallback channel need different ids." }
        require(notificationId != 0) { "notificationId must not be 0: Android refuses it for a foreground service." }
        require(snoozeIdSuffix.isNotEmpty()) { "snoozeIdSuffix must not be empty." }
    }
}

/**
 * A notification channel. Android keeps a channel's sound as first created, so post nothing else to it.
 *
 * @param id the channel id.
 * @param name what the user sees in the system settings; already localized.
 */
public data class RingChannel(
    val id: String,
    val name: String,
) {
    init {
        require(id.isNotBlank()) { "RingChannel.id must not be blank." }
        require(name.isNotBlank()) { "RingChannel.name must not be blank." }
    }
}
