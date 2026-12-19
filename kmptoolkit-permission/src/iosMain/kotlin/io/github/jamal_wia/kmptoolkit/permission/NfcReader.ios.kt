@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package io.github.jamal_wia.kmptoolkit.permission

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.Foundation.NSClassFromString
import platform.Foundation.NSNumber
import platform.Foundation.NSSelectorFromString
import platform.Foundation.valueForKey
import platform.darwin.NSObject

/**
 * Whether this device reads NFC tags, asked at run time rather than through `platform.CoreNFC`: that import
 * would link CoreNFC into every app that uses this module, whether it reads tags or not.
 */
internal object NfcReader {

    private const val FRAMEWORK: String = "/System/Library/Frameworks/CoreNFC.framework"

    /** `false` where the framework does not exist; `null` when it does and the answer cannot be read. */
    fun isReadingAvailable(): Boolean? {
        if (NSClassFromString("NFCReaderSession") == null) {
            val framework: NSBundle = NSBundle.bundleWithPath(FRAMEWORK) ?: return false
            framework.load()
        }
        return classFlag("NFCReaderSession", "readingAvailable")
    }

    /**
     * The `BOOL` class property [name] of the class [className], by key-value coding; `null` when there is no
     * such class or it does not answer to [name] (checked first: an unknown key raises an exception Kotlin
     * cannot catch).
     */
    fun classFlag(className: String, name: String): Boolean? {
        val type: Any = NSClassFromString(className) ?: return null
        val receiver: NSObject = type as? NSObject ?: return null
        if (!receiver.respondsToSelector(NSSelectorFromString(name))) return null
        return when (val value: Any? = receiver.valueForKey(name)) {
            is NSNumber -> value.boolValue
            is Boolean -> value
            else -> null
        }
    }
}
