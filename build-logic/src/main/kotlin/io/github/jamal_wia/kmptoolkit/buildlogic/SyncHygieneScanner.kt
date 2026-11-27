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
 * `${...}` templates, also multi-dollar strings: in `$$"..."` only `$${` is a template) and character
 * literals are blanked, so a sentence that mentions `@Volatile` never counts. A backtick-quoted name is
 * blanked too (a test name such as ``fun `clock++ works`()``), except one whose content is a plain
 * identifier (``var `object` by stateCell(0)``, ``f.`object` += 1``): that is the only spelling of a keyword-named
 * property, so it is code. `import` and `package` lines are skipped. Every source set under `src/<set>/kotlin`
 * is scanned; a set is a TEST set when its folder name is `test` or ends in `Test`.
 *
 * Rules, one hit per occurrence:
 *  - SH1 (every source set): the annotation `@Volatile`, also `@kotlin.concurrent.Volatile`,
 *    `@kotlin.jvm.Volatile`, use-site forms (`@field:Volatile`), the bracketed form
 *    (`@[JvmField Volatile]`, which may span lines), alone or next to `@JvmField`, and an import alias of it
 *    (`import kotlin.concurrent.Volatile as Vol` counts every `@Vol`).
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
 *    counts every use of `Guard`; the kotlin `synchronized` and `Synchronized` too), `synchronized<T>(`
 *    with a type argument, and one hit for a qualified `kotlin.concurrent.atomics.AtomicInt`,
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
 *    not-a-cell <Type>` (the receiver's real type, a type name) for a same-named property that is not a cell: it
 *    covers ONLY its own line (a trailing marker) or the next code line, and a marker that covers no hit is itself
 *    a violation (stale).
 */
internal object SyncHygieneScanner {

    /** Reported when a suppression comment is malformed. */
    const val SUPPRESSION_RULE: String = "SH-SUPPRESSION"

    /** The reasons a low-level primitive may stay (plans/volatile-replacement.md section 1.2). */
    val CATEGORIES: Set<String> =
        setOf("blocking-thread", "native-callback", "shutdown-hook", "hot-path", "non-suspending-spi")

    /** How many lines above a hit a suppression comment still covers it. */
    const val SUPPRESSION_WINDOW: Int = 3

    /**
     * The annotation `@Volatile` for the names in [names] (`Volatile` plus any import alias of it): plain, qualified,
     * use-site (`@field:Volatile`) and the bracketed form, which may span lines (`@[JvmField\n Volatile]`), so it is
     * matched on the whole text of a file, not per line. `(?U)`: identifiers may hold non-ASCII letters.
     */
    private fun volatileAnnotationFor(names: List<String>): Regex {
        val alt: String = names.joinToString("|") { Regex.escape(it) }
        return Regex(
            """(?U)@(?:\w+:)?(?:[\w.]+\.)?(?:$alt)\b|@(?:\w+:)?\[[^\]]*\b(?:[\w.]+\.)?(?:$alt)\b[^\]]*\]""",
        )
    }
    private val volatileAnnotation: Regex = volatileAnnotationFor(listOf("Volatile"))
    private val lowLevelPrimitive: Regex = Regex(
        """(?U)\bsynchronized\s*(?:<[^()\n]*>\s*)?\(|@(?:\w+:)?(?:[\w.]+\.)?Synchronized\b|\bReentrantLock\b|""" +
            """\bnewReentrantLock\s*\(|""" +
            """\bAtomic(?:Reference|Boolean|Integer|Long|Int)(?:Array|FieldUpdater)?\b|\bAtomicArray\b|""" +
            """\bkotlin\.concurrent\.atomics(?:\.\w+)?\b|\bCountDownLatch\b|""" +
            """\b(?:ReentrantReadWriteLock|StampedLock|CyclicBarrier|Phaser)\b|\bjava\.util\.concurrent\.Semaphore\b|""" +
            """\bNS(?:Recursive)?Lock\b|\bNSCondition(?:Lock)?\b|\bpthread_(?:mutex|rwlock|cond|spin)_\w+|""" +
            """\bos_unfair_lock\w*|\bdispatch_semaphore_\w+|\bobjc_sync_enter\b|""" +
            """\bAtomic(?:Markable|Stamped)Reference\b|\b(?:Long|Double)(?:Adder|Accumulator)\b""",
    )

    /** A bare `Semaphore` counts only in a file that imports the JVM one (kotlinx.coroutines' is a high-level tool). */
    private val bareSemaphore: Regex = Regex("""(?U)(?<![\w.])Semaphore\b""")
    private val javaSemaphoreImport: Regex =
        Regex("""^\s*import\s+java\.util\.concurrent\.(?:Semaphore|\*)\s*;?\s*$""", RegexOption.MULTILINE)
    private val coroutinesSemaphoreImport: Regex =
        Regex("""^\s*import\s+kotlinx\.coroutines\.sync\.(?:Semaphore|\*)\s*;?\s*$""", RegexOption.MULTILINE)
    private val declaration: Regex = Regex("""(?U)\b(?:var|val)\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(\w+)""")
    private val declarationKeyword: Regex = Regex("""\b(?:var|val)\b""")
    private val declarationKeywordAtEnd: Regex = Regex("""\b(?:val|var)$""")
    /** `by` may be followed by a line break before `stateCell(`; matched on the whole text of a file. */
    private val delegatedCell: Regex = Regex("""(?U)\bby\s+(?:[\w.]+\.)?stateCell\s*(?:<[^(\n]*>)?\s*\(""")
    private val accessorVar: Regex = Regex("""\bvar\s""")
    /** A line that STARTS a declaration (after modifiers and annotations), so a `val` inside a setter body does not. */
    private val startsDeclaration: Regex = Regex(
        """^\s*(?:(?:private|public|internal|protected|override|open|abstract|final|lateinit|const|inline|suspend|""" +
            """operator|infix|tailrec|external|actual|expect|data|@[\w:.]+(?:\([^)]*\))?)\s+)*(?:var|val|fun)\s""",
    )
    private val accessorGetter: Regex = Regex(
        """\bget\s*\(\s*\)\s*(?::\s*[^={]+?)?\s*=\s*\(?\s*[\w.]+\.value\b|""" +
            """\bget\s*\(\s*\)\s*(?::\s*[^={]+?)?\s*\{\s*return\s+\(?\s*[\w.]+\.value\b""",
    )
    /** The `<Type>` of a `not-a-cell` marker: a type name, not any token. */
    private val typeName: Regex = Regex("""[A-Z][\w.]*""")

    /**
     * A receiver chain is followed at most this many segments deep: the group loop of a regex recurses per
     * iteration, so an unbounded chain (generated code, thousands of dots on one line) overflows the stack.
     */
    private const val MAX_CHAIN_SEGMENTS: Int = 128
    private const val SEG: String = """[\w$]+(?:\([^()]*\))?(?:\[[^\]]*\]){0,32}(?:!!)?"""
    /** A whole receiver chain: `a`, `a.b`, `f().b`, `xs[0].b`, `a!!.b`; no capturing group inside. */
    private const val CHAIN: String = """$SEG(?:\??\.$SEG){0,$MAX_CHAIN_SEGMENTS}"""
    /** A backtick token whose content is a plain identifier is code (a keyword-named property); a test name is not. */
    private val plainIdentifier: Regex = Regex("""[\p{L}_][\p{L}\p{N}_$]*""")
    private val kotlinVolatileTarget: Regex = Regex("""^kotlin\.(?:[\w.]+\.)?Volatile$""")
    private val kotlinSynchronizedTarget: Regex = Regex("""^kotlin\.(?:[\w.]+\.)?(?:synchronized|Synchronized)$""")
    private val lowLevelMarker: Regex = Regex("""//\s*low-level-sync:(.*)$""")
    private val lowLevelBody: Regex = Regex("""^\s*([\w-]+)\s+[-–—]\s+(\S.*)$""")
    private val ignoreMarker: Regex = Regex("""//\s*sync-hygiene-ignore:(.*)$""")
    private val importAlias: Regex = Regex("""^\s*import\s+([\w.]+)\s+as\s+(\w+)\s*;?\s*$""", RegexOption.MULTILINE)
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
        // Parallel to [contexts]: the `$` count of a string's multi-dollar prefix (`$$"..."` is 2), 0 for code.
        val dollars: ArrayDeque<Int> = ArrayDeque()
        contexts.addLast('c')
        depths.addLast(0)
        dollars.addLast(0)
        fun dollarPrefix(at: Int): Int {
            var n: Int = 0
            while (at - n - 1 >= 0 && text[at - n - 1] == '$') n++
            return n
        }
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
        // A `$` run inside a string. In a string with an n-dollar prefix (n >= 1) a template starts with exactly the LAST n
        // dollars of a run followed by `{`; any other `$` is literal text (`$$"..."` makes a lone `${` a literal).
        fun stringDollar() {
            var run: Int = 0
            while (i + run < text.length && text[i + run] == '$') run++
            val n: Int = maxOf(1, dollars.last())
            if (run >= n && i + run < text.length && text[i + run] == '{') {
                blank(run + 1)
                contexts.addLast('c'); depths.addLast(0); dollars.addLast(0)
            } else {
                blank(run)
            }
        }
        while (i < text.length) {
            val c: Char = text[i]
            when (contexts.last()) {
                'c' -> when {
                    text.startsWith("//", i) -> {
                        while (i < text.length && text[i] != '\n') if (keepLineComments) copy(1) else blank(1)
                    }
                    c == '`' -> {
                        // A backtick identifier. A test name (it holds a space, `/*`, a quote or the name of a primitive) is a
                        // name, never code, so it is blanked up to the closing backtick. One whose content is a plain
                        // identifier (`object`, `in`: the only spelling of a keyword-named property) is code: only the
                        // two backticks are blanked, so a declaration or an RMW on it is seen.
                        val end: Int = text.indexOf('`', i + 1)
                        val eol: Int = text.indexOf('\n', i + 1).let { if (it < 0) text.length else it }
                        if (end in 0 until eol) {
                            if (plainIdentifier.matches(text.substring(i + 1, end))) {
                                blank(1); code(end - i); blank(1)
                            } else {
                                blank(end - i + 1)
                            }
                        } else code(1)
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
                        val n: Int = dollarPrefix(i)
                        blank(3)
                        contexts.addLast('r'); dollars.addLast(n)
                    }
                    c == '"' -> {
                        val n: Int = dollarPrefix(i)
                        blank(1)
                        contexts.addLast('s'); dollars.addLast(n)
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
                            contexts.removeLast(); depths.removeLast(); dollars.removeLast()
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
                    c == '"' -> { blank(1); contexts.removeLast(); dollars.removeLast() }
                    c == '$' -> stringDollar()
                    c == '\n' -> { copy(1); contexts.removeLast(); dollars.removeLast() } // unterminated: recover at the line end
                    else -> blank(1)
                }
                else -> when {
                    text.startsWith("\"\"\"", i) -> {
                        // A raw string ends at the LAST quote of a run: `"""say "hi""""` holds `say "hi"`.
                        var run: Int = 0
                        while (i + run < text.length && text[i + run] == '"') run++
                        blank(run)
                        contexts.removeLast(); dollars.removeLast()
                    }
                    c == '$' -> stringDollar()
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
     * module only the qualified form (`receiver.name`, any receiver chain: `a.b`, `f()`, `xs[0]`, `a!!`, `run { a }`, a
     * receiver on the previous line) does, never a bare name or `this.name`; a declaring file gets both forms.
     * A statement broken over lines (a line ending in `=`, `(` or `.`, or the next one starting with `.` / `?.`, up to
     * four lines) is read as one and reported on its first line. A named argument (`copy(count = count + 1)`) and
     * an initialiser (`val count = count + 1`) assign nothing and are not self-assignments. A `not-a-cell` marker
     * names ONE foreign type, so it covers a line that holds exactly one candidate statement; on a line with several
     * the statements stay hits and the marker is reported as ambiguous.
     * Limits a lexical scan cannot see: an implicit receiver (`with(fake) { clock++ }`, `apply`) in another file, a
     * read-modify-write written as a call (`x = maxOf(x, y)`, `x = x.plus(1)`, `x = x.let { ... }`), a self-assignment
     * with the name second (`x = 1 + x`), a backtick-quoted name that is not a plain identifier, a receiver chain of
     * more than [MAX_CHAIN_SEGMENTS] segments in the prefix or self-assignment forms, a read-modify-write in another
     * module (modules are scanned one at a time, so only a property of this module's main code can be reached that way:
     * the accessor-form knobs of a published `-testing` fake, which are consumer test API driven from one test thread;
     * a `stateCell` never leaves its module, because `test-support` is a test-only dependency and test source sets are
     * invisible to other modules), and a wrong `<Type>` in a `not-a-cell` marker; the reviewer covers those
     * (correction 16: no delegate or accessor on a counter). Modules are isolated: call this once per module.
     */
    fun scanModule(files: List<Pair<String, String>>): List<SyncHygieneViolation> {
        val scans: List<FileScan> = files.map { (path, text) -> analyze(path, text) }
        val declaredIn: MutableMap<String, MutableSet<String>> = linkedMapOf()
        for (scan in scans) for (name in scan.names) declaredIn.getOrPut(name) { linkedSetOf() } += scan.path
        val found: MutableList<SyncHygieneViolation> = mutableListOf()
        for (scan in scans) {
            found += scan.found
            val usedMarkers: MutableSet<Int> = linkedSetOf()
            // Statement starts per physical line (matches inside one line) and per continuation chain (matches that begin
            // on the first line of a statement broken over several lines).
            val single: Array<MutableSet<Int>?> = arrayOfNulls(scan.codeLines.size)
            val chained: MutableMap<Int, MutableList<Pair<Int, Int>>> = sortedMapOf()
            for ((name, declaringFiles) in declaredIn) {
                val n: String = Regex.escape(name)
                val noThis: String = """(?!this\.$n(?![\w$]))"""
                // Qualified forms: any receiver chain; `this.name` alone is a different class when outside the declaring file.
                val qualifiedDirect: String =
                    """(?:(?<![\w$])(?!this\.$n(?![\w$]))[\w$]+|[)\]}]|!!)\??\s*\.\s*$n\s*(?:\+\+|--|[-+*/%]=)|""" +
                        """(?:\+\+|--)\s*$noThis(?:$CHAIN)\s*\.\s*$n(?![\w$])|""" +
                        """^\s*\??\.\s*$n\s*(?:\+\+|--|[-+*/%]=)"""
                // The left boundary excludes `.`: the captured chain is the WHOLE left chain, never a suffix of it.
                val qualifiedSelf: String =
                    """(?<![\w$.])$noThis($CHAIN)\s*\.\s*$n\s*=\s*\(*\s*\1\s*\.\s*$n(?![\w$])\s*\)*\s*[-+*/%](?!=)"""
                val bareDirect: String =
                    """(?<![\w$])(?:this\.)?$n\s*(?:\+\+|--|[-+*/%]=)|(?:\+\+|--)\s*(?:this\.)?$n(?![\w$])"""
                val bareSelf: String =
                    """(?<![\w$])(?:this\.)?$n\s*=\s*\(*\s*(?:this\.)?$n(?![\w$])\s*\)*\s*[-+*/%](?!=)"""
                // A declaring file gets the union of the bare and the qualified forms.
                val direct: Regex = Regex(
                    "(?U)" + if (scan.path in declaringFiles) "$bareDirect|$qualifiedDirect" else qualifiedDirect,
                )
                val self: Regex = Regex(
                    "(?U)" + if (scan.path in declaringFiles) "$bareSelf|$qualifiedSelf" else qualifiedSelf,
                )
                scan.codeLines.forEachIndexed { index, line ->
                    if (line.isEmpty()) return@forEachIndexed
                    for (range in statementMatches(direct, self, line, scan.opensArguments[index])) {
                        (single[index] ?: linkedSetOf<Int>().also { single[index] = it }) += range.first
                    }
                }
                for (merged in scan.merged) {
                    for (range in statementMatches(direct, self, merged.text, scan.opensArguments[merged.start])) {
                        if (range.first >= merged.ends[0]) continue
                        chained.getOrPut(merged.start) { mutableListOf() } += range.first to merged.lineOfOffset(range.last)
                    }
                }
            }
            // One hit per statement: a statement inside one line first; a continuation chain only when none of its lines
            // already holds a hit (`a\n    .clock++` is reported on the `.clock++` line, as before).
            val claimed: BooleanArray = BooleanArray(scan.codeLines.size)
            val hits: MutableList<Triple<Int, Int, Int>> = mutableListOf() // first line, last line, statements on it
            single.forEachIndexed { index, starts ->
                if (starts != null) { claimed[index] = true; hits += Triple(index, index, starts.size) }
            }
            for ((start, list) in chained) {
                val last: Int = list.maxOf { it.second }
                if ((start..last).any { claimed[it] }) continue
                for (k in start..last) claimed[k] = true
                hits += Triple(start, last, list.map { it.first }.toSet().size)
            }
            for ((first, last, statements) in hits.sortedBy { it.first }) {
                if ((first..last).any { scan.covered(scan.sh2Ignore, it) }) continue
                val marker: Pair<Int, Int>? = scan.notACell.firstOrNull { it.second in first..last }
                if (marker != null) usedMarkers += marker.first
                if (marker == null || statements > 1) {
                    found += SyncHygieneViolation(scan.path, first + 1, SyncHygieneRule.SH2.id, SyncHygieneRule.SH2.advice)
                }
                if (marker != null && statements > 1) {
                    // A trailing marker names ONE foreign type, so it cannot vouch for a line that holds several statements.
                    found += SyncHygieneViolation(
                        scan.path, marker.first + 1, SUPPRESSION_RULE,
                        "ambiguous not-a-cell marker: the line it covers holds $statements read-modify-write candidates; " +
                            "put each on its own line and mark only the one that is not a cell",
                    )
                }
            }
            // A not-a-cell marker that covers no hit is stale: it would silently cover a real hit added later.
            for ((markerLine, _) in scan.notACell) {
                if (markerLine !in usedMarkers) {
                    found += SyncHygieneViolation(
                        scan.path, markerLine + 1, SUPPRESSION_RULE,
                        "stale not-a-cell marker: the line it covers has no SH2 hit; remove it",
                    )
                }
            }
        }
        return found.sortedWith(compareBy({ it.file }, { it.line }, { it.rule }))
    }

    /**
     * The read-modify-write statements of [text] for one cell name: every [direct] match and every [self] match that
     * is not a named argument (`copy(count = count + 1)`) or a declaration initialiser (`val count = count + 1`), which
     * assign nothing. [opensArguments]: the code line before [text] ends with `(` or `,`, so a statement that begins
     * the line is an argument.
     */
    private fun statementMatches(direct: Regex, self: Regex, text: String, opensArguments: Boolean): List<IntRange> {
        val out: MutableList<IntRange> = mutableListOf()
        direct.findAll(text).forEach { out += it.range }
        self.findAll(text).forEach { if (!isArgumentOrInitialiser(text, it.range.first, opensArguments)) out += it.range }
        return out
    }

    private fun isArgumentOrInitialiser(text: String, start: Int, opensArguments: Boolean): Boolean {
        var k: Int = start - 1
        while (k >= 0 && text[k].isWhitespace()) k--
        if (k < 0) return opensArguments
        if (text[k] == '(' || text[k] == ',') return true
        return declarationKeywordAtEnd.containsMatchIn(text.substring(0, k + 1))
    }

    /** Pass 1 result of one file: its hits so far, the lines pass 2 reads and the cell-backed names it declares. */
    private class FileScan(
        val path: String,
        val found: List<SyncHygieneViolation>,
        val codeLines: List<String>,
        val sh2Ignore: BooleanArray,
        val names: Set<String>,
        /** `not-a-cell` markers as (marker line index, the one line it covers). */
        val notACell: List<Pair<Int, Int>>,
        /** Per line: the previous code line ends with `(` or `,`. */
        val opensArguments: BooleanArray,
        /** Statements broken over several lines, joined, one per starting line. */
        val merged: List<MergedLines>,
    ) {
        fun covered(flags: BooleanArray, index: Int): Boolean =
            (maxOf(0, index - SUPPRESSION_WINDOW)..index).any { flags[it] }
    }

    /** The code lines from [start] on that form one statement (a trailing `=`, `(`, `.` or a next line starting with `.`). */
    private class MergedLines(val start: Int, val text: String, val lines: IntArray, val ends: IntArray) {
        /** The physical line that holds the character at [offset] of [text]. */
        fun lineOfOffset(offset: Int): Int = lines[ends.indexOfFirst { offset < it }.let { if (it < 0) lines.lastIndex else it }]
    }

    private const val MAX_MERGED_LINES: Int = 4

    private fun mergeContinuations(codeLines: List<String>): List<MergedLines> {
        val out: MutableList<MergedLines> = mutableListOf()
        for (i in codeLines.indices) {
            if (codeLines[i].isBlank()) continue
            val text: StringBuilder = StringBuilder(codeLines[i])
            val lines: MutableList<Int> = mutableListOf(i)
            val ends: MutableList<Int> = mutableListOf(text.length)
            var j: Int = i
            while (lines.size < MAX_MERGED_LINES) {
                val next: Int = (j + 1 until codeLines.size).firstOrNull { codeLines[it].isNotBlank() } ?: break
                var e: Int = text.length - 1
                while (e >= 0 && text[e].isWhitespace()) e--
                val opens: Boolean = e >= 0 && (text[e] == '=' || text[e] == '(' || text[e] == '.')
                val head: String = codeLines[next].trimStart()
                if (!opens && !(head.startsWith(".") && !head.startsWith("..")) && !head.startsWith("?.")) break
                text.append(' ').append(codeLines[next])
                j = next
                lines += next
                ends += text.length
            }
            if (lines.size > 1) out += MergedLines(i, text.toString(), lines.toIntArray(), ends.toIntArray())
        }
        return out
    }

    private fun analyze(relativePath: String, text: String): FileScan {
        val test: Boolean = isTestSourceSet(relativePath.substringBefore('/'))
        val markerLines: List<String> = lineCommentsOnly(text).lines()
        val strippedLines: List<String> = stripNonCode(text).lines()
        val codeLines: List<String> = strippedLines.map { if (declarationOnly.containsMatchIn(it)) "" else it }
        val codeText: String = codeLines.joinToString("\n")
        val lineStarts: IntArray = IntArray(codeLines.size)
        run {
            var offset: Int = 0
            codeLines.forEachIndexed { index, line -> lineStarts[index] = offset; offset += line.length + 1 }
        }
        fun lineOf(offset: Int): Int {
            val at: Int = java.util.Arrays.binarySearch(lineStarts, offset)
            return if (at >= 0) at else -at - 2
        }
        // Declarations that bring the JVM Semaphore into scope are imports, which codeLines skip.
        val strippedText: String = strippedLines.joinToString("\n")
        // An alias of a low-level primitive (the qualified name is matched by the same vocabulary; the `synchronized`
        // function and the `Synchronized` annotation are only a name, so their kotlin.* targets count too).
        val aliasImports: List<MatchResult> = importAlias.findAll(strippedText).toList()
        val primitiveAliases: List<Regex> = aliasImports
            .filter { lowLevelPrimitive.containsMatchIn(it.groupValues[1]) || kotlinSynchronizedTarget.matches(it.groupValues[1]) }
            .map { Regex("""(?U)(?<![\w.])${Regex.escape(it.groupValues[2])}\b""") }
        // An alias of the annotation `Volatile` is the annotation: SH1 and the declared name follow it.
        val volatileAliases: List<String> =
            aliasImports.filter { kotlinVolatileTarget.matches(it.groupValues[1]) }.map { it.groupValues[2] }
        val volatileRegex: Regex =
            if (volatileAliases.isEmpty()) volatileAnnotation else volatileAnnotationFor(listOf("Volatile") + volatileAliases)
        val jvmSemaphore: Boolean =
            javaSemaphoreImport.containsMatchIn(strippedText) && !coroutinesSemaphoreImport.containsMatchIn(strippedText)
        val found: MutableList<SyncHygieneViolation> = mutableListOf()

        val lowLevel: BooleanArray = BooleanArray(markerLines.size)
        val sh2Ignore: BooleanArray = BooleanArray(markerLines.size)
        val notACell: MutableList<Pair<Int, Int>> = mutableListOf()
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
                if (parts.size >= 3 && parts[0] == "SH2" && parts[1] == "guarded-by") {
                    sh2Ignore[index] = true
                } else if (parts.size >= 3 && parts[0] == "SH2" && parts[1] == "not-a-cell" && typeName.matches(parts[2])) {
                    // Narrow: only its own line (a trailing marker) or the next code line (a marker on its own line).
                    var target: Int = index
                    if (codeLines[index].isBlank()) {
                        target = index + 1
                        while (target < codeLines.size && codeLines[target].isBlank()) target++
                    }
                    notACell += index to target
                } else {
                    found += SyncHygieneViolation(
                        relativePath, index + 1, SUPPRESSION_RULE,
                        "sync-hygiene-ignore must read '// sync-hygiene-ignore: SH2 guarded-by <lock>' or " +
                            "'// sync-hygiene-ignore: SH2 not-a-cell <Type>' (a type name such as ScriptedPlayer)",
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
        // The annotation is matched on the whole text (the bracketed form may span lines); its hit is on the first line.
        for (match in volatileRegex.findAll(codeText)) {
            val first: Int = lineOf(match.range.first)
            if (!covered(lowLevel, first)) hit(SyncHygieneRule.SH1, first)
            val last: Int = lineOf(match.range.last)
            declaredNameFrom(codeLines, last, match.range.last + 1 - lineStarts[last])?.let { volatileNames += it }
        }
        // `by` may be followed by a line break before `stateCell(`: matched on the whole text, on the line of `by`.
        for (cell in delegatedCell.findAll(codeText)) {
            // The name: `var|val <name>` before the delegate on this line, else on one of the three lines above.
            val index: Int = lineOf(cell.range.first)
            var name: String? = lastDeclaredName(codeLines[index].substring(0, cell.range.first - lineStarts[index]))
            var above: Int = index - 1
            while (name == null && above >= maxOf(0, index - SUPPRESSION_WINDOW)) {
                name = lastDeclaredName(codeLines[above])
                above--
            }
            if (name != null) volatileNames += name
        }
        codeLines.forEachIndexed { index, line ->
            if (line.isEmpty()) return@forEachIndexed
            if (accessorVar.containsMatchIn(line)) {
                // Accessor form: a `var` whose getter (this line or one of the next three) reads `<cell>.value`.
                var end: Int = index
                while (end < minOf(codeLines.size - 1, index + SUPPRESSION_WINDOW) &&
                    !startsDeclaration.containsMatchIn(codeLines[end + 1])
                ) end++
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
        val opensArguments: BooleanArray = BooleanArray(codeLines.size)
        var previous: String? = null
        codeLines.forEachIndexed { index, line ->
            if (line.isBlank()) return@forEachIndexed
            opensArguments[index] = previous?.trimEnd()?.let { it.endsWith("(") || it.endsWith(",") } ?: false
            previous = line
        }
        return FileScan(
            relativePath, found, codeLines, sh2Ignore, volatileNames, notACell, opensArguments, mergeContinuations(codeLines),
        )
    }

    /**
     * The name declared right after an annotation that ends at column [col] of line [index]: the first `var|val` on the
     * rest of that line or on one of the next three lines. A declaration whose name is blanked (a backtick name that is
     * not a plain identifier) yields null; it never lends the annotation to a neighbouring declaration.
     */
    private fun declaredNameFrom(codeLines: List<String>, index: Int, col: Int): String? {
        var k: Int = index
        var from: Int = col
        while (k < minOf(codeLines.size, index + 4)) {
            val line: String = codeLines[k]
            if (from <= line.length && declarationKeyword.containsMatchIn(line.substring(from))) {
                return declaration.find(line, from)?.groupValues?.get(1)
            }
            k++
            from = 0
        }
        return null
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
