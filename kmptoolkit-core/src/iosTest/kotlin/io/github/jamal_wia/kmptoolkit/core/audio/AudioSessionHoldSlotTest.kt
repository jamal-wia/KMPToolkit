@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Records the holds taken and given back, by the owner name of their need. */
private class LoggingCoordinator : AudioSessionCoordinator {
    val log: MutableList<String> = mutableListOf()
    var refuse: Boolean = false

    override val events: Flow<AudioSessionEvent> = emptyFlow()

    override fun acquire(need: AudioSessionNeed): AudioSessionHold {
        check(!refuse) { "refused" }
        log.add("acquire ${need.owner}")
        return object : AudioSessionHold {
            override fun release() {
                log.add("release ${need.owner}")
            }

            override fun reactivate() = Unit

            override fun setPreferredInput(port: String?) = Unit
        }
    }
}

class AudioSessionHoldSlotTest {

    private val coordinator = LoggingCoordinator()
    private val slot = AudioSessionHoldSlot(coordinator)

    private fun need(name: String): AudioSessionNeed =
        AudioSessionNeed(input = false, mode = AudioSessionMode.DEFAULT, owner = name)

    @Test
    fun aNewHoldIsTakenBeforeTheOldOneIsGivenBack() {
        slot.acquire(need("a"), owner = Any())
        slot.acquire(need("b"), owner = Any())

        assertEquals(listOf("acquire a", "acquire b", "release a"), coordinator.log)
    }

    @Test
    fun onlyTheOwnerGivesTheHoldBack() {
        val first = Any()
        val second = Any()
        slot.acquire(need("a"), first)
        slot.adopt(second)

        slot.release(first)
        assertEquals(listOf("acquire a"), coordinator.log)

        slot.release(second)
        slot.release(second)
        assertEquals(listOf("acquire a", "release a"), coordinator.log)
    }

    @Test
    fun aRefusedAcquireKeepsTheHoldBefore() {
        val owner = Any()
        slot.acquire(need("a"), owner)
        coordinator.refuse = true

        assertFailsWith<IllegalStateException> { slot.acquire(need("b"), owner) }
        assertEquals(listOf("acquire a"), coordinator.log)
        slot.release(owner)
        assertEquals(listOf("acquire a", "release a"), coordinator.log)
    }

    @Test
    fun releaseAllGivesBackWhoeverOwnsItOnce() {
        slot.releaseAll()
        slot.adopt(Any())
        slot.acquire(need("a"), Any())

        slot.releaseAll()
        slot.releaseAll()

        assertEquals(listOf("acquire a", "release a"), coordinator.log)
    }
}
