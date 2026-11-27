package io.github.jamal_wia.kmptoolkit.video.player.javafx

import java.io.File

/**
 * Entry point of a child JVM for [CrashTolerantChildAdversarialTest]: on the first start (no marker file yet) it
 * writes an `hs_err` log of its own pid naming CoreVideo as the problematic frame and halts with 137, the way
 * the known crash ends a JVM under the OnError flag; on the next start it prints a result and exits 0. With
 * the argument `other` its fake log names a different frame, with `always` it never stops crashing, and with `nolog` it halts with 137 and writes no log at all.
 *
 * The SIGTRAP form (exit 133, a ReportCrash `.ips` and no hs_err): the modes `trap` (a fake report of its own pid with the known
 * stack, written into the directory of `args[2]`, then a clean second start), `trapalways`, `trapother` (another stack),
 * `trapotherpid` (the known stack of another pid), `trapstale` (the known stack, a file time of 1970) and `trapnoreport`
 * (exit 133 and no report at all).
 */
internal object CrashRetryMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val marker = File(args[0])
        val mode: String = args.getOrElse(1) { "once" }
        if (mode == "nolog") {
            Runtime.getRuntime().halt(137)
        }
        if (mode.startsWith("trap")) {
            // The SIGTRAP form: exit 133 and no hs_err; ReportCrash's .ips (here a fake one in the directory of args[2]) is the only trace.
            if (mode == "trapnoreport" || (mode != "trapalways" && marker.exists())) {
                if (mode == "trapnoreport") Runtime.getRuntime().halt(133)
                println("RESULT survived=true")
                return
            }
            marker.writeText("crashed")
            val pid: Long = ProcessHandle.current().pid()
            val stack: List<String> = if (mode == "trapother") listOf("__CF_IS_OBJC", "CFRetain", "SomethingElse") else KNOWN_TRAP_STACK
            val file = File(args[2], "java-fake-$pid.ips")
            file.writeText(fakeCrashReport(if (mode == "trapotherpid") pid + 1 else pid, faultingSymbols = stack))
            // An old report: the same content with a file time long before the start of the child.
            if (mode == "trapstale") file.setLastModified(0L)
            Runtime.getRuntime().halt(133)
        }
        if (mode == "always" || !marker.exists()) {
            marker.writeText("crashed")
            val frame: String = if (mode == "other") "V  [libjvm.dylib+0x1]  SomethingElse::run()+0x10" else "C  [CoreVideo+0x23b0]  CVHWTime::reset()+0x40"
            val dir = File(System.getProperty(HS_ERR_DIR_PROPERTY) ?: error("no hs_err directory"))
            dir.mkdirs()
            File(dir, "hs_err_pid${ProcessHandle.current().pid()}.log").writeText("# A fatal error (fake)\n#\n# Problematic frame:\n# $frame\n")
            Runtime.getRuntime().halt(137)
        }
        println("RESULT survived=true")
    }
}
