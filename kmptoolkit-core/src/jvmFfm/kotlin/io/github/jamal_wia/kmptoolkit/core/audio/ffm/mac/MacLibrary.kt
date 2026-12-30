package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

internal val NATIVE_LINKER: Linker = Linker.nativeLinker()

/** One system library, kept for the life of the process. */
internal class MacLibrary(path: String) {
    private val lookup: SymbolLookup = SymbolLookup.libraryLookup(path, Arena.global())

    /** The address of [name]. @throws NoSuchElementException when the system does not have it. */
    fun symbol(name: String): MemorySegment = lookup.find(name).orElseThrow { NoSuchElementException("no symbol $name") }

    fun call(name: String, result: MemoryLayout, vararg arguments: MemoryLayout): MethodHandle =
        NATIVE_LINKER.downcallHandle(symbol(name), FunctionDescriptor.of(result, *arguments))

    fun run(name: String, vararg arguments: MemoryLayout): MethodHandle =
        NATIVE_LINKER.downcallHandle(symbol(name), FunctionDescriptor.ofVoid(*arguments))
}

/** The few Objective-C calls CoreAudio needs: the microphone permission and the description of a process tap. */
internal class MacObjectiveC {
    private val runtime = MacLibrary("/usr/lib/libobjc.A.dylib")

    init {
        // Loaded so that the runtime knows its classes.
        MacLibrary("/System/Library/Frameworks/AVFoundation.framework/AVFoundation")
    }

    private val findClass = runtime.call("objc_getClass", ADDRESS, ADDRESS)
    private val selector = runtime.call("sel_registerName", ADDRESS, ADDRESS)
    private val send = runtime.symbol("objc_msgSend")

    private fun message(result: MemoryLayout, vararg arguments: MemoryLayout): MethodHandle =
        NATIVE_LINKER.downcallHandle(send, FunctionDescriptor.of(result, ADDRESS, ADDRESS, *arguments))

    private val plain: MethodHandle = message(ADDRESS)
    private val withObject: MethodHandle = message(ADDRESS, ADDRESS)

    private fun named(value: String, lookup: MethodHandle): MemorySegment = Arena.ofConfined().use { arena ->
        lookup.invokeWithArguments(arena.allocateFrom(value)) as MemorySegment
    }

    private fun sel(name: String): MemorySegment = named(name, selector)

    private fun requiredClass(name: String): MemorySegment =
        named(name, findClass).also { check(it != MemorySegment.NULL) { "no class $name" } }

    /** `[AVCaptureDevice authorizationStatusForMediaType:]`; asks nothing of the user. */
    fun authorizationStatus(mediaType: MemorySegment): Int = (
        message(JAVA_LONG, ADDRESS).invokeWithArguments(
            requiredClass("AVCaptureDevice"), sel("authorizationStatusForMediaType:"), mediaType,
        ) as Long
        ).toInt()

    /** `[AVCaptureDevice requestAccessForMediaType:completionHandler:]`, with a block built by hand. */
    fun requestAccess(mediaType: MemorySegment, done: (Boolean) -> Unit) {
        // Kept for good: the system calls the block once, whenever the user answers.
        val arena: Arena = Arena.global()
        NATIVE_LINKER.downcallHandle(send, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS))
            .invokeWithArguments(
                requiredClass("AVCaptureDevice"),
                sel("requestAccessForMediaType:completionHandler:"),
                mediaType,
                booleanBlock(arena, done),
            )
    }

    /** A global block `void (^)(BOOL)` in the layout of the blocks ABI. */
    fun booleanBlock(arena: Arena, done: (Boolean) -> Unit): MemorySegment {
        val invoke: MethodHandle = MethodHandles.lookup().findStatic(
            MacObjectiveC::class.java,
            "invokeBlock",
            MethodType.methodType(Void.TYPE, Function1::class.java, MemorySegment::class.java, Byte::class.javaPrimitiveType),
        ).bindTo(done)
        val stub: MemorySegment =
            NATIVE_LINKER.upcallStub(invoke, FunctionDescriptor.ofVoid(ADDRESS, JAVA_BYTE), arena)
        val descriptor: MemorySegment = arena.allocate(16L, 8L).also { it.set(JAVA_LONG, 8, BLOCK_SIZE) }
        return arena.allocate(BLOCK_SIZE, 8L).also {
            it.set(ADDRESS, 0, MacLibrary("/usr/lib/libSystem.B.dylib").symbol("_NSConcreteGlobalBlock"))
            it.set(JAVA_INT, 8, 1 shl 28) // BLOCK_IS_GLOBAL
            it.set(ADDRESS, 16, stub)
            it.set(ADDRESS, 24, descriptor)
        }
    }

    /**
     * A private, unmuted stereo `CATapDescription` of [processes] (an array of audio object numbers), or of everything
     * but them. The caller releases it.
     */
    fun tapDescription(processes: MemorySegment, excluding: Boolean): MemorySegment {
        val allocated = plain.invokeWithArguments(requiredClass("CATapDescription"), sel("alloc")) as MemorySegment
        val initializer: String = if (excluding) {
            "initStereoGlobalTapButExcludeProcesses:"
        } else {
            "initStereoMixdownOfProcesses:"
        }
        val description = withObject.invokeWithArguments(allocated, sel(initializer), processes) as MemorySegment
        check(description != MemorySegment.NULL) { "no tap description" }
        NATIVE_LINKER.downcallHandle(send, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_BYTE))
            .invokeWithArguments(description, sel("setPrivate:"), 1.toByte())
        return description
    }

    private val poolPush = runtime.call("objc_autoreleasePoolPush", ADDRESS)
    private val poolPop = runtime.run("objc_autoreleasePoolPop", ADDRESS)

    /** Runs [block] in an autorelease pool: a thread of this process has none of its own. */
    fun <T> pooled(block: () -> T): T {
        val pool = poolPush.invokeWithArguments() as MemorySegment
        try {
            return block()
        } finally {
            poolPop.invokeWithArguments(pool)
        }
    }

    /** `description.UUID.UUIDString`, autoreleased: only inside [pooled]. */
    fun uuidString(description: MemorySegment): MemorySegment {
        val uuid = plain.invokeWithArguments(description, sel("UUID")) as MemorySegment
        return plain.invokeWithArguments(uuid, sel("UUIDString")) as MemorySegment
    }

    fun release(receiver: MemorySegment) {
        plain.invokeWithArguments(receiver, sel("release"))
    }

    private companion object {
        const val BLOCK_SIZE: Long = 32L

        @JvmStatic
        @Suppress("unused", "UNUSED_PARAMETER")
        fun invokeBlock(done: Function1<Boolean, Unit>, block: MemorySegment, granted: Byte) {
            try {
                done(granted.toInt() != 0)
            } catch (_: Throwable) {
                // A Throwable that escapes an upcall ends the process.
            }
        }
    }
}
