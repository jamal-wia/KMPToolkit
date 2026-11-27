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
        "a read-modify-write (++, --, +=, -=, x = x <op> ...) on a @Volatile, stateCell or accessor-backed cell, or on `<receiver>.value` (a MutableStateFlow), in any " +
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
 * Before matching, a small Kotlin tokenizer ([SyncHygieneTokenizer]) splits the text into tokens. Comments (line, block
 * and KDoc, nested), string literals (plain, raw, multi-dollar: in `$$"..."` only `$${` is a template) and character
 * literals are never code, while the expression inside a `${...}` template is. Spaces, line breaks and comments between
 * tokens do not matter, except where Kotlin itself ends a statement at a line break: one in whitespace or at the end of a
 * `//` comment does (Kotlin goes on before a leading `||` or `&&`), one inside a block comment does not (a block comment is whitespace), and none does inside `( )` or
 * `[ ]` (a `{ }` block or a `${ }` template inside them restores the rule). A first line that starts with `#!` (a shebang)
 * is a comment. An annotation or a label before an expression is a prefix of it: `@Suppress("x") ++c` is a prefix
 * increment, and a parenthesis after it is no argument list. A backtick-quoted name is one
 * identifier: never a keyword, matched by its content, never the name of a primitive. `import` and `package` headers (up
 * to `;` or the line end) are skipped, and a byte order mark is whitespace. Every source set under `src/<set>/kotlin`
 * is scanned; a set is a TEST set when its folder name is `test` or ends in `Test`.
 *
 * Rules, one hit per occurrence:
 *  - SH1 (every source set): the annotation `@Volatile`, also `@kotlin.concurrent.Volatile`,
 *    `@kotlin.jvm.Volatile`, use-site forms with or without a space after the colon (`@field:Volatile`, `@all:Volatile`), a
 *    backtick-quoted `Volatile`, the bracketed form (`@[JvmField Volatile]`, which may span lines), alone or next to
 *    `@JvmField`, an import alias of it (`import kotlin.concurrent.Volatile as Vol` counts every `@Vol`), and a
 *    `typealias` of it, counted once at the `typealias` (its uses are not counted).
 *  - SH2 (every source set): `x++`, `x--`, `++x`, `--x`, `x += `, `x -= ` and the self-assignment
 *    `x = x <op> ...` (`+ - * / %`, `||`, `&&` and the infix `or and xor shl shr ushr`; any other infix function
 *    (`x = x union y`), `x = x ?: y` and a comparison are not counted), also `x *= `, `/=`, `%=`, the `this.x` forms and a
 *    parenthesised target (`(x)++`, `(this.x) += 1`; the compiler warns about it, KT-70507, but compiles it). The receivers
 *    of `x = x <op>` are compared token by token after dropping a leading `this.`, parentheses and `!!` (and reading `?.`
 *    as `.`), literals by what is written in them (`m.get("a")` is not `m.get("b")`); any other spelling of the same object (an alias `val b = a`, a call that returns it) is not seen. Counted on a
 *    name declared
 *    `@Volatile` (the declaration may start up to three lines below the annotation) or `by stateCell(`
 *    / `by stateCell<T>(` (any type argument) or an import alias of `stateCell` (the `var` may be up to three lines
 *    above the delegate), or declared in the accessor form: a `var` at the top level or directly in a class, interface,
 *    object or enum entry body (a local variable has no getter) whose getter `get()` (not a call `x.get()`; within three
 *    lines of the `var` and before the next declaration) reads `.value` of any receiver anywhere in its body, which ends
 *    where the setter or the next member starts (`get() = xCell.value`,
 *    `get() = if (on) a.value else b.value`, `get() { val v = a.value; return v }`); an extension property too. The scan is
 *    module-wide ([scanModule]): in a file that does not declare the name only the qualified form `receiver.name` counts;
 *    see [scanModule] for the limits. Also, with no declaration needed and in every file, a read-modify-write on the
 *    `value` of any receiver (`flow.value += 1`, `flow.value++`, `flow.value = flow.value + 1`, `a.b.value -= 1`).
 *    `MutableStateFlow`, Compose `MutableState` and atomicfu's `value` are each a separate get and set, so use `update` /
 *    `getAndUpdate`. A holder that is not shared gets a `not-a-cell <Type>` marker. A bare `value` counts only when `value`
 *    is itself a registered cell. The forms above are the whole rule. Any other spelling (a temporary,
 *    `val n = c; c = n + 1`; a call; a wrapper of `stateCell`; a delegate held in a `val`; reflection; a primitive not in
 *    the list) is not seen and is left to review (correction 16).
 *  - SH3 (non-test source sets only): `synchronized(`, `@Synchronized` (qualified, use-site and bracketed forms; a
 *    `typealias` of it counts once at the `typealias`), `ReentrantLock`, `newReentrantLock(`, `ReentrantReadWriteLock`,
 *    `StampedLock`, `CyclicBarrier`, `Phaser`, `AtomicReference|Boolean|Integer|Long|Int` and their `Array` /
 *    `FieldUpdater` forms, `AtomicArray`, `kotlin.concurrent.atomics`, `CountDownLatch`,
 *    `java.util.concurrent.Semaphore` (a bare `Semaphore` only in a file that imports it, an explicit import beating a
 *    star import as in Kotlin; kotlinx.coroutines' one is a high-level tool; a qualified name may hold spaces or line breaks around its dots), also a primitive imported
 *    under an alias (`import java.util.concurrent.locks.ReentrantLock as Guard` counts every use of `Guard`; the
 *    kotlin `synchronized` and `Synchronized` too), `synchronized<T>(` with a type argument, and one hit for a
 *    qualified `kotlin.concurrent.atomics.AtomicInt`, `AtomicMarkableReference`, `AtomicStampedReference`,
 *    `LongAdder`, `DoubleAdder`, `LongAccumulator`, `DoubleAccumulator`, and the iOS `NSLock`, `NSRecursiveLock`,
 *    `NSCondition(Lock)`, `pthread_(mutex|rwlock|cond|spin)_*`, `objc_sync_enter`, `os_unfair_lock*`,
 *    `dispatch_semaphore_*` (decision D-8), `java.util.Collections.synchronized*`, `LockSupport`, and a function imported by
 *    name from `kotlin.concurrent.atomics` or `java.util.Collections` (`import kotlin.concurrent.atomics.atomicArrayOfNulls`
 *    counts every bare `atomicArrayOfNulls`). The list is closed. A primitive not named here is not counted: an interface
 *    type such as `Lock`, `Condition` or `ReadWriteLock` (its implementation is counted where it is created),
 *    `Object.wait`/`notify`, `Exchanger`, or a name reached through a star import. The reviewer covers those.
 *    The forms above are the whole rule. Any other spelling (a temporary,
 *    `val n = c; c = n + 1`; a call; a wrapper of `stateCell`; a delegate held in a `val`; reflection; a primitive not in
 *    the list) is not seen and is left to review (correction 16).
 *
 * Suppression markers are read only from real `//` line comments (see [lineCommentsOnly]): a marker or
 * a documentation of the format inside a string, a raw string, a block comment or KDoc is neither. A marker opens its line
 * comment: `// low-level-sync:` or `// sync-hygiene-ignore:` must be the comment's first text (the `///` spelling of the
 * opening counts too). So a marker quoted later in a comment (`// put '// low-level-sync: ...' above it`) or a
 * commented-out one (`// // low-level-sync: ...`) is neither a marker nor a malformed marker.
 * Always with a reason (a malformed one is itself a violation, `SH-SUPPRESSION`):
 *  - SH1 and SH3: `// low-level-sync: <category> - <reason>` on the same line or in one of the three
 *    lines above the hit. Categories: [CATEGORIES].
 *  - SH2: `// sync-hygiene-ignore: SH2 guarded-by <lock>` on the same line or in one of the three
 *    lines above, for a read-modify-write that sits inside the named lock; `// sync-hygiene-ignore: SH2
 *    not-a-cell <Type>` (the receiver's real type, a type name) for a same-named property that is not a cell: it
 *    covers ONLY its own line (a trailing marker) or the next code line (a line of a string or character literal is
 *    code), and a marker that covers no hit is itself a violation (stale).
 */
internal object SyncHygieneScanner {

    /** Reported when a suppression comment is malformed. */
    const val SUPPRESSION_RULE: String = "SH-SUPPRESSION"

    /** The reasons a low-level primitive may stay (plans/volatile-replacement.md section 1.2). */
    val CATEGORIES: Set<String> =
        setOf("blocking-thread", "native-callback", "shutdown-hook", "hot-path", "non-suspending-spi")

    /** How many lines above a hit a suppression comment still covers it. */
    const val SUPPRESSION_WINDOW: Int = 3

    /** A receiver chain is followed at most this many segments deep in the prefix and self-assignment forms. */
    private const val MAX_CHAIN_SEGMENTS: Int = 128

    /** A type-argument list is skipped over at most this many tokens; a longer one is not a type-argument list. */
    private const val MAX_TYPE_ARGUMENT_TOKENS: Int = 512

    /**
     * The primitives that are matched by name on a qualified run (`a.b.C`, its segments joined by dots). The `synchronized(`,
     * `newReentrantLock(` and `@Synchronized` forms are matched on tokens, because they depend on what follows or precedes.
     */
    private val vocabulary: Regex = Regex(
        """(?U)\bReentrantLock\b|""" +
            """\bAtomic(?:Reference|Boolean|Integer|Long|Int)(?:Array|FieldUpdater)?\b|\bAtomicArray\b|""" +
            """\bkotlin\.concurrent\.atomics(?:\.\w+)?\b|\bCountDownLatch\b|""" +
            """\b(?:ReentrantReadWriteLock|StampedLock|CyclicBarrier|Phaser)\b|\bjava\.util\.concurrent\.Semaphore\b|""" +
            """\bNS(?:Recursive)?Lock\b|\bNSCondition(?:Lock)?\b|\bpthread_(?:mutex|rwlock|cond|spin)_\w+|""" +
            """\bos_unfair_lock\w*|\bdispatch_semaphore_\w+|\bobjc_sync_enter\b|""" +
            """\bAtomic(?:Markable|Stamped)Reference\b|\b(?:Long|Double)(?:Adder|Accumulator)\b|""" +
            """\bCollections\.synchronized\w+|\bLockSupport\b""",
    )
    /** The imports whose last segment is counted at each bare use: a primitive function imported by name. */
    private val primitiveFunctionImport: Regex =
        Regex("""^kotlin\.concurrent\.atomics\.[a-z]\w*$|\bCollections\.synchronized\w+$""")
    private val kotlinVolatileTarget: Regex = Regex("""^kotlin\.(?:[\w.]+\.)?Volatile$""")
    private val kotlinSynchronizedAnnotationTarget: Regex = Regex("""^kotlin\.(?:[\w.]+\.)?Synchronized$""")
    private val kotlinSynchronizedTarget: Regex = Regex("""^kotlin\.(?:[\w.]+\.)?(?:synchronized|Synchronized)$""")
    // `(?s)`: a marker line holds no LF or CR (it is one line of `String.lines()`), but it may hold U+2028, U+2029 or U+0085,
    // which `.` does not match and `$` does not accept mid-line; the text after the marker is the whole rest of the line.
    private val lowLevelMarker: Regex = Regex("""(?s)^\s*///?\s*low-level-sync:(.*)$""")
    private val lowLevelBody: Regex = Regex("""(?s)^\s*([\w-]+)\s+[-–—]\s+(\S.*)$""")
    private val ignoreMarker: Regex = Regex("""(?s)^\s*///?\s*sync-hygiene-ignore:(.*)$""")
    private val whitespace: Regex = Regex("""\s+""")

    /** The `<Type>` of a `not-a-cell` marker: a type name (optionally package-qualified), not any token. */
    private val typeName: Regex = Regex("""(?U)(?:[\p{L}_][\p{L}\p{N}_]*\.)*\p{Lu}[\p{L}\p{N}_]*""")

    /** The use-site targets of an annotation (`@field:Volatile`). */
    private val useSiteTargets: Set<String> =
        setOf("field", "get", "set", "param", "property", "receiver", "setparam", "delegate", "file", "all")

    /** The hard keywords that start a declaration: never a name (only `::class` is one of them after a `::`). */
    private val hardDeclarations: Set<String> = setOf("var", "val", "fun", "class", "object", "interface", "typealias")

    /** The soft keywords that start a member: ordinary names unless they stand where a member does. */
    private val softDeclarations: Set<String> = setOf("init", "constructor", "companion", "enum")

    /** The words that may stand between the start of a member and its declaration keyword or `set`. */
    private val memberModifiers: Set<String> = setOf(
        "public", "private", "protected", "internal", "expect", "actual", "final", "open", "abstract", "sealed", "const",
        "external", "override", "lateinit", "tailrec", "vararg", "suspend", "inner", "enum", "annotation", "companion",
        "inline", "value", "infix", "operator", "data",
    )

    /** The operators that can end an expression; after any other one Kotlin goes on to the next line. */
    private val closingOperators: Set<String> = setOf(")", "]", "}", "!!", "?", ">", "++", "--")

    /** Words that are never the callee of a call: `if (a).x`, `return (a).x` hold a parenthesised expression. */
    private val notCallee: Set<String> = setOf(
        "if", "while", "for", "when", "return", "throw", "else", "in", "is", "as", "do", "try", "catch", "finally",
    )

    /** Operators that a type-argument list never holds: `a < b && c > (d)` is two comparisons, not `a<b && c>(d)`. */
    private val notInTypeArguments: Set<String> = setOf(
        "&&", "||", "==", "!=", "===", "!==", "<=", ">=", "+", "-", "/", "%", "++", "--", "+=", "-=", "*=", "/=", "%=", "!!",
    )

    private val compoundOperators: Set<String> = setOf("++", "--", "+=", "-=", "*=", "/=", "%=")
    private val selfAssignmentOperators: Set<String> = setOf("+", "-", "*", "/", "%", "||", "&&")

    /** The infix functions that count as the operator of a self-assignment (`flags = flags or MASK`). */
    private val selfAssignmentInfixes: Set<String> = setOf("or", "and", "xor", "shl", "shr", "ushr")

    /** Whether a source set (a folder name under `src/`) is a test source set. */
    fun isTestSourceSet(sourceSet: String): Boolean = sourceSet == "test" || sourceSet.endsWith("Test")

    /**
     * Returns [text] with comments, string literals and character literals blanked to spaces. Line
     * breaks are kept, so the result has the same line count and column positions as the input.
     */
    fun stripNonCode(text: String): String = SyncHygieneTokenizer.tokenize(text).code

    /**
     * Returns [text] with everything blanked except the `//` line comments that sit in code context: the
     * projection the suppression markers are read from, so a marker inside a string, a raw string, a block
     * comment or KDoc is not a marker. Same line structure as [stripNonCode].
     */
    fun lineCommentsOnly(text: String): String = SyncHygieneTokenizer.tokenize(text).comments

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
     * module only the qualified form (`receiver.name`, any receiver chain: `a.b`, `f()`, `xs[0]`, `a!!`, `(a as B)`,
     * `run { a }`, a receiver on the previous line) does, never a bare name or `this.name`: not after an explicit import of
     * the name (`import p.counter`, `import p.counter as c`), and not from another file of the same package. Lexically a
     * bare name in another file cannot be told apart from a local of the same name (ruling § 2.2). Correction 16 and the
     * reviewer cover a top-level or object cell used bare. A declaring file gets both forms. A statement may span any number of lines. It is reported on the line of its prefix operator (`++a.x`),
     * otherwise on the line of the `.` or `?.` that selects the name (the name itself when bare), and a marker covers it
     * from any of its lines, from the first token of its receiver to its operator. A named argument
     * (`copy(count = count + 1)`) and an initialiser (`val count = count + 1`) assign nothing and are not
     * self-assignments. A `not-a-cell` marker names ONE foreign type, so it covers a line that holds exactly one
     * candidate statement (counting every statement whose span holds that line); on a line with several the statements stay
     * hits and the marker is reported as ambiguous.
     * Limits a lexical scan cannot see: an implicit receiver (`with(fake) { clock++ }`, `apply`) in another file, a
     * read-modify-write written as a call (`x = maxOf(x, y)`, `x = x.plus(1)`, `x = x.let { ... }`), a self-assignment
     * with the name second (`x = 1 + x`), a receiver chain of more than [MAX_CHAIN_SEGMENTS] segments in the prefix or
     * self-assignment forms (the postfix and compound forms are found at any depth; a marker covers such a statement
     * from the first token of the last [MAX_CHAIN_SEGMENTS] segments), a field annotated through a `typealias` of `Volatile`, a read-modify-write in another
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
            found += readModifyWrites(scan, declaredIn)
        }
        return found.sortedWith(compareBy({ it.file }, { it.line }, { it.rule }))
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Syntax helpers on tokens. Every loop is iterative: no input can overflow the stack.
    // ---------------------------------------------------------------------------------------------------------------

    /** A qualified name `a.b.C` (identifiers joined by dots, spaces and line breaks allowed): its segments and token range. */
    private class Qualified(val segments: List<String>, val first: Int, val last: Int) {
        val text: String get() = segments.joinToString(".")
    }

    /** An annotation: the qualified names it lists (one, or several in the bracketed form) and the index of its last token. */
    private class Annotation(val entries: List<Qualified>, val end: Int)

    /** A receiver chain read backwards: the index of its first token and its number of connectors. */
    private class Chain(val first: Int, val segments: Int)

    /** A receiver chain read forwards: the assigned [name] token, the connector before it (-1 when bare), the index after it. */
    private class Forward(val start: Int, val connector: Int, val name: Int, val end: Int)

    private class Syntax(private val file: TokenizedFile) {
        val t: List<Token> = file.tokens
        val match: IntArray = file.match
        val n: Int = t.size

        /** The index after the bracket group or template that starts at [i], or -1 when none does. */
        fun skipGroup(i: Int): Int {
            val close: Int = when {
                t[i].kind == TokenKind.TPL_OPEN -> file.templateEnd[i]
                t[i].isOp("(") || t[i].isOp("[") || t[i].isOp("{") -> match[i]
                else -> -1
            }
            return if (close < 0) -1 else close + 1
        }

        fun isConnector(i: Int): Boolean = i in 0 until n && (t[i].isOp(".") || t[i].isOp("?."))

        /** A name token: an identifier, or a backtick name whose content is a plain identifier. */
        private fun usable(i: Int): Boolean =
            i in 0 until n && t[i].kind == TokenKind.IDENT &&
                (!t[i].backticked || SyncHygieneTokenizer.isPlainIdentifier(t[i].text))

        fun qualified(i: Int): Qualified? {
            if (!usable(i)) return null
            val segments: MutableList<String> = mutableListOf(t[i].text)
            var j: Int = i
            while (j + 2 < n && t[j + 1].isOp(".") && usable(j + 2)) {
                segments += t[j + 2].text
                j += 2
            }
            return Qualified(segments, i, j)
        }

        /** The index after the `>` that closes the type-argument list opened by the `<` at [open], or -1. */
        fun skipTypeArgs(open: Int): Int {
            if (open >= n || !t[open].isOp("<")) return -1
            var depth: Int = 0
            var j: Int = open
            var steps: Int = 0
            while (j < n && steps < MAX_TYPE_ARGUMENT_TOKENS) {
                val token: Token = t[j]
                if (token.kind == TokenKind.TPL_OPEN || token.kind == TokenKind.TPL_CLOSE) return -1
                if (token.kind == TokenKind.OP) {
                    when (token.text) {
                        "<" -> depth++
                        ">" -> { depth--; if (depth == 0) return j + 1 }
                        "(", "[" -> { if (match[j] < 0) return -1; j = match[j] }
                        ";", "{", "}", "=", ")", "]" -> return -1
                        in notInTypeArguments -> return -1
                    }
                }
                j++
                steps++
            }
            return -1
        }

        /** The index of the `<` that opens the type-argument list closed by the `>` at [close], or -1. */
        fun skipTypeArgsBack(close: Int): Int {
            var depth: Int = 0
            var j: Int = close
            var steps: Int = 0
            while (j >= 0 && steps < MAX_TYPE_ARGUMENT_TOKENS) {
                val token: Token = t[j]
                if (token.kind == TokenKind.TPL_OPEN || token.kind == TokenKind.TPL_CLOSE) return -1
                if (token.kind == TokenKind.OP) {
                    when (token.text) {
                        ">" -> depth++
                        "<" -> { depth--; if (depth == 0) return j }
                        ")", "]" -> { if (match[j] < 0) return -1; j = match[j] }
                        ";", "{", "}", "=", "(", "[" -> return -1
                        in notInTypeArguments -> return -1
                    }
                }
                j--
                steps++
            }
            return -1
        }

        /** The annotation whose `@` is token [at], or null. */
        fun annotation(at: Int): Annotation? {
            var j: Int = at + 1
            if (j >= n) return null
            // A use-site target (`@field:`), with any spacing around the colon.
            if (t[j].kind == TokenKind.IDENT && !t[j].backticked && t[j].text in useSiteTargets &&
                j + 1 < n && t[j + 1].isOp(":")
            ) {
                j += 2
            }
            if (j >= n) return null
            if (t[j].isOp("[")) {
                val close: Int = match[j]
                if (close < 0) return null
                val entries: MutableList<Qualified> = mutableListOf()
                var k: Int = j + 1
                while (k < close) {
                    val entry: Qualified? = qualified(k)
                    if (entry == null) {
                        k++
                        continue
                    }
                    entries += entry
                    k = entry.last + 1
                    if (k < close && t[k].isOp("(") && match[k] >= 0) k = match[k] + 1
                }
                return Annotation(entries, close)
            }
            val entry: Qualified = qualified(j) ?: return null
            var end: Int = entry.last
            if (end + 1 < n && t[end + 1].isOp("(") && !t[end + 1].newlineBefore && match[end + 1] >= 0) end = match[end + 1]
            return Annotation(listOf(entry), end)
        }

        /**
         * The indexes of the last tokens of all annotations (name, closing parenthesis of its arguments, or closing bracket). An
         * annotation is a prefix of what follows it, never an operand or a callee: in `@Suppress("x") ++c` the `++` is a prefix
         * and in `@Suppress("x") (c)++` the parenthesis is no argument list.
         */
        private val annotationEnds: Set<Int> by lazy(LazyThreadSafetyMode.NONE) {
            val ends: MutableSet<Int> = HashSet()
            for (k in 0 until n) if (t[k].kind == TokenKind.AT) annotation(k)?.let { ends += it.end }
            ends
        }

        /** Whether the token at [i] is the last token of an annotation (see [annotationEnds]). */
        fun endsAnnotation(i: Int): Boolean = i in annotationEnds

        /** Whether the word at [i] is part of an access (`a.init`, `set.value`, `A::class`) and so declares nothing. */
        private fun accessed(i: Int): Boolean =
            isConnector(i - 1) || isConnector(i + 1) || (i > 0 && t[i - 1].isOp("::")) || (i + 1 < n && t[i + 1].isOp("::"))

        private fun wordIn(i: Int, words: Set<String>): Boolean =
            i in 0 until n && t[i].kind == TokenKind.IDENT && !t[i].backticked && t[i].text in words

        /** Whether the token at [i] ends the search for the getter of an earlier `var`: another declaration starts there. */
        fun startsOtherDeclaration(i: Int): Boolean =
            (wordIn(i, hardDeclarations) && !(i > 0 && t[i - 1].isOp("::"))) ||
                (wordIn(i, softDeclarations) && t[i].newlineBefore && !accessed(i))

        /**
         * Where a member run (annotations and modifiers) that starts at [i] stops: the index of the first token that is
         * neither.
         */
        fun endOfModifiers(i: Int): Int {
            var j: Int = i
            while (j < n) {
                if (t[j].kind == TokenKind.AT) {
                    j = (annotation(j)?.end ?: j) + 1
                } else if (wordIn(j, memberModifiers) && !accessed(j) && j + 1 < n &&
                    (t[j + 1].kind == TokenKind.AT || (t[j + 1].kind == TokenKind.IDENT && !t[j + 1].isWord("else")))
                ) {
                    j++
                } else {
                    break
                }
            }
            return j
        }

        /** Whether the token at [i] declares a member or an accessor: a declaration keyword or a setter. */
        fun declaresMember(i: Int): Boolean =
            (wordIn(i, hardDeclarations) || wordIn(i, softDeclarations) || (i in 0 until n && t[i].isWord("set"))) &&
                !accessed(i)

        /** Whether the expression cannot end with the token at [i], so Kotlin reads on past a following line break. */
        fun leavesOpen(i: Int): Boolean {
            val token: Token = t[i]
            return (token.kind == TokenKind.OP && token.text !in closingOperators) || token.isWord("else") ||
                token.isWord("as") || token.isWord("is") || token.isWord("in") || closesHeader(i)
        }

        /** Whether a named declaration (`val x`, `class A`, `fun <T>`) starts at [i]; an `object : T` expression is none. */
        fun declarationHead(i: Int): Boolean =
            wordIn(i, hardDeclarations) && i + 1 < n && (t[i + 1].kind == TokenKind.IDENT || t[i + 1].isOp("<"))

        /**
         * For each token, whether a property declared there can have a getter: it stands at the top level or directly in
         * the body of a class, interface, object or enum entry. A local variable has none, so a call `get() { }` after it
         * is not its getter.
         */
        val memberScope: BooleanArray by lazy(LazyThreadSafetyMode.NONE) {
            val bodies: MutableSet<Int> = HashSet()
            for (k in 0 until n) {
                if (!wordIn(k, setOf("class", "interface", "object")) || (k > 0 && t[k - 1].isOp("::"))) continue
                val body: Int = typeBody(k + 1)
                if (body < 0) continue
                bodies += body
                if (k > 0 && t[k - 1].isWord("enum")) addEntryBodies(body, bodies)
            }
            val scope = BooleanArray(n)
            val open: ArrayList<Int> = ArrayList()
            for (k in 0 until n) {
                if (t[k].isOp("}") && open.isNotEmpty() && match[k] == open.last()) open.removeAt(open.lastIndex)
                scope[k] = open.isEmpty() || open.last() in bodies
                if (t[k].isOp("{") && match[k] >= 0) open += k
            }
            scope
        }

        /** The `{` that opens the body of the type whose header goes on at [from], or -1 when it has none. */
        private fun typeBody(from: Int): Int {
            var j: Int = from
            var delegated: Boolean = false
            while (j < n) {
                val token: Token = t[j]
                if (token.isWord("by")) delegated = true
                if (token.isOp("{")) {
                    val close: Int = match[j]
                    if (close < 0) return -1
                    // A lambda of a delegate (`: B by lazy { b } {`) is part of the header.
                    if (delegated && close + 1 < n && (t[close + 1].isOp("{") || t[close + 1].isOp(","))) {
                        j = close + 1
                        continue
                    }
                    return j
                }
                if (token.isOp("}") || token.isOp(";") || token.isOp(")") || token.isOp("=") || token.isWord("init") ||
                    wordIn(j, hardDeclarations)
                ) {
                    return -1
                }
                if ((token.isOp("(") || token.isOp("[")) && match[j] >= 0) j = match[j]
                j++
            }
            return -1
        }

        /** Adds the bodies of the entries of the enum class whose body opens at [body]: those before its first member. */
        private fun addEntryBodies(body: Int, bodies: MutableSet<Int>) {
            var j: Int = body + 1
            while (j < match[body] && !t[j].isOp(";") && !wordIn(j, hardDeclarations)) {
                if ((t[j].isOp("(") || t[j].isOp("[") || t[j].isOp("{")) && match[j] >= 0) {
                    if (t[j].isOp("{")) bodies += j
                    j = match[j]
                }
                j++
            }
        }

        /**
         * The name declared by the `var` or `val` at [keyword]: after optional type parameters, the LAST identifier of the
         * receiver-plus-name run (`var <T : Comparable<T>> T.clock` is `clock`, ``var Fake.`object` `` is `object`).
         * A destructuring declaration has none.
         */
        fun declarationName(keyword: Int): String? {
            var j: Int = keyword + 1
            if (j < n && t[j].isOp("<")) {
                j = skipTypeArgs(j)
                if (j < 0) return null
            }
            if (j >= n || t[j].isOp("(")) return null
            val first: Int = j
            var name: String? = null
            var afterIdent: Boolean = false
            while (j < n) {
                val token: Token = t[j]
                if (j > first && token.newlineBefore) break
                if (token.kind == TokenKind.IDENT) {
                    if (token.isWord("by") || afterIdent) break
                    name = token.text
                    afterIdent = true
                    j++
                } else if (token.isOp(".") || token.isOp("?.") || token.isOp("?")) {
                    afterIdent = false
                    j++
                } else if (token.isOp("<")) {
                    val after: Int = skipTypeArgs(j)
                    if (after < 0) break
                    afterIdent = false
                    j = after
                } else if (token.isOp("(")) {
                    if (match[j] < 0) break
                    afterIdent = false
                    j = match[j] + 1
                } else {
                    break
                }
            }
            return name
        }

        /** Whether the `)` at [i] closes the parenthesis of an `if`, `while`, `for` or `when` header: what follows is a statement or an expression of its own. */
        fun closesHeader(i: Int): Boolean {
            if (i < 0 || i >= n || !t[i].isOp(")")) return false
            val open: Int = match[i]
            return open > 0 && (t[open - 1].isWord("if") || t[open - 1].isWord("while") || t[open - 1].isWord("for") || t[open - 1].isWord("when"))
        }

        /**
         * Whether the `(` at [open] and the `)` at [close] are the parentheses of an assignment target (`(x)++`): they match
         * each other, and are neither the argument list of a call (`f(x)++` assigns nothing) nor the header of an `if`,
         * `while`, `for` or `when` (`if (x) ++y` increments `y`).
         */
        fun wrapsTarget(open: Int, close: Int): Boolean =
            t[open].isOp("(") && t[close].isOp(")") && match[open] == close && !closesHeader(close) &&
                !(open > 0 && !t[open].newlineBefore && endsOperand(open - 1))

        /**
         * The names that stand in infix position: an identifier on the same line right after the end of an operand (`a to`).
         * Such a name ends no operand itself. Computed once, left to right, so that a long run of names stays linear.
         */
        private val infixNames: BooleanArray by lazy(LazyThreadSafetyMode.NONE) {
            val infix = BooleanArray(n)
            for (k in 1 until n) {
                infix[k] = t[k].kind == TokenKind.IDENT && !t[k].newlineBefore && !endsAnnotation(k - 1) &&
                    closesOperand(k - 1) && !(t[k - 1].kind == TokenKind.IDENT && infix[k - 1])
            }
            infix
        }

        /** Whether the token at [i] can end an operand (so a following `++` is a postfix operator). */
        fun endsOperand(i: Int): Boolean =
            i >= 0 && i < n && !endsAnnotation(i) && closesOperand(i) && !(t[i].kind == TokenKind.IDENT && infixNames[i])

        /** [endsOperand] by the token alone, whatever stands before it. */
        private fun closesOperand(i: Int): Boolean {
            val token: Token = t[i]
            return when (token.kind) {
                // `return@run`, `break@loop` and a label definition `loop@` end no operand; `this@Fake` does.
                TokenKind.IDENT -> token.backticked || (token.text.substringBefore('@') !in notCallee && !token.text.endsWith("@"))
                TokenKind.NUMBER, TokenKind.STRING, TokenKind.CHAR, TokenKind.TPL_CLOSE -> true
                TokenKind.OP -> (token.text == ")" && !closesHeader(i)) || token.text == "]" || token.text == "}" || token.text == "!!"
                else -> false
            }
        }

        /**
         * The index of the token that ends the callee of the `(`, `[` or `{` at [open] (an identifier, a type-argument
         * `>`, or the closer of an earlier call, index or lambda), or -1 when nothing on the same line can be called.
         */
        private fun calleeBefore(open: Int, allowLambdaBase: Boolean): Int {
            if (open <= 0 || t[open].newlineBefore || endsAnnotation(open - 1)) return -1
            val before: Token = t[open - 1]
            return when {
                // A label (`loop@ (x)`) is a prefix of the expression after it, not a callee.
                before.kind == TokenKind.IDENT && !before.backticked && before.text.endsWith("@") -> -1
                before.kind == TokenKind.IDENT && (before.backticked || before.text !in notCallee) -> open - 1
                // A `>` ends a callee only as the close of type arguments (`f<T>(x)`); `a > (x as B)` is a comparison.
                before.isOp(">") -> if (skipTypeArgsBack(open - 1) > 0) open - 1 else -1
                // The `)` of an `if (c) (x as B)` header is no callee of the parenthesis after it.
                before.isOp(")") -> if (closesHeader(open - 1)) -1 else open - 1
                before.isOp("]") -> open - 1
                allowLambdaBase && before.isOp("}") -> open - 1
                else -> -1
            }
        }

        /** The first token of the atom (operand with its calls, indexes and lambdas) that ends at [end], or -1. */
        private fun atomStart(end: Int): Int {
            var e: Int = end
            while (true) {
                if (e < 0) return -1
                val token: Token = t[e]
                when {
                    token.kind == TokenKind.IDENT || token.kind == TokenKind.STRING || token.kind == TokenKind.CHAR ||
                        token.kind == TokenKind.NUMBER -> return e
                    token.isOp("!!") -> e--
                    token.isOp(")") || token.isOp("]") || token.isOp("}") -> {
                        val open: Int = match[e]
                        if (open < 0) return -1
                        val callee: Int = if (token.isOp("]")) {
                            // An index needs a base on the same line, otherwise it is a collection literal.
                            if (open > 0 && !t[open].newlineBefore && endsOperand(open - 1)) open - 1 else -1
                        } else {
                            calleeBefore(open, allowLambdaBase = true)
                        }
                        if (callee < 0) return open
                        e = callee
                    }
                    token.isOp(">") -> {
                        val open: Int = skipTypeArgsBack(e)
                        if (open <= 0) return -1
                        e = open - 1
                    }
                    else -> return -1
                }
            }
        }

        /**
         * The receiver chain that ends right before the connector at [connector], or null when it is not a chain of
         * names, calls and indexes. [Chain.segments] counts its connectors.
         */
        fun chainBack(connector: Int): Chain? {
            var segments: Int = 0
            var end: Int = connector - 1
            while (true) {
                val start: Int = atomStart(end)
                if (start < 0) return null
                if (isConnector(start - 1)) {
                    segments++
                    // Every use only asks whether the chain is longer than the bound (the forms that read the receiver text
                    // skip a longer one), so the walk ends there: a chain of n registered names costs n times the bound,
                    // not n squared. [Chain.first] of a chain cut here is the start of its last segment read.
                    if (segments > MAX_CHAIN_SEGMENTS) return Chain(start, segments)
                    end = start - 2
                    continue
                }
                return Chain(start, segments)
            }
        }

        /**
         * The receiver chain read left to right from [start], which must end at an identifier not followed by a
         * connector, call or index (a `!!` may follow it); at most [MAX_CHAIN_SEGMENTS] connectors.
         */
        fun chainForward(start: Int): Forward? {
            var i: Int = start
            var segments: Int = 0
            var connector: Int = -1
            var lastIdent: Int = -1
            while (true) {
                if (i >= n) return null
                val token: Token = t[i]
                lastIdent = -1
                when {
                    token.kind == TokenKind.IDENT -> { lastIdent = i; i++ }
                    token.kind == TokenKind.STRING || token.kind == TokenKind.CHAR || token.kind == TokenKind.NUMBER -> i++
                    token.isOp("(") || token.isOp("[") -> {
                        if (match[i] < 0) return null
                        i = match[i] + 1
                    }
                    else -> return null
                }
                while (i < n && !t[i].newlineBefore) {
                    val next: Token = t[i]
                    if ((next.isOp("(") || next.isOp("[") || next.isOp("{")) && match[i] >= 0) {
                        i = match[i] + 1
                        lastIdent = -1
                    } else if (next.isOp("<")) {
                        val after: Int = skipTypeArgs(i)
                        if (after < 0 || after >= n || !t[after].isOp("(") || t[after].newlineBefore || match[after] < 0) break
                        i = match[after] + 1
                        lastIdent = -1
                    } else if (next.isOp("!!")) {
                        i++ // `name!!` still reads the name (`c = c!! + 1`)
                    } else {
                        break
                    }
                }
                if (isConnector(i)) {
                    segments++
                    if (segments > MAX_CHAIN_SEGMENTS) return null
                    connector = i
                    i++
                    continue
                }
                break
            }
            if (lastIdent < 0) return null
            return Forward(start, connector, lastIdent, i)
        }

        /**
         * For each token, the first index at or after it that is not `(`, `)` or `!!`. Computed once, so that comparing
         * receivers behind a long run of parentheses does not walk the run again for every candidate.
         */
        private val nextKept: IntArray by lazy(LazyThreadSafetyMode.NONE) {
            val next = IntArray(n + 1)
            next[n] = n
            for (k in n - 1 downTo 0) {
                next[k] = if (t[k].isOp("(") || t[k].isOp(")") || t[k].isOp("!!")) next[k + 1] else k
            }
            next
        }

        /** The first token of the normalised receiver [from] until [to]: past a leading `this` and its connector. */
        private fun receiverStart(from: Int, to: Int): Int {
            val first: Int = nextKept[from]
            if (first >= to || !t[first].isWord("this")) return first
            val dot: Int = nextKept[first + 1]
            return when {
                dot >= to -> dot
                isConnector(dot) -> nextKept[dot + 1]
                else -> first
            }
        }

        /**
         * Whether the receivers [from] until [to] and [otherFrom] until [otherTo] (each without its last connector, and
         * possibly empty) read the same after dropping parentheses, `!!` and one leading `this.`, with `?.` read as `.`.
         */
        fun sameReceiver(from: Int, to: Int, otherFrom: Int, otherTo: Int): Boolean {
            var a: Int = receiverStart(from, to)
            var b: Int = receiverStart(otherFrom, otherTo)
            while (a < to && b < otherTo) {
                val same: Boolean = (isConnector(a) && isConnector(b)) || t[a].text == t[b].text
                if (!same) return false
                a = nextKept[a + 1]
                b = nextKept[b + 1]
            }
            return a >= to && b >= otherTo
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Pass 1: one file.
    // ---------------------------------------------------------------------------------------------------------------

    /** Pass 1 result of one file: its hits so far, its tokens and the cell-backed names it declares. */
    private class FileScan(
        val path: String,
        val found: List<SyncHygieneViolation>,
        val syntax: Syntax,
        val header: BooleanArray,
        val sh2Ignore: BooleanArray,
        val names: Set<String>,
        /** `not-a-cell` markers as (marker line index, the one line it covers). */
        val notACell: List<Pair<Int, Int>>,
    ) {
        fun covered(flags: BooleanArray, index: Int): Boolean =
            (maxOf(0, index - SUPPRESSION_WINDOW)..index).any { flags[it] }
    }

    /** An `import` of one file. */
    private class Import(val target: String, val star: Boolean, val alias: String?)

    private fun analyze(relativePath: String, text: String): FileScan {
        val test: Boolean = isTestSourceSet(relativePath.substringBefore('/'))
        val tokenized: TokenizedFile = SyncHygieneTokenizer.tokenize(text)
        val t: List<Token> = tokenized.tokens
        val n: Int = t.size
        val syntax: Syntax = Syntax(tokenized)
        val markerLines: List<String> = tokenized.comments.lines()

        // Headers: an unquoted `import` or `package` at the start of a statement runs to `;` or the line end.
        val header: BooleanArray = BooleanArray(n)
        var h: Int = 0
        while (h < n) {
            val token: Token = t[h]
            val starts: Boolean = (token.isWord("import") || token.isWord("package")) &&
                (h == 0 || token.newlineBefore || t[h - 1].isOp(";"))
            if (!starts) {
                h++
                continue
            }
            var j: Int = h
            while (j < n) {
                header[j] = true
                if (t[j].isOp(";") || j + 1 >= n) break
                val next: Token = t[j + 1]
                // A line break ends the header, except before or after a dot (`a\n.b` is one name).
                if (next.newlineBefore && !next.isOp(".") && !t[j].isOp(".")) break
                j++
            }
            h = j + 1
        }

        // Imports: aliases of the counted names and the Semaphore flavour in scope.
        val imports: MutableList<Import> = mutableListOf()
        for (k in 0 until n) {
            if (!header[k] || !t[k].isWord("import")) continue
            val name: Qualified = syntax.qualified(k + 1) ?: continue
            var after: Int = name.last + 1
            var star: Boolean = false
            if (after + 1 < n && t[after].isOp(".") && t[after + 1].isOp("*")) {
                star = true
                after += 2
            }
            val alias: String? =
                if (after + 1 < n && t[after].isWord("as") && t[after + 1].kind == TokenKind.IDENT) t[after + 1].text else null
            imports += Import(name.text, star, alias)
        }
        val volatileAliases: Set<String> =
            imports.filter { it.alias != null && kotlinVolatileTarget.matches(it.target) }.map { it.alias!! }.toSet()
        val syncAliases: Set<String> = imports
            .filter { it.alias != null && (vocabulary.containsMatchIn(it.target) || kotlinSynchronizedTarget.matches(it.target)) }
            .map { it.alias!! }.toSet() +
            imports.filter { it.alias == null && !it.star && primitiveFunctionImport.containsMatchIn(it.target) }
                .map { it.target.substringAfterLast('.') }
        val stateCellNames: Set<String> = setOf("stateCell") +
            imports.filter { it.alias != null && it.target.substringAfterLast('.') == "stateCell" }.map { it.alias!! }
        // Which `Semaphore` a bare name is: Kotlin resolves an explicit import before a star import, so an explicit JVM
        // import loses only to an explicit kotlinx one (a name clash), and a JVM star import to any kotlinx import (a star
        // clash or an explicit import of the other); the scan then stays silent rather than guess.
        val explicitJvm: Boolean = imports.any { it.alias == null && !it.star && it.target == "java.util.concurrent.Semaphore" }
        val starJvm: Boolean = imports.any { it.alias == null && it.star && it.target == "java.util.concurrent" }
        val explicitKotlinx: Boolean = imports.any { it.alias == null && !it.star && it.target == "kotlinx.coroutines.sync.Semaphore" }
        val starKotlinx: Boolean = imports.any { it.alias == null && it.star && it.target == "kotlinx.coroutines.sync" }
        val jvmSemaphore: Boolean = if (explicitJvm) !explicitKotlinx else starJvm && !explicitKotlinx && !starKotlinx

        // Lines that hold code (any token, every line of a string literal): a marker on its own line covers the next one.
        val hasCode: BooleanArray = BooleanArray(tokenized.lineCount)
        for ((k, token) in t.withIndex()) {
            if (header[k]) continue
            for (line in token.line..token.endLine) hasCode[line] = true
        }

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
                    if (!hasCode[index]) {
                        target = index + 1
                        while (target < hasCode.size && !hasCode[target]) target++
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

        fun hit(rule: SyncHygieneRule, line: Int) {
            if (rule != SyncHygieneRule.SH2 && (maxOf(0, line - SUPPRESSION_WINDOW)..line).any { lowLevel[it] }) return
            found += SyncHygieneViolation(relativePath, line + 1, rule.id, rule.advice)
        }

        val names: MutableSet<String> = linkedSetOf()

        // The nearest `var`/`val` at or before / at or after each token, computed once: the searches below ask "which
        // declaration is near this token" for every annotation and delegate, and walking the token list per question made
        // a long line quadratic. Each is the same answer as the walk, only found in O(1).
        val isDeclarationKeyword: (Int) -> Boolean = { t[it].isWord("var") || t[it].isWord("val") }
        val keywordAtOrBefore: IntArray = IntArray(n)
        for (k in 0 until n) keywordAtOrBefore[k] = if (isDeclarationKeyword(k)) k else if (k > 0) keywordAtOrBefore[k - 1] else -1
        val keywordAtOrAfter: IntArray = IntArray(n + 1)
        keywordAtOrAfter[n] = -1
        for (k in n - 1 downTo 0) keywordAtOrAfter[k] = if (isDeclarationKeyword(k)) k else keywordAtOrAfter[k + 1]
        // The name of a declaration, read once per keyword (a line of annotations asks about the same `var` again and again).
        val declaredName: MutableMap<Int, String?> = HashMap()
        fun nameOf(keyword: Int): String? = declaredName.getOrPut(keyword) { syntax.declarationName(keyword) }

        // Annotations: SH1 on `Volatile` (and the names it declares), SH3 on `Synchronized`.
        for (k in 0 until n) {
            if (header[k] || t[k].kind != TokenKind.AT) continue
            val annotation: Annotation = syntax.annotation(k) ?: continue
            val volatileEntries: Int = annotation.entries.count { it.segments.last() == "Volatile" || it.segments.last() in volatileAliases }
            repeat(volatileEntries) { hit(SyncHygieneRule.SH1, t[k].line) }
            if (volatileEntries > 0) {
                val limit: Int = t[annotation.end].line + SUPPRESSION_WINDOW
                val j: Int = keywordAtOrAfter[annotation.end + 1]
                if (j >= 0 && t[j].line <= limit) nameOf(j)?.let { names += it }
            }
            if (!test) repeat(annotation.entries.count { it.segments.last() == "Synchronized" }) { hit(SyncHygieneRule.SH3, t[k].line) }
        }

        // A typealias of Volatile or Synchronized: the declaration site is counted once (its uses are not).
        for (k in 0 until n) {
            if (header[k] || !t[k].isWord("typealias") || k + 2 >= n || t[k + 1].kind != TokenKind.IDENT) continue
            var j: Int = k + 2
            if (t[j].isOp("<")) {
                j = syntax.skipTypeArgs(j)
                if (j < 0 || j >= n) continue
            }
            if (!t[j].isOp("=")) continue
            val target: Qualified = syntax.qualified(j + 1) ?: continue
            val targetText: String = target.text
            if (targetText == "Volatile" || targetText in volatileAliases || kotlinVolatileTarget.matches(targetText)) {
                hit(SyncHygieneRule.SH1, t[k].line)
            }
            if (!test && (targetText == "Synchronized" || kotlinSynchronizedAnnotationTarget.matches(targetText))) {
                hit(SyncHygieneRule.SH3, t[k].line)
            }
        }

        // SH3 on qualified runs, aliases and the JVM Semaphore.
        if (!test) {
            var k: Int = 0
            while (k < n) {
                if (header[k] || t[k].kind != TokenKind.IDENT) {
                    k++
                    continue
                }
                val run: Qualified? = syntax.qualified(k)
                if (run == null) {
                    k++
                    continue
                }
                val line: Int = t[k].line
                val last: String = run.segments.last()
                if (last == "synchronized" || last == "newReentrantLock") {
                    var j: Int = run.last + 1
                    if (last == "synchronized" && j < n && !t[j].newlineBefore && t[j].isOp("<")) {
                        j = syntax.skipTypeArgs(j)
                    }
                    if (j in 0 until n && !t[j].newlineBefore && t[j].isOp("(")) hit(SyncHygieneRule.SH3, line)
                }
                repeat(vocabulary.findAll(run.text).count()) { hit(SyncHygieneRule.SH3, line) }
                val first: String = run.segments.first()
                if (!syntax.isConnector(k - 1)) {
                    if (jvmSemaphore && first == "Semaphore") hit(SyncHygieneRule.SH3, line)
                    if (first in syncAliases) hit(SyncHygieneRule.SH3, line)
                }
                k = run.last + 1
            }
        }

        // Registry: `by stateCell(` (also an import alias of it, any type argument).
        for (k in 0 until n) {
            if (header[k] || !t[k].isWord("by")) continue
            val callee: Qualified = syntax.qualified(k + 1) ?: continue
            if (callee.segments.last() !in stateCellNames) continue
            var j: Int = callee.last + 1
            if (j < n && t[j].isOp("<")) j = syntax.skipTypeArgs(j)
            if (j !in 0 until n || !t[j].isOp("(")) continue
            // The name: the nearest `var|val` before the delegate within the three lines above.
            val m: Int = if (k > 0) keywordAtOrBefore[k - 1] else -1
            if (m >= 0 && t[m].line >= t[k].line - SUPPRESSION_WINDOW) nameOf(m)?.let { names += it }
        }

        // Registry: the accessor form, a `var` whose getter reads `.value` of any receiver.
        // The first `.value` read at or after each token, computed once, so that a getter body costs one lookup.
        val nextValueRead = IntArray(n + 1)
        nextValueRead[n] = n
        for (k in n - 1 downTo 0) {
            val read: Boolean = syntax.isConnector(k) && k + 1 < n && t[k + 1].kind == TokenKind.IDENT && t[k + 1].text == "value"
            nextValueRead[k] = if (read) k else nextValueRead[k + 1]
        }
        for (k in 0 until n) {
            if (header[k] || !t[k].isWord("var") || !syntax.memberScope[k]) continue
            val name: String = nameOf(k) ?: continue
            val limit: Int = t[k].line + SUPPRESSION_WINDOW
            var j: Int = k + 1
            while (j < n && t[j].line <= limit) {
                val token: Token = t[j]
                if (token.kind == TokenKind.TPL_CLOSE || syntax.startsOtherDeclaration(j)) break
                if (token.isOp("}") || token.isOp(")") || token.isOp("]")) break
                if (token.isWord("get") && !syntax.isConnector(j - 1) && j + 2 < n && t[j + 1].isOp("(") && t[j + 2].isOp(")")) {
                    if (getterReadsCell(syntax, j + 3, nextValueRead)) names += name
                    break
                }
                val after: Int = syntax.skipGroup(j)
                j = if (after >= 0) after else j + 1
            }
        }
        return FileScan(relativePath, found, syntax, header, sh2Ignore, names, notACell)
    }

    /**
     * Whether the body of the getter whose tokens after `get()` start at [from] (after an optional `: Type`) reads
     * `.value` anywhere: a block body up to its closing brace, or an expression body up to what ends it outside any
     * bracket or template: `;`, a closing bracket, or the next line that starts the setter or another member.
     */
    private fun getterReadsCell(syntax: Syntax, from: Int, nextValueRead: IntArray): Boolean {
        val t: List<Token> = syntax.t
        val n: Int = syntax.n
        var k: Int = from
        if (k < n && t[k].isOp(":")) {
            k++
            var steps: Int = 0
            while (k < n && steps < 64 && !t[k].isOp("=") && !t[k].isOp("{")) {
                if (t[k].kind == TokenKind.TPL_OPEN || t[k].isOp(";") || t[k].isOp("}")) return false
                if ((t[k].isOp("(") || t[k].isOp("[")) && syntax.match[k] >= 0) k = syntax.match[k]
                k++
                steps++
            }
        }
        if (k >= n) return false
        if (t[k].isOp("{")) {
            val close: Int = syntax.match[k]
            return close >= 0 && nextValueRead[k + 1] < close
        }
        if (!t[k].isOp("=")) return false
        val start: Int = k + 1
        var end: Int = start
        while (end < n) {
            val token: Token = t[end]
            if (token.isOp(";") || token.isOp("}") || token.isOp(")") || token.isOp("]")) break
            if (token.kind == TokenKind.TPL_CLOSE || syntax.declarationHead(end)) break
            // Only the next member or the setter ends the expression at a line break: any other line continues it.
            if (end > start && token.newlineBefore && !syntax.leavesOpen(end - 1)) {
                val keyword: Int = syntax.endOfModifiers(end)
                if (syntax.declaresMember(keyword)) break
                if (keyword > end) {
                    end = keyword // a run of modifiers that declares nothing is read once
                    continue
                }
            }
            val after: Int = syntax.skipGroup(end)
            end = if (after >= 0) after else end + 1
        }
        return nextValueRead[start] < end
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Pass 2: SH2 on one file.
    // ---------------------------------------------------------------------------------------------------------------

    /** One candidate statement: the line it is reported on and the lines it spans. */
    private class Statement(val report: Int, val first: Int, val last: Int)

    private fun readModifyWrites(scan: FileScan, declaredIn: Map<String, Set<String>>): List<SyncHygieneViolation> {
        val syntax: Syntax = scan.syntax
        val t: List<Token> = syntax.t
        val n: Int = syntax.n
        val statements: MutableList<Statement> = mutableListOf()
        fun add(report: Int, first: Int, last: Int) {
            statements += Statement(report, minOf(first, report), maxOf(last, report))
        }
        for (k in 0 until n) {
            val token: Token = t[k]
            if (token.kind != TokenKind.IDENT || scan.header[k]) continue
            val declaringFiles: Set<String>? = declaredIn[token.text]
            // `<receiver>.value` needs no declaration: it is a candidate in every file, in the qualified form only.
            if (declaringFiles == null && !(token.text == "value" && syntax.isConnector(k - 1))) continue
            val declaring: Boolean = declaringFiles != null && scan.path in declaringFiles
            val connector: Int = k - 1
            // The receiver: a qualified name has a chain in front of it; `this.name` is the bare name in a declaring file.
            var first: Int = k
            var reportToken: Int = k
            var chain: Chain? = null
            if (syntax.isConnector(connector)) {
                chain = syntax.chainBack(connector) ?: continue
                val exactlyThis: Boolean = chain.first == connector - 1 && t[connector - 1].isWord("this")
                if (exactlyThis && !declaring) continue
                first = chain.first
                reportToken = connector
                if (exactlyThis) chain = null
            } else if (!declaring) {
                continue
            }
            val bounded: Boolean = (chain?.segments ?: 0) <= MAX_CHAIN_SEGMENTS
            // A parenthesised target, `(x)++`, `(this.x) += 1`, `((x)) = (x) + 1` (the compiler warns, KT-70507, but still
            // compiles it), is the same assignment: the tokens before and after the target are read outside its parentheses.
            var open: Int = first - 1
            var close: Int = k + 1
            while (open >= 0 && close < n && syntax.wrapsTarget(open, close)) {
                open--
                close++
            }
            val outer: Int = open + 1 // the first token of the target: its outermost `(`, or the receiver or name itself
            val next: Token? = t.getOrNull(close) // the token after the target
            // Postfix and compound: `x++`, `x += 1`.
            if (next != null && !next.newlineBefore && next.kind == TokenKind.OP && next.text in compoundOperators) {
                add(t[reportToken].line, t[outer].line, next.line)
                continue
            }
            // Prefix: `++x`, `--a.b.x`; the name ends the chain, and the sign is not a postfix of the previous operand.
            val sign: Int = outer - 1
            if (bounded && sign >= 0 && (t[sign].isOp("++") || t[sign].isOp("--")) &&
                !(sign > 0 && !t[sign].newlineBefore && syntax.endsOperand(sign - 1)) &&
                !syntax.isConnector(close) &&
                !(next != null && !next.newlineBefore && (next.isOp("(") || next.isOp("[") || next.isOp("!!")))
            ) {
                add(t[sign].line, t[sign].line, token.line)
                continue
            }
            // Self-assignment: `x = x + 1`, `a.x = (a.x - 1)`.
            if (bounded && next != null && !next.newlineBefore && next.isOp("=")) {
                val before: Token? = t.getOrNull(outer - 1)
                if (before != null && (before.isOp("(") || before.isOp(",") || before.isWord("val") || before.isWord("var"))) {
                    continue // a named argument or an initialiser assigns nothing
                }
                val receiverConnector: Int? = if (chain != null) connector else null
                val operator: Int = selfAssignmentOperator(syntax, close + 1, first, receiverConnector, token.text) ?: continue
                add(t[reportToken].line, t[outer].line, t[operator].line)
            }
        }
        return violations(scan, statements)
    }

    /**
     * The index of the operator of `<left> = <left> <op>` (see [selfAssignmentOperators] and [selfAssignmentInfixes])
     * whose right side starts at token [start], or null. The left receiver is the tokens [first] until [connector] (empty
     * when [connector] is null).
     */
    private fun selfAssignmentOperator(syntax: Syntax, start: Int, first: Int, connector: Int?, nameText: String): Int? {
        val t: List<Token> = syntax.t
        val n: Int = syntax.n
        var parentheses: Int = 0
        while (start + parentheses < n && t[start + parentheses].isOp("(")) parentheses++
        for (j in 0..parentheses) {
            val right: Forward = syntax.chainForward(start + j) ?: continue
            if (t[right.name].text != nameText) continue
            // The receivers are the tokens before the last connector of each side, compared after normalisation.
            val rightEnd: Int = if (right.connector < 0) right.start else right.connector
            val equal: Boolean = syntax.sameReceiver(first, connector ?: first, right.start, rightEnd)
            if (!equal) continue
            var p: Int = right.end
            while (p < n && (t[p].isOp(")") || t[p].isOp("!!"))) p++
            if (p >= n) continue
            val operator: Boolean = (t[p].kind == TokenKind.OP && t[p].text in selfAssignmentOperators) ||
                (t[p].kind == TokenKind.IDENT && !t[p].backticked && t[p].text in selfAssignmentInfixes)
            if (!operator) continue
            // A line break before the operator ends the statement, except inside brackets (the tokenizer has already ruled that:
            // `c = (c` + break + `- 1)` goes on, `c = (c)` + break + `- 1` is complete). Kotlin does not end it before `||`
            // or `&&`.
            if (t[p].newlineBefore && !(t[p].isOp("||") || t[p].isOp("&&"))) continue
            return p
        }
        return null
    }

    /**
     * Turns the candidate statements of one file into violations (one per report line), applying the `guarded-by` and
     * `not-a-cell` markers to each statement by its own span. A `not-a-cell` marker is valid when the statements whose span
     * holds its target line number exactly one, and ambiguous (it then suppresses nothing) when they number more; a
     * statement counts as suppressed only by a valid marker.
     */
    private fun violations(scan: FileScan, statements: List<Statement>): List<SyncHygieneViolation> {
        val found: MutableList<SyncHygieneViolation> = mutableListOf()
        // Candidates per line, from a difference array over the lines: one pass over the statements, whatever their spans.
        val lines: Int = (statements.maxOfOrNull { it.last } ?: -1) + 1
        val change = IntArray(lines + 1)
        for (statement in statements) {
            change[statement.first]++
            change[statement.last + 1]--
        }
        val candidates = IntArray(lines)
        var running = 0
        for (line in 0 until lines) {
            running += change[line]
            candidates[line] = running
        }
        fun candidatesAt(line: Int): Int = if (line < lines) candidates[line] else 0
        // How many lines before each line are the target of a valid marker: "does a valid one match this span" in O(1).
        val validTarget = BooleanArray(lines)
        for ((_, target) in scan.notACell) if (candidatesAt(target) == 1) validTarget[target] = true
        val validBefore = IntArray(lines + 1)
        for (line in 0 until lines) validBefore[line + 1] = validBefore[line] + if (validTarget[line]) 1 else 0
        // The same for the lines a `guarded-by` marker covers.
        val guardedBefore = IntArray(lines + 1)
        for (line in 0 until lines) {
            guardedBefore[line + 1] = guardedBefore[line] + if (scan.covered(scan.sh2Ignore, line)) 1 else 0
        }
        // The lines that lie in a statement no `guarded-by` marker covers: a marker that matches none of them is stale.
        val openBefore = IntArray(lines + 1)
        val openChange = IntArray(lines + 1)
        val hitLines: MutableSet<Int> = sortedSetOf()
        for (statement in statements) {
            if (guardedBefore[statement.last + 1] != guardedBefore[statement.first]) continue
            openChange[statement.first]++
            openChange[statement.last + 1]--
            if (validBefore[statement.last + 1] == validBefore[statement.first]) hitLines += statement.report
        }
        for (line in hitLines) {
            found += SyncHygieneViolation(scan.path, line + 1, SyncHygieneRule.SH2.id, SyncHygieneRule.SH2.advice)
        }
        var open = 0
        for (line in 0 until lines) {
            open += openChange[line]
            openBefore[line + 1] = openBefore[line] + if (open > 0) 1 else 0
        }
        for ((markerLine, target) in scan.notACell) {
            val total: Int = candidatesAt(target)
            if (total > 1) {
                // A marker names ONE foreign type, so it cannot vouch for a line that holds several statements.
                found += SyncHygieneViolation(
                    scan.path, markerLine + 1, SUPPRESSION_RULE,
                    "ambiguous not-a-cell marker: the line it covers holds $total read-modify-write candidates; " +
                        "put each on its own line and mark only the one that is not a cell",
                )
            } else if (total == 0 || openBefore[target + 1] == openBefore[target]) {
                // A not-a-cell marker that covers no hit is stale: it would silently cover a real hit added later.
                found += SyncHygieneViolation(
                    scan.path, markerLine + 1, SUPPRESSION_RULE,
                    "stale not-a-cell marker: the line it covers has no SH2 hit; remove it",
                )
            }
        }
        return found
    }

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
