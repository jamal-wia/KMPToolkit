package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import java.lang.reflect.Member
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** No video type and no VLCJ type may appear in the public surface of this artifact (plan 3.8: the dump and a test). */
class VlcAudioPublicSurfaceTest {

    private val facade: Class<*> = Class.forName("$PACKAGE.VlcjAudioPlayerKt")

    private val classes: List<Class<*>> = listOf(
        facade,
        VlcAudioPlayerException::class.java,
        VlcAudioPlayerException.Unavailable::class.java,
        VlcAudioPlayerException.Playback::class.java,
    )

    private fun isPublic(member: Member): Boolean = Modifier.isPublic(member.modifiers)

    private fun typeNames(): List<Pair<String, String>> = buildList {
        for (type: Class<*> in classes) {
            add(type.name to type.superclass?.name.orEmpty())
            for (method in type.declaredMethods.filter { isPublic(it) }) {
                add("${type.name}.${method.name}" to method.returnType.name)
                method.parameterTypes.forEach { add("${type.name}.${method.name}" to it.name) }
                method.exceptionTypes.forEach { add("${type.name}.${method.name}" to it.name) }
            }
            for (constructor in type.declaredConstructors.filter { isPublic(it) }) {
                constructor.parameterTypes.forEach { add("${type.name}.<init>" to it.name) }
            }
            for (field in type.declaredFields.filter { isPublic(it) }) add("${type.name}.${field.name}" to field.type.name)
        }
    }

    @Test
    fun `the public surface names no video type and no VLCJ type`() {
        val names: List<Pair<String, String>> = typeNames()
        assertTrue(names.size > 6, "the reflection found too little to be a test: $names")
        val leaked: List<Pair<String, String>> =
            names.filter { (_, type: String) -> ".video." in type || type.startsWith("uk.co.caprica") }
        assertTrue(leaked.isEmpty(), "video or VLCJ types in the public surface: $leaked")
    }

    @Test
    fun `the public functions are exactly the factory and the probe`() {
        val functions: List<String> = facade.declaredMethods
            .filter { isPublic(it) && !it.isSynthetic }
            .map { it.name }
            .sorted()
        assertEquals(listOf("createVlcjAudioPlayer", "isVlcAudioPlayerAvailable"), functions)
    }

    private companion object {
        const val PACKAGE: String = "io.github.jamal_wia.kmptoolkit.audio.player.vlcj"
    }
}
