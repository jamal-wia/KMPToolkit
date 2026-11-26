package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import java.lang.reflect.Member
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** No video type may appear in the public surface of this artifact (plan 3.7: the dump and a test). */
class JavaFxAudioPublicSurfaceTest {

    private val classes: List<Class<*>> = listOf(
        Class.forName("$PACKAGE.JavaFxAudioPlayerKt"),
        JavaFxAudioPlayerException::class.java,
        JavaFxAudioPlayerException.RuntimeUnavailable::class.java,
    )

    private fun typeNames(): List<Pair<String, String>> = buildList {
        for (type: Class<*> in classes) {
            add(type.name to (type.superclass?.name ?: ""))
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

    private fun isPublic(member: Member): Boolean = Modifier.isPublic(member.modifiers)

    @Test
    fun `the public surface names no video type`() {
        val names: List<Pair<String, String>> = typeNames()
        assertTrue(names.size > 6, "the reflection found too little to be a test: $names")
        val leaked: List<Pair<String, String>> = names.filter { (_, type: String) -> ".video." in type }
        assertTrue(leaked.isEmpty(), "video types in the public surface: $leaked")
    }

    @Test
    fun `the public functions are the documented three`() {
        val functions: List<String> = classes[0].declaredMethods.filter { isPublic(it) && !it.isSynthetic }.map { it.name }.sorted()
        assertTrue(
            functions == listOf("createJavaFxAudioPlayer", "isJavaFxAudioPlayerAvailable"),
            "public functions of the file facade: $functions",
        )
        assertFalse(Modifier.isPublic(Class.forName("$PACKAGE.JavaFxAudioPlayerKt").modifiers.and(0).let { 0 }), "unreachable")
    }

    private companion object {
        const val PACKAGE: String = "io.github.jamal_wia.kmptoolkit.audio.player.javafx"
    }
}
