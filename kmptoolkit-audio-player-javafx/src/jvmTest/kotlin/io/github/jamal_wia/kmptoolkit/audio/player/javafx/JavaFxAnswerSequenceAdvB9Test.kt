package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.net.URI
import java.net.URL
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The JavaFX wrapper's asset loads, over a video engine that asks its class loader again as the JavaFX engine does
 * (`getResource` of the path without one leading slash). The guide: "Each name is asked of the class loader once per
 * load" and the engine "is given that answer instead of asking again", whatever the loader would say the next time.
 */
class JavaFxAnswerSequenceAdvB9Test {

    @Test
    fun `every load gives the video engine the answer of its own lookup and asks no name twice`() {
        val seed = 4242L
        val random = Random(seed)
        val asked: MutableList<String> = mutableListOf()
        val answers: MutableMap<String, URL?> = mutableMapOf()
        var generation = 0
        // A different answer on every question: a hit, a miss or another url, so a second question would show.
        val application: ClassLoader = object : ClassLoader(null) {
            @Synchronized
            override fun getResource(name: String): URL? {
                asked += name
                generation++
                val url: URL? = if (random.nextBoolean()) URI("file:/nowhere/$generation").toURL() else null
                answers[name] = url
                return url
            }
        }
        var seenByEngine: Pair<String, URL?>? = null
        val record = AssetAnswers()
        val engine: PlaybackEngine = answeredJavaFxAudioEngine(application, listOf("one", "two/"), record) { raw: ClassLoader, _: Long ->
            // Wired as javaFxAudioEngine wires the JavaFX engine: over the loader that repeats the recorded answer.
            val loader: ClassLoader = record.over(raw)
            val fake = FakeVideoPlaybackEngine(1_000L)
            object : VideoPlaybackEngine by fake {
                override suspend fun load(source: VideoSource) {
                    val path: String = (source as VideoSource.Asset).path
                    seenByEngine = path to loader.getResource(path.removePrefix("/"))
                    fake.load(source)
                }
            }
        }
        var hits = 0
        var misses = 0
        runBlocking {
            repeat(500) { round: Int ->
                val name: String = listOf("a", "b", "one/a", "c d")[random.nextInt(4)]
                val path: String = "/".repeat(random.nextInt(3)) + name
                asked.clear()
                answers.clear()

                withTimeout(10_000L) { engine.load(AudioSource.Asset(path)) }

                val context = "seed $seed, round $round, '$path', asked $asked"
                assertEquals(asked.distinct(), asked, context)
                val (engineName: String, engineUrl: URL?) = checkNotNull(seenByEngine) { context }
                val found: String? = asked.firstOrNull { answers[it] != null }
                if (found != null) {
                    hits++
                    assertEquals(found, engineName, context)
                    assertEquals(found, asked.last(), context)
                    assertEquals(answers[found], engineUrl, context)
                } else {
                    misses++
                    assertEquals(name, engineName, context)
                    assertEquals(listOf(name, "one/$name", "two/$name"), asked, context)
                    assertEquals(null, engineUrl, context)
                }
            }
        }
        engine.dispose()
        assertTrue(hits > 0 && misses > 0, "control: both outcomes happened, seed $seed")
    }
}
