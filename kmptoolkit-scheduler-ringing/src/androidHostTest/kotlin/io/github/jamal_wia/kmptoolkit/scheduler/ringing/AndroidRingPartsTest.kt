package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaPlayer
import android.net.Uri
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** The library's manifest, the real players and the validation of the options. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class AndroidRingPartsTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    private fun info(flags: Int): PackageInfo = context.packageManager.getPackageInfo(context.packageName, flags)

    @Test
    fun theManifestMergesNoPermission() {
        val declared: List<String> = info(PackageManager.GET_PERMISSIONS).requestedPermissions?.toList().orEmpty()
        val harness: Set<String> = setOf(
            "android.permission.REORDER_TASKS",
            "${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        )

        assertEquals(emptyList(), declared - harness)
    }

    @Test
    fun theComponentsArePrivate() {
        val service: ServiceInfo = assertNotNull(
            info(PackageManager.GET_SERVICES).services?.single { it.name == AlarmRingService::class.java.name },
        )
        val receiver = info(PackageManager.GET_RECEIVERS).receivers?.single { it.name == RingActionReceiver::class.java.name }

        assertFalse(service.exported)
        assertFalse(assertNotNull(receiver).exported)
    }

    private fun TestScope.players(): AndroidRingPlayers {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return AndroidRingPlayers(context, io = dispatcher, main = dispatcher)
    }

    @Test
    fun aMediaSourceThatCannotBeOpenedSaysSoLater() = runTest {
        val uri: Uri = Uri.parse("content://app/broken")
        ShadowMediaPlayer.addException(DataSource.toDataSource(context, uri), java.io.IOException("broken"))
        var failures = 0

        assertNotNull(players().open(RingSource.Media(uri), 1f, {}) { failures++ })
        assertEquals(0, failures, "not during open")
        runCurrent()

        assertEquals(1, failures)
    }

    @Test
    fun aMediaSourceIsOpenedOffTheCallAndReleases() = runTest {
        val uri: Uri = Uri.parse("content://app/good")
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(1_000, 0))
        val created: MutableList<MediaPlayer> = mutableListOf()
        ShadowMediaPlayer.setCreateListener { player, _ -> created += player }

        val playback: RingPlayback = assertNotNull(players().open(RingSource.Media(uri), 0.5f, {}) {})
        assertFalse(created.single().isLooping, "nothing is opened on the caller's thread")
        runCurrent()

        assertTrue(created.single().isLooping)
        playback.setVolume(1f)
        playback.release()
        playback.setVolume(0.5f)
    }

    @Test
    @Config(sdk = [34], shadows = [UnpreparableShadowMediaPlayer::class])
    fun aPlayerThatCannotBePreparedIsOneFailureNotACrash() = runTest {
        val uri: Uri = Uri.parse("content://app/unpreparable")
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(1_000, 0))
        var failures = 0
        assertNotNull(players().open(RingSource.Media(uri), 1f, {}) { failures++ })

        runCurrent()

        assertEquals(1, failures)
    }

    /** Stands for a player that failed between its source and its preparation. */
    @Implements(MediaPlayer::class)
    class UnpreparableShadowMediaPlayer : ShadowMediaPlayer() {
        @Implementation
        override fun prepareAsync(): Unit = throw IllegalStateException("broken")
    }

    @Test
    fun aSourceReleasedWhileItOpensIsNeverHeard() = runTest {
        val uri: Uri = Uri.parse("content://app/slow")
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(1_000, 0))
        var ready = 0

        val playback: RingPlayback = assertNotNull(players().open(RingSource.Media(uri), 1f, { ready++ }) {})
        playback.release()
        runCurrent()

        assertEquals(0, ready)
    }

    @Test
    fun optionsAreValidated() {
        assertFailsWith<IllegalArgumentException> { RingLimit(Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { RingLimit(Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { AndroidRingOptions(fadeIn = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { RingVibration.Pattern(emptyList()) }
        assertFailsWith<IllegalArgumentException> { RingVibration.Pattern(listOf(100L)) }
        assertFailsWith<IllegalArgumentException> { RingVibration.Pattern(listOf(0L, -1L)) }
        assertFailsWith<IllegalArgumentException> { ringingConfig.copy(notificationId = 0) }
        assertFailsWith<IllegalArgumentException> { ringingConfig.copy(fallbackChannel = ringingConfig.channel) }
        assertFailsWith<IllegalArgumentException> { ringingConfig.copy(snoozeIdSuffix = "") }
        assertFailsWith<IllegalArgumentException> { RingChannel(" ", "n") }
    }
}
