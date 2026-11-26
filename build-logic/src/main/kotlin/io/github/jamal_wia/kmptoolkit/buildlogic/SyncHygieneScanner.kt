package io.github.jamal_wia.kmptoolkit.buildlogic

/** One rule of the sync-hygiene scan; see [SyncHygieneScanner] for what each rule looks for. */
internal enum class SyncHygieneRule(val id: String, val advice: String) {
    SH1(
        "SH1",
        "a @Volatile field; use a MutableStateFlow as the cell (value, update, getAndUpdate, compareAndSet), or " +
            "keep it only where no coroutine-level tool fits, with '// low-level-sync: <category> - <reason>' " +
            "on the same line or within the three lines above",
    ),
    SH2(
        "SH2",
        "a read-modify-write (++, --, +=, -=, x = x <op> ...) on a @Volatile, stateCell or accessor-backed cell, in any " +
            "file of the module (qualified access outside the declaring file), loses updates " +
            "under contention; use a MutableStateFlow with update/getAndUpdate (a delegate hides a non-atomic " +
            "get-then-set), or mark an RMW inside a named lock with '// sync-hygiene-ignore: SH2 guarded-by <lock>', or " +
            "a same-named property that is not a cell with '// sync-hygiene-ignore: SH2 not-a-cell <Type>'",
    ),
    SH3(
        "SH3",
        "a low-level primitive (synchronized, ReentrantLock, Atomic*, CountDownLatch, NSLock, Semaphore, ...) in production code; use a " +
            "high-level tool (Mutex, MutableStateFlow, Channel, StateMachineLock) or document why none fits with " +
            "'// low-level-sync: <category> - <reason>' on the same line or within the three lines above",
    ),
}

/** A finding of [SyncHygieneScanner]: [file] is relative to the module's `src/` folder. */
internal data class SyncHygieneViolation(
    val file: String,
    val line: Int,
    val rule: String,
    val message: String,
) {
    override fun toString(): String = "$file:$line: $rule $message"
}

/**
 * The lexical scan behind `checkSyncHygiene`: it reads Kotlin source text and reports low-level
 * synchronisation that the project's rule (high-level coroutine tools first) does not allow without a
 * stated reason. The hits that already exist are recorded in `build-logic/sync-hygiene-baseline.txt`
 * and only a change in a file's count fails the build (see [ratchet]); the baseline can only shrink.
 *
 * Before matching, comments (line, block and KDoc, nested), string literals (plain, raw, with
 * `${...}` templates) and character literals are blanked, so a sentence that mentions `@Volatile`
 * never counts. `import` and `package` lines are skipped. Every source set under `src/<set>/kotlin`
 * is scanned; a set is a TEST set when its folder name is `test` or ends in `Test`.
 *
 * Rules, one hit per occurrence:
 *  - SH1 (every source set): the annotation `@Volatile`, also `@kotlin.concurrent.Volatile`,
 *    `@kotlin.jvm.Volatile`, use-site forms (`@field:Volatile`) and the bracketed form
 *    (`@[JvmField Volatile]`), alone or next to `@JvmField`.
 *  - SH2 (every source set): `x++`, `x--`, `++x`, `--x`, `x += `, `x -= ` and the self-assignment
 *    `x = x <op> ...` (`+ - * / %`), also `x *= `, `/=`, `%=` and the `this.x` forms, on a name declared
 *    `@Volatile` (the declaration may start up to three lines below the annotation) or `by stateCell(`
 *    / `by stateCell<T>(` (the `var` may be up to three lines above the delegate), or declared in the accessor
 *    form (`var x: T get() = xCell.value`, a block getter `get() { return xCell.value }` too, within three
 *    lines of the `var`). The scan is module-wide ([scanModule]): in a file that does not declare the name only
 *    the qualified form `receiver.name` counts; see [scanModule] for the limits.
 *  - SH3 (non-test source sets only): `synchronized(`, `@Synchronized` (qualified and use-site forms),
 *    `ReentrantLock`, `newReentrantLock(`, `ReentrantReadWriteLock`, `StampedLock`, `CyclicBarrier`,
 *    `Phaser`, `AtomicReference|Boolean|Integer|Long|Int` and their `Array` / `FieldUpdater` forms,
 *    `AtomicArray`, `kotlin.concurrent.atomics`, `CountDownLatch`, `java.util.concurrent.Semaphore` (a
 *    bare `Semaphore` only in a file that imports it; kotlinx.coroutines' one is a high-level tool),
 *    also a primitive imported under an alias (`import java.util.concurrent.locks.ReentrantLock as Guard`
 *    counts every use of `Guard`),
 *    `AtomicMarkableReference`, `AtomicStampedReference`, `LongAdder`, `DoubleAdder`, `LongAccumulator`,
 *    `DoubleAccumulator`, and the iOS `NSLock`, `NSRecursiveLock`, `NSCondition(Lock)`,
 *    `pthread_(mutex|rwlock|cond|spin)_*`, `objc_sync_enter`, `os_unfair_lock*`,
 *    `dispatch_semaphore_*` (decision D-8).
 *
 * Suppression markers are read only from real `//` line comments (see [lineCommentsOnly]): a marker or
 * a documentation of the format inside a string, a raw string, a block comment or KDoc is neither.
 * Always with a reason (a malformed one is itself a violation, `SH-SUPPRESSION`):
 *  - SH1 and SH3: `// low-level-sync: <category> - <reason>` on the same line or in one of the three
 *    lines above the hit. Categories: [CATEGORIES].
 *  - SH2: `// sync-hygiene-ignore: SH2 guarded-by <lock>` on the same line or in one of the three
 *    lines above, for a read-modify-write that sits inside the named lock; `// sync-hygiene-ignore: SH2
 *    not-a-cell <Type>` (the receiver's real type) for a same-named property that is not a cell.
 */
internal object SyncHygieneScanner {

    /** Reported when a suppression comment is malformed. */
    const val SUPPRESSION_RULE: String = "SH-SUPPRESSION"

    /** The reasons a low-level primitive may stay (plans/volatile-replacement.md section 1.2). */
    val CATEGORIES: Set<String> =
        setOf("blocking-thread", "native-callback", "shutdown-hook", "hot-path", "non-suspending-spi")

    /** The SH2 suppression kinds: an RMW inside a named lock, or a same-named property that is not a cell. */
    val IGNORE_KINDS: Set<String> = setOf("guarded-by", "not-a-cell")

    /** How many lines above a hit a suppression comment still covers it. */
    const val SUPPRESSION_WINDOW: Int = 3

    private val volatileAnnotation: Regex = Regex(
        """@(?:\w+:)?(?:[\w.]+\.)?Volatile\b|@(?:\w+:)?\[[^\]\n]*\b(?:[\w.]+\.)?Volatile\b[^\]\n]*\]""",
    )
    private val lowLevelPrimitive: Regex = Regex(
        """\bsynchronized\s*\(|@(?:\w+:)?(?:[\w.]+\.)?Synchronized\b|\bReentrantLock\b|\bnewReentrantLock\s*\(|""" +
            """\bAtomic(?:Reference|Boolean|Integer|Long|Int)(?:Array|FieldUpdater)?\b|\bAtomicArray\b|""" +
            """\bkotlin\.concurrent\.atomics\b|\bCountDownLatch\b|""" +
            """\b(?:ReentrantReadWriteLock|StampedLock|CyclicBarrier|Phaser)\b|\bjava\.util\.concurrent\.Semaphore\b|""" +
            """\bNS(?:Recursive)?Lock\b|\bNSCondition(?:Lock)?\b|\bpthread_(?:mutex|rwlock|cond|spin)_\w+|""" +
            """\bos_unfair_lock\w*|\bdispatch_semaphore_\w+|\bobjc_sync_enter\b|""" +
            """\bAtomic(?:Markable|Stamped)Reference\b|\b(?:Long|Double)(?:Adder|Accumulator)\b""",
    )

    /** A bare `Semaphore` counts only in a file that imports the JVM one (kotlinx.coroutines' is a high-level tool). */
    private val bareSemaphore: Regex = Regex("""(?<![\w.])Semaphore\b""")
    private val javaSemaphoreImport: Regex =
        Regex("""^\s*import\s+java\.util\.concurrent\.(?:Semaphore|\*)\s*$""", RegexOption.MULTILINE)
    private val coroutinesSemaphoreImport: Regex =
        Regex("""^\s*import\s+kotlinx\.coroutines\.sync\.(?:Semaphore|\*)\s*$""", RegexOption.MULTILINE)
    private val declaration: Regex = Regex("""\b(?:var|val)\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(\w+)""")
    private val delegatedCell: Regex = Regex("""\bby\s+(?:[\w.]+\.)?stateCell\s*(?:<[^(\n]*>)?\s*\(""")
    private val accessorVar: Regex = Regex("""\bvar\s""")
    private val startsDeclaration: Regex = Regex("""\b(?:var|val|fun)\s""")
    private val accessorGetter: Regex = Regex(
        """\bget\s*\(\s*\)\s*=\s*[\w.]+\.value\b|\bget\s*\(\s*\)\s*\{\s*return\s+[\w.]+\.value\b""",
    )
    private val lowLevelMarker: Regex = Regex("""//\s*low-level-sync:(.*)$""")
    private val lowLevelBody: Regex = Regex("""^\s*([\w-]+)\s+[-–—]\s+(\S.*)$""")
    private val ignoreMarker: Regex = Regex("""//\s*sync-hygiene-ignore:(.*)$""")
    private val importAlias: Regex = Regex("""^\s*import\s+([\w.]+)\s+as\s+(\w+)\s*$""", RegexOption.MULTILINE)
    private val declarationOnly: Regex = Regex("""^\s*(import|package)\s""")
    private val whitespace: Regex = Regex("""\s+""")

    /** Whether a source set (a folder name under `src/`) is a test source set. */
    fun isTestSourceSet(sourceSet: String): Boolean = sourceSet == "test" || sourceSet.endsWith("Test")

    /**
     * Returns [text] with comments, string literals and character literals blanked to spaces. Line
     * breaks are kept, so the result has the same line count and column positions as the input.
     */
    fun stripNonCode(text: String): String = lex(text, keepLineComments = false)

    /**
     * Returns [text] with everything blanked except the `//` line comments that sit in code context: the
     * projection the suppression markers are read from, so a marker inside a string, a raw string, a block
     * comment or KDoc is not a marker. Same line structure as [stripNonCode].
     */
    fun lineCommentsOnly(text: String): String = lex(text, keepLineComments = true)

    private fun lex(text: String, keepLineComments: Boolean): String {
        val out: StringBuilder = StringBuilder(text.length)
        // The context stack: 'c' code (with its brace depth in [depths]), 's' plain string, 'r' raw string.
        val contexts: ArrayDeque<Char> = ArrayDeque()
        val depths: ArrayDeque<Int> = ArrayDeque()
        contexts.addLast('c')
        depths.addLast(0)
        var i: Int = 0
        fun copy(count: Int) {
            repeat(count) { out.append(text[i]); i++ }
        }
        fun blank(count: Int) {
            repeat(count) {
                val c: Char = text[i]
                out.append(if (c == '\n' || c == '\r') c else ' ')
                i++
            }
        }
        // Code characters: kept in the code projection, blanked in the line-comment projection.
        fun code(count: Int) { if (keepLineComments) blank(count) else copy(count) }
        while (i < text.length) {
            val c: Char = text[i]
            when (contexts.last()) {
                'c' -> when {
                    text.startsWith("//", i) -> {
                        while (i < text.length && text[i] != '\n') if (keepLineComments) copy(1) else blank(1)
                    }
                    c == '`' -> {
                        // A backtick identifier (a test name may hold `/*`, a quote or the name of a primitive): its text is a
                        // name, never code, so it is blanked up to the closing backtick.
                        val end: Int = text.indexOf('`', i + 1)
                        val eol: Int = text.indexOf('\n', i + 1).let { if (it < 0) text.length else it }
                        if (end in 0 until eol) blank(end - i + 1) else code(1)
                    }
                    text.startsWith("/*", i) -> {
                        var depth: Int = 0
                        do {
                            when {
                                text.startsWith("/*", i) -> { depth++; blank(2) }
                                text.startsWith("*/", i) -> { depth--; blank(2) }
                                else -> blank(1)
                            }
                        } while (depth > 0 && i < text.length)
                    }
                    text.startsWith("\"\"\"", i) -> {
                        blank(3)
                        contexts.addLast('r')
                    }
                    c == '"' -> {
                        blank(1)
                        contexts.addLast('s')
                    }
                    c == '\'' -> {
                        // A character literal: 'x', '\n', 'ሴ'. Anything else is left alone.
                        val end: Int = if (text.startsWith("'\\", i)) text.indexOf('\'', i + 3) else i + 2
                        if (end in (i + 2)..minOf(text.length - 1, i + 8) && text[end] == '\'') blank(end - i + 1) else code(1)
                    }
                    c == '{' -> {
                        depths[depths.lastIndex] = depths.last() + 1
                        code(1)
                    }
                    c == '}' -> {
                        if (depths.last() == 0 && contexts.size > 1) {
                            // The end of a `${ ... }` template: back to the string that opened it.
                            contexts.removeLast(); depths.removeLast()
                            blank(1)
                        } else {
                            depths[depths.lastIndex] = depths.last() - 1
                            code(1)
                        }
                    }
                    else -> code(1)
                }
                's' -> when {
                    c == '\\' -> blank(minOf(2, text.length - i))
                    c == '"' -> { blank(1); contexts.removeLast() }
                    text.startsWith("\${", i) -> { blank(2); contexts.addLast('c'); depths.addLast(0) }
                    c == '\n' -> { copy(1); contexts.removeLast() } // unterminated: recover at the line end
                    else -> blank(1)
                }
                else -> when {
                    text.startsWith("\"\"\"", i) -> {
                        // A raw string ends at the LAST quote of a run: `"""say "hi""""` holds `say "hi"`.
                        var run: Int = 0
                        while (i + run < text.length && text[i + run] == '"') run++
                        blank(run)
                        contexts.removeLast()
                    }
                    text.startsWith("\${", i) -> { blank(2); contexts.addLast('c'); depths.addLast(0) }
                    else -> blank(1)
                }
            }
        }
        return out.toString()
    }

    /**
     * Scans one file and returns every hit that is not suppressed, plus malformed suppressions.
     * [relativePath] is relative to the module's `src/` folder with `/` separators
     * (`commonTest/kotlin/pkg/File.kt`); its first segment is the source set.
     */
    fun scan(relativePath: String, text: String): List<SyncHygieneViolation> =
        scanModule(listOf(relativePath to text))

    /**
     * Scans every file of ONE module (each pair is a path relative to the module's `src/` folder and the file text)
     * in two passes. Pass 1 builds one registry of cell-backed names from all files: `@Volatile` fields, names
     * declared `by stateCell(` and the accessor form (`var x: T get() = xCell.value; set(v) { xCell.value = v }`).
     * Pass 2 checks every file against it: in a declaring file any use of the name counts, in any other file of the
     * module only the qualified form (`receiver.name`) does, never a bare name or `this.name`. Limits a lexical scan
     * cannot see: an implicit receiver (`with(fake) { clock++ }`) in another file, and a read-modify-write written as
     * a call (`x = maxOf(x, y)`, `x = x.plus(1)`); the reviewer covers those (correction 16: no delegate or accessor
     * on a counter). Modules are isolated: call this once per module.
     */
    fun scanModule(files: List<Pair<String, String>>): List<SyncHygieneViolation> {
        val scans: List<FileScan> = files.map { (path, text) -> analyze(path, text) }
        val declaredIn: MutableMap<String, MutableSet<String>> = linkedMapOf()
        for (scan in scans) for (name in scan.names) declaredIn.getOrPut(name) { linkedSetOf() } += scan.path
        val found: MutableList<SyncHygieneViolation> = mutableListOf()
        for (scan in scans) {
            found += scan.found
            for ((name, declaringFiles) in declaredIn) {
                val n: String = Regex.escape(name)
                val regex: Regex = if (scan.path in declaringFiles) {
                    Regex(
                        """(?<![\w$])(?:this\.)?$n\s*(?:\+\+|--|[-+*/%]=)|(?:\+\+|--)\s*(?:this\.)?$n(?![\w$])|""" +
                            """(?<![\w$])(?:this\.)?$n\s*=\s*(?:this\.)?$n(?![\w$])\s*[-+*/%](?!=)""",
                    )
                } else {
                    Regex(
                        """(?:(?<![\w$])(?!this\.)[\w$]+|[)\]])\??\.$n\s*(?:\+\+|--|[-+*/%]=)|""" +
                            """(?:\+\+|--)\s*(?:(?!this\.)[\w$]+|[)\]])\.$n(?![\w$])|""" +
                            """(?<![\w$])(?!this\.)([\w$]+)\.$n\s*=\s*\1\.$n(?![\w$])\s*[-+*/%](?!=)""",
                    )
                }
                scan.codeLines.forEachIndexed { index, line ->
                    if (line.isNotEmpty() && regex.containsMatchIn(line) && !scan.covered(scan.sh2Ignore, index)) {
                        found += SyncHygieneViolation(scan.path, index + 1, SyncHygieneRule.SH2.id, SyncHygieneRule.SH2.advice)
                    }
                }
            }
        }
        return found.sortedWith(compareBy({ it.file }, { it.line }, { it.rule }))
    }

    /** Pass 1 result of one file: its hits so far, the lines pass 2 reads and the cell-backed names it declares. */
    private class FileScan(
        val path: String,
        val found: List<SyncHygieneViolation>,
        val codeLines: List<String>,
        val sh2Ignore: BooleanArray,
        val names: Set<String>,
    ) {
        fun covered(flags: BooleanArray, index: Int): Boolean =
            (maxOf(0, index - SUPPRESSION_WINDOW)..index).any { flags[it] }
    }

    private fun analyze(relativePath: String, text: String): FileScan {
        val test: Boolean = isTestSourceSet(relativePath.substringBefore('/'))
        val markerLines: List<String> = lineCommentsOnly(text).lines()
        val strippedLines: List<String> = stripNonCode(text).lines()
        val codeLines: List<String> = strippedLines.map { if (declarationOnly.containsMatchIn(it)) "" else it }
        // Declarations that bring the JVM Semaphore into scope are imports, which codeLines skip.
        val strippedText: String = strippedLines.joinToString("\n")
        // An alias of a low-level primitive (the qualified name is matched by the same vocabulary).
        val primitiveAliases: List<Regex> = importAlias.findAll(strippedText)
            .filter { lowLevelPrimitive.containsMatchIn(it.groupValues[1]) }
            .map { Regex("""(?<![\w.])${Regex.escape(it.groupValues[2])}\b""") }.toList()
        val jvmSemaphore: Boolean =
            javaSemaphoreImport.containsMatchIn(strippedText) && !coroutinesSemaphoreImport.containsMatchIn(strippedText)
        val found: MutableList<SyncHygieneViolation> = mutableListOf()

        val lowLevel: BooleanArray = BooleanArray(markerLines.size)
        val sh2Ignore: BooleanArray = BooleanArray(markerLines.size)
        markerLines.forEachIndexed { index, line ->
            lowLevelMarker.find(line)?.let { match ->
                if (lowLevelBody.find(match.groupValues[1])?.groupValues?.get(1) in CATEGORIES) {
                    lowLevel[index] = true
                } else {
                    found += SyncHygieneViolation(
                        relativePath, index + 1, SUPPRESSION_RULE,
                        "low-level-sync must read '// low-level-sync: <category> - <reason>' with a category of " +
                            "${CATEGORIES.joinToString(" | ")} and a reason text",
                    )
                }
            }
            ignoreMarker.find(line)?.let { match ->
                val parts: List<String> = match.groupValues[1].trim().split(whitespace)
                if (parts.size >= 3 && parts[0] == "SH2" && parts[1] in IGNORE_KINDS) {
                    sh2Ignore[index] = true
                } else {
                    found += SyncHygieneViolation(
                        relativePath, index + 1, SUPPRESSION_RULE,
                        "sync-hygiene-ignore must read '// sync-hygiene-ignore: SH2 guarded-by <lock>' or " +
                            "'// sync-hygiene-ignore: SH2 not-a-cell <Type>'",
                    )
                }
            }
        }
        fun covered(flags: BooleanArray, index: Int): Boolean =
            (maxOf(0, index - SUPPRESSION_WINDOW)..index).any { flags[it] }

        fun hit(rule: SyncHygieneRule, index: Int) {
            found += SyncHygieneViolation(relativePath, index + 1, rule.id, rule.advice)
        }

        val volatileNames: MutableSet<String> = linkedSetOf()
        codeLines.forEachIndexed { index, line ->
            if (line.isEmpty()) return@forEachIndexed
            for (match in volatileAnnotation.findAll(line)) {
                if (!covered(lowLevel, index)) hit(SyncHygieneRule.SH1, index)
                // The declared name: on the same line after the annotation, else within the next three lines.
                var name: String? = declaration.find(line, match.range.last + 1)?.groupValues?.get(1)
                var next: Int = index + 1
                while (name == null && next < minOf(codeLines.size, index + 4)) {
                    name = declaration.find(codeLines[next])?.groupValues?.get(1)
                    next++
                }
                if (name != null) volatileNames += name
            }
            delegatedCell.find(line)?.let { cell ->
                // The name: `var|val <name>` before the delegate on this line, else on one of the three lines above.
                var name: String? = lastDeclaredName(line.substring(0, cell.range.first))
                var above: Int = index - 1
                while (name == null && above >= maxOf(0, index - SUPPRESSION_WINDOW)) {
                    name = lastDeclaredName(codeLines[above])
                    above--
                }
                if (name != null) volatileNames += name
            }
            if (accessorVar.containsMatchIn(line)) {
                // Accessor form: a `var` whose getter (this line or one of the next three) reads `<cell>.value`.
                var end: Int = index
                while (end < minOf(codeLines.size - 1, index + SUPPRESSION_WINDOW) && !startsDeclaration.containsMatchIn(codeLines[end + 1])) end++
                val span: String = codeLines.subList(index, end + 1).joinToString(" ")
                if (accessorGetter.containsMatchIn(span)) {
                    declaration.find(line, accessorVar.find(line)!!.range.first)?.groupValues?.get(1)?.let { volatileNames += it }
                }
            }
            if (!test) {
                val primitives: Int = lowLevelPrimitive.findAll(line).count() +
                    (if (jvmSemaphore) bareSemaphore.findAll(line).count() else 0) +
                    primitiveAliases.sumOf { it.findAll(line).count() }
                repeat(primitives) {
                    if (!covered(lowLevel, index)) hit(SyncHygieneRule.SH3, index)
                }
            }
        }
        return FileScan(relativePath, found, codeLines, sh2Ignore, volatileNames)
    }

    /** The name of the LAST `var|val` declared in [code], or null. */
    private fun lastDeclaredName(code: String): String? =
        declaration.findAll(code).lastOrNull()?.groupValues?.get(1)

    /** The baseline key of one counted hit: `<path relative to the repository>:<rule>`. */
    fun key(modulePath: String, file: String, rule: String): String = "$modulePath/src/$file:$rule"

    /**
     * Counts the baselined hits (everything except [SUPPRESSION_RULE], which is never baselined) as
     * `key -> count`, in key order.
     */
    fun counts(modulePath: String, violations: List<SyncHygieneViolation>): Map<String, Int> =
        violations.filter { it.rule != SUPPRESSION_RULE }
            .groupingBy { key(modulePath, it.file, it.rule) }.eachCount().toSortedMap()

    /** One baseline line per counted key, in the format `<key>:<count>`. */
    fun baselineLines(counts: Map<String, Int>): List<String> = counts.map { (key, n) -> "$key:$n" }

    /**
     * Parses baseline text (`<module>/src/<path>:<rule>:<count>`, one per line; blank lines and `#`
     * comments allowed) into `key -> count`. A malformed line is returned in the second member.
     */
    fun parseBaseline(text: String): Pair<Map<String, Int>, List<String>> {
        val map: MutableMap<String, Int> = linkedMapOf()
        val bad: MutableList<String> = mutableListOf()
        text.lines().forEachIndexed { index, raw ->
            val line: String = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val count: Int? = line.substringAfterLast(':', "").toIntOrNull()
            val rest: String = line.substringBeforeLast(':')
            val rule: String = rest.substringAfterLast(':', "")
            if (count == null || count < 1 || SyncHygieneRule.entries.none { it.id == rule } || "/src/" !in rest) {
                bad += "baseline line ${index + 1} is malformed: '$line'"
            } else if (map.put(rest, count) != null) {
                bad += "baseline line ${index + 1} repeats '$rest'"
            }
        }
        return map to bad
    }

    /**
     * The ratchet: compares this module's [counts] with its slice of the [baseline] and returns one
     * problem per difference. A count ABOVE the baseline is a new hit (fix it or document it); a count
     * BELOW it means the file improved, so its baseline line must be lowered or removed in the same
     * commit. The baseline can only shrink.
     */
    fun ratchet(
        modulePath: String,
        counts: Map<String, Int>,
        baseline: Map<String, Int>,
        violations: List<SyncHygieneViolation>,
    ): List<String> {
        val prefix: String = "$modulePath/src/"
        val mine: Map<String, Int> = baseline.filterKeys { it.startsWith(prefix) }
        val problems: MutableList<String> = mutableListOf()
        for (key in (counts.keys + mine.keys).toSortedSet()) {
            val now: Int = counts[key] ?: 0
            val was: Int = mine[key] ?: 0
            if (now == was) continue
            val file: String = key.removePrefix(prefix).substringBeforeLast(':')
            val rule: String = key.substringAfterLast(':')
            if (now > was) {
                val lines: String = violations.filter { it.file == file && it.rule == rule }
                    .joinToString(", ") { it.line.toString() }
                problems += "$key: $now hit(s), baseline allows $was (lines $lines): fix the new hit or document it; " +
                    "the baseline may never go up. ${SyncHygieneRule.valueOf(rule).advice}"
            } else {
                val fix: String = if (now == 0) "remove its baseline line" else "lower its baseline line to $key:$now"
                problems += "$key: $now hit(s), baseline says $was: the file improved, $fix in the same commit"
            }
        }
        return problems
    }
}
