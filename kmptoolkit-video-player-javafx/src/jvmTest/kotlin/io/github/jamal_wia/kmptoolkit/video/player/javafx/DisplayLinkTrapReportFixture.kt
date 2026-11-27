package io.github.jamal_wia.kmptoolkit.video.player.javafx

/**
 * The text of a ReportCrash `.ips` report (a one-line header and a pretty-printed JSON body, the way macOS writes it) for a
 * process [pid] that died with [exceptionType] / [signal], for the tests of [isKnownDisplayLinkTrapReport] and of the retry
 * of a child JVM. Only the keys the recogniser reads are real; the rest is the shape of a report.
 *
 * The body has two threads. [faultingThread] names the one that crashed (0 or 1); its stack is [faultingSymbols], the other
 * thread's is [otherSymbols] (an idle Java thread by default).
 */
internal fun fakeCrashReport(
    pid: Long,
    exceptionType: String = "EXC_BREAKPOINT",
    signal: String = "SIGTRAP",
    faultingThread: Int = 1,
    faultingSymbols: List<String> = KNOWN_TRAP_STACK,
    otherSymbols: List<String> = listOf("__psynch_cvwait", "_pthread_cond_wait", "os::PlatformEvent::park()", "Thread::call_run()"),
): String {
    fun frames(symbols: List<String>): String = symbols.joinToString(",\n") { """        {"imageOffset" : 4096, "symbol" : "$it", "symbolLocation" : 12, "imageIndex" : 3}""" }
    val stacks: List<List<String>> = if (faultingThread == 0) listOf(faultingSymbols, otherSymbols) else listOf(otherSymbols, faultingSymbols)
    val threads: String = stacks.mapIndexed { index: Int, symbols: List<String> ->
        """    {
      "id" : ${1000 + index},
      ${if (index == faultingThread) """"triggered" : true,""" else """"queue" : "idle","""}
      "frames" : [
${frames(symbols)}
      ]
    }"""
    }.joinToString(",\n")
    return """{"app_name":"java","bug_type":"309","name":"java"}
{
  "procName" : "java",
  "pid" : $pid,
  "parentPid" : 1,
  "exception" : {"codes" : "0x0000000000000001, 0x0000000185634294", "rawCodes" : [1,6532842132], "type" : "$exceptionType", "signal" : "$signal"},
  "faultingThread" : $faultingThread,
  "threads" : [
$threads
  ]
}
"""
}

/** The faulting stack of the known crash: `CFGetTypeID` under `CVDisplayLinkStart`, on a libdispatch worker. */
internal val KNOWN_TRAP_STACK: List<String> = listOf(
    "__CF_IS_OBJC",
    "CFGetTypeID",
    "_getCVDisplayLink(__CVDisplayLink*)",
    "CVDisplayLinkStart",
    "AVPerformDelegateCallbackSynchronouslyForDelegateStorageIfCurrentDelegateQueueIsQueueElseDispatchToCurrentDelegateQueue",
    "_dispatch_call_block_and_release",
    "_dispatch_client_callout",
    "_dispatch_lane_serial_drain",
)
