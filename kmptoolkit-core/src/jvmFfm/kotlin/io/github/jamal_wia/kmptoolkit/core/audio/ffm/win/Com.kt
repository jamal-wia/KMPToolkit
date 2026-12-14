package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.util.concurrent.ConcurrentHashMap

internal val LINKER: Linker = Linker.nativeLinker()

internal val INT: ValueLayout.OfInt = ValueLayout.JAVA_INT
internal val SHORT: ValueLayout.OfShort = ValueLayout.JAVA_SHORT
internal val LONG: ValueLayout.OfLong = ValueLayout.JAVA_LONG
internal val PTR = ValueLayout.ADDRESS

internal val NULL: MemorySegment = MemorySegment.NULL

// HRESULT values (winerror.h, audioclient.h).
internal const val E_ACCESSDENIED: Int = 0x80070005.toInt()
internal const val E_NOT_FOUND: Int = 0x80070490.toInt()
internal const val E_NOTIMPL: Int = 0x80004001.toInt()
internal const val REGDB_E_CLASSNOTREG: Int = 0x80040154.toInt()
internal const val E_NOINTERFACE: Int = 0x80004002.toInt()
internal const val AUDCLNT_E_DEVICE_INVALIDATED: Int = 0x88890004.toInt()
internal const val AUDCLNT_E_UNSUPPORTED_FORMAT: Int = 0x88890008.toInt()
internal const val AUDCLNT_E_DEVICE_IN_USE: Int = 0x8889000A.toInt()
internal const val AUDCLNT_E_EXCLUSIVE_MODE_NOT_ALLOWED: Int = 0x8889000E.toInt()
internal const val AUDCLNT_E_RESOURCES_INVALIDATED: Int = 0x88890026.toInt()
internal const val AUDCLNT_E_ENDPOINT_CREATE_FAILED: Int = 0x8889000F.toInt()
internal const val AUDCLNT_E_SERVICE_NOT_RUNNING: Int = 0x88890010.toInt()

/** An `HRESULT` as [DesktopAudioException.platformCode] carries it. */
internal fun hresult(result: Int): Long = result.toLong() and 0xFFFFFFFFL

/** What a failed call means; a device that vanishes [opening] was not there, a running one was lost. */
internal fun audioError(result: Int, opening: Boolean): DesktopAudioError = when (result) {
    E_ACCESSDENIED -> DesktopAudioError.PERMISSION_DENIED
    E_NOT_FOUND -> DesktopAudioError.DEVICE_NOT_FOUND
    AUDCLNT_E_DEVICE_INVALIDATED, AUDCLNT_E_RESOURCES_INVALIDATED ->
        if (opening) DesktopAudioError.DEVICE_NOT_FOUND else DesktopAudioError.DEVICE_LOST
    AUDCLNT_E_SERVICE_NOT_RUNNING, AUDCLNT_E_ENDPOINT_CREATE_FAILED ->
        if (opening) DesktopAudioError.FAILED else DesktopAudioError.DEVICE_LOST
    AUDCLNT_E_UNSUPPORTED_FORMAT -> DesktopAudioError.UNSUPPORTED_FORMAT
    AUDCLNT_E_DEVICE_IN_USE, AUDCLNT_E_EXCLUSIVE_MODE_NOT_ALLOWED -> DesktopAudioError.BUSY
    else -> DesktopAudioError.FAILED
}

/** Returns [result] when it is a success. */
internal fun check(result: Int, opening: Boolean = true): Int {
    if (result < 0) {
        throw DesktopAudioException(audioError(result, opening), platformCode = result.toLong() and 0xFFFFFFFFL)
    }
    return result
}

private val downcalls: MutableMap<FunctionDescriptor, MethodHandle> = ConcurrentHashMap()

private fun layoutOf(argument: Any): MemoryLayout = when (argument) {
    is Int -> INT
    is Long -> LONG
    is Short -> SHORT
    is MemorySegment -> PTR
    else -> error("no native layout for ${argument.javaClass}")
}

/**
 * Calls slot [slot] of the virtual table of the COM object [self] with [arguments], whose Kotlin types give the native
 * ones: `Int` for `DWORD` and `BOOL`, `Long` for 64-bit values, `Short`, and `MemorySegment` for pointers.
 */
internal fun comCall(self: MemorySegment, slot: Int, vararg arguments: Any): Int {
    val table: MemorySegment = self.reinterpret(PTR.byteSize()).get(PTR, 0)
    val function: MemorySegment = table.reinterpret((slot + 1) * PTR.byteSize()).getAtIndex(PTR, slot.toLong())
    val descriptor: FunctionDescriptor =
        FunctionDescriptor.of(INT, PTR, *arguments.map(::layoutOf).toTypedArray())
    val handle: MethodHandle = downcalls.getOrPut(descriptor) { LINKER.downcallHandle(descriptor) }
    return handle.invokeWithArguments(listOf(function, self) + arguments) as Int
}

/** `IUnknown::Release`. */
internal fun release(self: MemorySegment) {
    if (self != NULL) comCall(self, 2)
}

/** A system library, found when first used. */
internal class WinLibrary(private val name: String) {
    private val lookup: SymbolLookup by lazy { SymbolLookup.libraryLookup(name, Arena.global()) }

    fun symbol(symbol: String): MemorySegment =
        lookup.find(symbol).orElseThrow { UnsatisfiedLinkError("$name has no $symbol") }

    fun handle(symbol: String, result: MemoryLayout?, vararg arguments: MemoryLayout): MethodHandle =
        LINKER.downcallHandle(
            symbol(symbol),
            if (result == null) {
                FunctionDescriptor.ofVoid(*arguments)
            } else {
                FunctionDescriptor.of(result, *arguments)
            },
        )
}

/** A `GUID` in native memory, from its usual text form. */
internal fun Arena.guid(text: String): MemorySegment {
    val hex: String = text.replace("-", "")
    require(hex.length == 32) { text }
    val segment: MemorySegment = allocate(16, 4)
    segment.set(INT, 0, hex.substring(0, 8).toLong(16).toInt())
    segment.set(SHORT, 4, hex.substring(8, 12).toInt(16).toShort())
    segment.set(SHORT, 6, hex.substring(12, 16).toInt(16).toShort())
    for (i in 0 until 8) {
        segment.set(ValueLayout.JAVA_BYTE, 8L + i, hex.substring(16 + i * 2, 18 + i * 2).toInt(16).toByte())
    }
    return segment
}

/** Room for one pointer that a call fills. */
internal fun Arena.out(): MemorySegment = allocate(PTR)

internal fun MemorySegment.pointer(): MemorySegment = get(PTR, 0)

/** The UTF-16 text at this address, of at most 32 K characters. */
internal fun MemorySegment.wideString(): String = reinterpret(65_536).getString(0, Charsets.UTF_16LE)

internal fun Arena.wide(text: String): MemorySegment = allocateFrom(text, Charsets.UTF_16LE)
