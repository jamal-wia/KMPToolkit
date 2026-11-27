package io.github.jamal_wia.kmptoolkit.buildlogic

/** The kinds of [Token] the sync-hygiene tokenizer emits. */
internal enum class TokenKind {
    /** An identifier or keyword, a labelled name (`this@Fake`, `loop@`) or a backtick-quoted name (see [Token.backticked]). */
    IDENT,

    /** An `@` that starts an annotation (every other `@` is part of a label). */
    AT,
    NUMBER,

    /** An operator or any other punctuation character, one token each (never `>>` or `<<`: generics need a single `>`). */
    OP,

    /** A string literal: one token at its opening quote; the expressions of its templates are ordinary tokens after it. */
    STRING,
    CHAR,

    /** The `${` of a template. No chain, statement or type argument crosses it. */
    TPL_OPEN,

    /** The `}` that closes a template. */
    TPL_CLOSE,
}

/**
 * One token of a Kotlin source file. [text] is the identifier's content (without the backticks), the operator, the number
 * or the character literal as written. A string token's text is its literal as written (dollar prefix and quotes included)
 * without the code inside its `${...}` templates, which are tokens of their own (an unterminated string carries its opening
 * quote only); a template token carries its delimiter.
 * [start] and [end] are offsets into the text (those of a string token span its opening quotes only), [endLine] is the line
 * a string literal closes on (otherwise [line]), [line] is
 * 0-based and follows `String.lines()` (a lone CR is a line break too). [newlineBefore] is true when Kotlin would see a
 * statement-ending line break between the previous token and this one, and for the very first token: a line break in
 * whitespace or in a `//` comment counts, a line break inside a block comment does not (a block comment is whitespace to the
 * parser, whatever it holds), and none counts inside `( )` or `[ ]` (a `{ }` block or a `${ }` template inside them turns the
 * rule back on).
 */
internal class Token(
    val kind: TokenKind,
    val text: String,
    val start: Int,
    val end: Int,
    val line: Int,
    val newlineBefore: Boolean,
    val backticked: Boolean,
    val endLine: Int = line,
) {
    fun isOp(value: String): Boolean = kind == TokenKind.OP && text == value

    /** A non-backticked identifier equal to [word]: a keyword is never a backtick-quoted name. */
    fun isWord(word: String): Boolean = kind == TokenKind.IDENT && !backticked && text == word

    override fun toString(): String = "$kind($text)@${line + 1}"
}

/** An open string literal: the index of its token, its text so far and the offset where the next literal part starts. */
private class OpenString(val token: Int, var from: Int) {
    val literal: StringBuilder = StringBuilder()
}

/**
 * The result of [SyncHygieneTokenizer.tokenize]: the [tokens], and the two blanked renderings of the text that the
 * scanner exposes as `stripNonCode` ([code]) and `lineCommentsOnly` ([comments]), both with the input's length, columns
 * and line breaks.
 */
internal class TokenizedFile(
    val tokens: List<Token>,
    val code: String,
    val comments: String,
    private val lineStarts: IntArray,
) {
    /** The number of lines of the text as `String.lines()` counts them. */
    val lineCount: Int get() = lineStarts.size

    /** For each bracket token (`(`, `[`, `{` and their closers) the index of its partner, else -1; `<` and `>` are never matched. */
    val match: IntArray by lazy(LazyThreadSafetyMode.NONE) { matchBrackets() }

    /** For each `${` token the index of the `}` that closes its template, else -1. */
    val templateEnd: IntArray by lazy(LazyThreadSafetyMode.NONE) {
        val result = IntArray(tokens.size) { -1 }
        val open: ArrayList<Int> = ArrayList()
        for ((index, token) in tokens.withIndex()) {
            if (token.kind == TokenKind.TPL_OPEN) {
                open += index
            } else if (token.kind == TokenKind.TPL_CLOSE && open.isNotEmpty()) {
                result[open.removeAt(open.lastIndex)] = index
            }
        }
        result
    }

    private fun matchBrackets(): IntArray {
        val result: IntArray = IntArray(tokens.size) { -1 }
        // The stack holds token indexes of openers; -1 is the frame mark of a template.
        val stack: ArrayList<Int> = ArrayList()
        for ((index, token) in tokens.withIndex()) {
            when (token.kind) {
                TokenKind.TPL_OPEN -> stack += -1
                TokenKind.TPL_CLOSE -> {
                    while (stack.isNotEmpty() && stack.removeAt(stack.lastIndex) != -1) { /* drop the unmatched openers */ }
                }
                TokenKind.OP -> when (token.text) {
                    "(", "[", "{" -> stack += index
                    ")", "]", "}" -> {
                        val top: Int = if (stack.isEmpty()) -1 else stack.last()
                        if (top >= 0 && opens(tokens[top].text, token.text)) {
                            result[top] = index
                            result[index] = top
                            stack.removeAt(stack.lastIndex)
                        }
                    }
                }
                else -> Unit
            }
        }
        return result
    }

    private fun opens(opener: String, closer: String): Boolean =
        (opener == "(" && closer == ")") || (opener == "[" && closer == "]") || (opener == "{" && closer == "}")
}

/**
 * The Kotlin tokenizer behind the sync-hygiene scan. It is one state machine (a context stack of code with a brace depth,
 * plain strings and raw strings, plus immediate scans for line comments, nested block comments, character literals and
 * backtick names) that decides what is code and what is not, and it emits the tokens of the code at the same time as it
 * renders the two blanked projections of the text.
 *
 * Decisions that matter to the scan: comments, string text and character literals are never code, while a `${...}`
 * template is (in an n-dollar string only the last n dollars of a run followed by `{` open one); a backtick name is one
 * identifier whatever its content, and is blanked in [TokenizedFile.code] unless its content is a plain identifier; an
 * unterminated plain string ends at the line end; a lone backtick or quote is punctuation; U+FEFF is whitespace; a first
 * line that starts with `#!` (behind an optional byte order mark) is a comment, as Kotlin lexes it, and is blank in both
 * projections.
 */
internal object SyncHygieneTokenizer {

    /** Multi-character operators, longest first within the same length class. */
    private val longOperators: List<String> = listOf(
        "===", "!==", "..<",
        "?.", "?:", "::", "->", "++", "--", "+=", "-=", "*=", "/=", "%=", "==", "!=", "<=", ">=", "&&", "||", "..", "!!",
    )

    /** A backtick token whose content is a plain identifier is code (a keyword-named property); a test name is not. */
    /** The words that take a `@label` right after them (`this@Fake`, `return@run`): the only place `ident@ident` is one token. */
    private val labelledWords: Set<String> = setOf("this", "super", "return", "break", "continue")

    private val plainIdentifier: Regex = Regex("""[\p{L}_][\p{L}\p{N}_$]*""")

    fun isPlainIdentifier(text: String): Boolean = plainIdentifier.matches(text)

    // Identifier characters are classified by code point: a letter outside the Basic Multilingual Plane is a surrogate pair
    // in the text, and two UTF-16 units that are each no letter would split the name into one-character operators.
    private fun isIdentStart(cp: Int): Boolean = Character.isLetter(cp) || cp == '_'.code || cp == '$'.code

    private fun isIdentPart(cp: Int): Boolean = Character.isLetterOrDigit(cp) || cp == '_'.code || cp == '$'.code

    /** The index after the identifier characters that start at [from] (a lone surrogate is no letter and ends it). */
    private fun identEnd(text: String, from: Int): Int {
        var j: Int = from
        while (j < text.length) {
            val cp: Int = text.codePointAt(j)
            if (!isIdentPart(cp)) break
            j += Character.charCount(cp)
        }
        return j
    }

    private fun isBlankChar(c: Char): Boolean = c.isWhitespace() || c == '﻿'

    fun tokenize(text: String): TokenizedFile {
        val lineStarts: IntArray = lineStartsOf(text)
        fun lineOf(offset: Int): Int {
            val at: Int = java.util.Arrays.binarySearch(lineStarts, offset)
            return if (at >= 0) at else -at - 2
        }
        val code: StringBuilder = StringBuilder(text.length)
        val comments: StringBuilder = StringBuilder(text.length)
        val tokens: MutableList<Token> = ArrayList()
        // The context stack: 'c' code (with its brace depth in [depths]), 's' plain string, 'r' raw string.
        val contexts: ArrayDeque<Char> = ArrayDeque()
        val depths: ArrayDeque<Int> = ArrayDeque()
        // Parallel to [contexts]: the `$` count of a string's multi-dollar prefix (`$$"..."` is 2), 0 for code.
        val dollars: ArrayDeque<Int> = ArrayDeque()
        contexts.addLast('c')
        depths.addLast(0)
        dollars.addLast(0)
        var i: Int = 0
        // The offset where the previous token (or a closed string) ended: a line break after it makes the next token a
        // `newlineBefore` one.
        var lastEnd: Int = 0
        // The open brackets: '(' for a `(` or `[` (no statement ends at a line break there), '{' for a `{` or a `${`.
        val nest: ArrayDeque<Char> = ArrayDeque()
        // Whether a line break between [from] and [to] (only whitespace and comments lie there) ends a statement: a `//`
        // comment ends at its line break, which counts; a block comment is skipped whole, its line breaks do not count.
        fun hasBreak(from: Int, to: Int): Boolean {
            var k: Int = from
            while (k < to) {
                val ch: Char = text[k]
                when {
                    text.startsWith("//", k) -> while (k < to && text[k] != '\n' && text[k] != '\r') k++
                    text.startsWith("/*", k) -> {
                        var depth: Int = 0
                        do {
                            when {
                                text.startsWith("/*", k) -> { depth++; k += 2 }
                                text.startsWith("*/", k) -> { depth--; k += 2 }
                                else -> k++
                            }
                        } while (depth > 0 && k < to)
                    }
                    ch == '\n' || ch == '\r' -> return true
                    else -> k++
                }
            }
            return false
        }
        fun emit(kind: TokenKind, content: String, start: Int, end: Int, backticked: Boolean = false) {
            val insideBrackets: Boolean = nest.isNotEmpty() && nest.last() == '('
            val breakBefore: Boolean = tokens.isEmpty() || (!insideBrackets && hasBreak(lastEnd, start))
            tokens += Token(kind, content, start, end, lineOf(start), breakBefore, backticked)
            lastEnd = end
        }
        // The open string literals, innermost last: each collects its text up to a template and again after it.
        val strings: ArrayDeque<OpenString> = ArrayDeque()
        fun literalPart(to: Int) {
            val open: OpenString = strings.last()
            open.literal.append(text, open.from, to)
        }
        fun closeString(to: Int) {
            literalPart(to)
            val open: OpenString = strings.removeLast()
            val token: Token = tokens[open.token]
            tokens[open.token] = Token(
                token.kind, open.literal.toString(), token.start, token.end, token.line, token.newlineBefore,
                token.backticked, endLine = lineOf(maxOf(token.start, to - 1)),
            )
        }
        fun dollarPrefix(at: Int): Int {
            var n: Int = 0
            while (at - n - 1 >= 0 && text[at - n - 1] == '$') n++
            return n
        }
        // Projections. Code characters stay in [code] and are blanked in [comments]; the characters of a `//` comment do
        // the opposite; everything else is blank in both. A line break is never blanked.
        fun codeChars(count: Int) {
            repeat(count) {
                val c: Char = text[i]
                code.append(c)
                comments.append(if (c == '\n' || c == '\r') c else ' ')
                i++
            }
        }
        fun blank(count: Int) {
            repeat(count) {
                val c: Char = text[i]
                val b: Char = if (c == '\n' || c == '\r') c else ' '
                code.append(b)
                comments.append(b)
                i++
            }
        }
        fun commentChars(count: Int) {
            repeat(count) {
                val c: Char = text[i]
                code.append(if (c == '\n' || c == '\r') c else ' ')
                comments.append(c)
                i++
            }
        }
        // A `$` run inside a string. In a string with an n-dollar prefix (n >= 1) a template starts with exactly the LAST n
        // dollars of a run followed by `{`; any other `$` is literal text (`$$"..."` makes a lone `${` a literal).
        fun stringDollar() {
            var run: Int = 0
            while (i + run < text.length && text[i + run] == '$') run++
            val n: Int = maxOf(1, dollars.last())
            if (run >= n && i + run < text.length && text[i + run] == '{') {
                literalPart(i + run + 1)
                emit(TokenKind.TPL_OPEN, "\${", i, i + run + 1)
                blank(run + 1)
                nest.addLast('{')
                contexts.addLast('c'); depths.addLast(0); dollars.addLast(0)
            } else {
                blank(run)
            }
        }
        // A shebang line is a comment to Kotlin: nothing on it opens a string or a block comment, and it holds no marker.
        if (text.startsWith("#!") || text.startsWith("\uFEFF#!")) {
            while (i < text.length && text[i] != '\n' && text[i] != '\r') blank(1)
        }
        while (i < text.length) {
            val c: Char = text[i]
            when (contexts.last()) {
                'c' -> when {
                    text.startsWith("//", i) -> {
                        // A line comment ends at ANY line break (LF, CR, CRLF), as `String.lines()` and the compiler have it.
                        while (i < text.length && text[i] != '\n' && text[i] != '\r') commentChars(1)
                    }
                    c == '`' -> {
                        // A backtick identifier. A test name (it holds a space, `/*`, a quote or the name of a primitive) is a
                        // name, never code, so it is blanked up to the closing backtick in the projection. One whose content
                        // is a plain identifier (`object`, `in`: the only spelling of a keyword-named property) is code: only
                        // the two backticks are blanked. Either way it is one IDENT token carrying its content.
                        // One scan, from the opening backtick to the closing one or the first line break of THAT line, so the
                        // cost of a backtick is the length of its own name and a long line of them stays linear.
                        var end: Int = i + 1
                        while (end < text.length && text[end] != '`' && text[end] != '\n' && text[end] != '\r') end++
                        if (end < text.length && text[end] == '`') {
                            val content: String = text.substring(i + 1, end)
                            if (content.isNotEmpty()) emit(TokenKind.IDENT, content, i, end + 1, backticked = true)
                            if (plainIdentifier.matches(content)) {
                                blank(1); codeChars(end - i); blank(1)
                            } else {
                                blank(end - i + 1)
                            }
                        } else {
                            emit(TokenKind.OP, "`", i, i + 1)
                            codeChars(1)
                        }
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
                        emit(TokenKind.STRING, "\"\"\"", i, i + 3)
                        strings.addLast(OpenString(tokens.lastIndex, i - n))
                        blank(3)
                        contexts.addLast('r'); dollars.addLast(n)
                    }
                    c == '"' -> {
                        val n: Int = dollarPrefix(i)
                        emit(TokenKind.STRING, "\"", i, i + 1)
                        strings.addLast(OpenString(tokens.lastIndex, i - n))
                        blank(1)
                        contexts.addLast('s'); dollars.addLast(n)
                    }
                    c == '\'' -> {
                        // A character literal: 'x', '\n', 'ሴ'. Anything else is a lone quote, left alone.
                        val end: Int = if (text.startsWith("'\\", i)) text.indexOf('\'', i + 3) else i + 2
                        if (end in (i + 2)..minOf(text.length - 1, i + 8) && text[end] == '\'') {
                            emit(TokenKind.CHAR, text.substring(i, end + 1), i, end + 1)
                            blank(end - i + 1)
                        } else {
                            emit(TokenKind.OP, "'", i, i + 1)
                            codeChars(1)
                        }
                    }
                    c == '{' -> {
                        depths[depths.lastIndex] = depths.last() + 1
                        emit(TokenKind.OP, "{", i, i + 1)
                        nest.addLast('{')
                        codeChars(1)
                    }
                    c == '}' -> {
                        if (depths.last() == 0 && contexts.size > 1) {
                            // The end of a `${ ... }` template: back to the string that opened it.
                            contexts.removeLast(); depths.removeLast(); dollars.removeLast()
                            strings.last().from = i
                            emit(TokenKind.TPL_CLOSE, "}", i, i + 1)
                            while (nest.isNotEmpty() && nest.removeLast() != '{') { /* drop the unclosed brackets of the template */ }
                            blank(1)
                        } else {
                            depths[depths.lastIndex] = depths.last() - 1
                            emit(TokenKind.OP, "}", i, i + 1)
                            while (nest.isNotEmpty() && nest.removeLast() != '{') { /* drop the unclosed brackets of the block */ }
                            codeChars(1)
                        }
                    }
                    isBlankChar(c) -> codeChars(1)
                    isIdentStart(text.codePointAt(i)) -> {
                        val j: Int = identEnd(text, i)
                        // A `$` run directly before a quote is the prefix of a multi-dollar string, not part of the name.
                        var nameEnd: Int = j
                        if (j < text.length && text[j] == '"') while (nameEnd > i && text[nameEnd - 1] == '$') nameEnd--
                        var tokenEnd: Int = nameEnd
                        var content: String = text.substring(i, nameEnd)
                        // A label: `this@Fake`, `return@forEach` is one token; `loop@ for` too. Only the words that take a label
                        // fuse with a following name: in `private@Volatile` or `@JvmField@Volatile` the `@` starts an annotation.
                        if (nameEnd == j && j < text.length && text[j] == '@') {
                            val k: Int = j + 1
                            if (k < text.length && isIdentStart(text.codePointAt(k))) {
                                if (content in labelledWords) {
                                    tokenEnd = identEnd(text, k)
                                }
                            } else if (k >= text.length || isBlankChar(text[k])) {
                                tokenEnd = j + 1
                            }
                            content = text.substring(i, tokenEnd)
                        }
                        if (tokenEnd > i) emit(TokenKind.IDENT, content, i, tokenEnd)
                        codeChars(maxOf(tokenEnd, j) - i)
                    }
                    c.isDigit() -> {
                        var j: Int = i
                        // Only a decimal literal has an exponent; in `0xE+x` the `E` is a hex digit and `+` an operator.
                        val prefixed: Boolean = c == '0' && i + 1 < text.length && text[i + 1].let { it == 'x' || it == 'X' || it == 'b' || it == 'B' }
                        while (j < text.length) {
                            val ch: Char = text[j]
                            val digitAfterDot: Boolean = ch == '.' && j + 1 < text.length && text[j + 1].isDigit()
                            val exponentSign: Boolean = !prefixed && (ch == '+' || ch == '-') && j > i &&
                                (text[j - 1] == 'e' || text[j - 1] == 'E') && j + 1 < text.length && text[j + 1].isDigit()
                            if (ch.isLetterOrDigit() || ch == '_' || digitAfterDot || exponentSign) j++ else break
                        }
                        emit(TokenKind.NUMBER, text.substring(i, j), i, j)
                        codeChars(j - i)
                    }
                    c == '@' -> {
                        emit(TokenKind.AT, "@", i, i + 1)
                        codeChars(1)
                    }
                    else -> {
                        val op: String = longOperators.firstOrNull { text.startsWith(it, i) } ?: c.toString()
                        emit(TokenKind.OP, op, i, i + op.length)
                        if (op == "(" || op == "[") nest.addLast('(')
                        else if ((op == ")" || op == "]") && nest.isNotEmpty() && nest.last() == '(') nest.removeLast()
                        codeChars(op.length)
                    }
                }
                's' -> when {
                    c == '\\' -> blank(minOf(2, text.length - i))
                    c == '"' -> { closeString(i + 1); blank(1); contexts.removeLast(); dollars.removeLast(); lastEnd = i }
                    c == '$' -> stringDollar()
                    c == '\n' || c == '\r' -> {
                        // Unterminated: recover at the line end.
                        strings.removeLast() // its token keeps the opening quote only
                        lastEnd = i
                        blank(1); contexts.removeLast(); dollars.removeLast()
                    }
                    else -> blank(1)
                }
                else -> when {
                    text.startsWith("\"\"\"", i) -> {
                        // A raw string ends at the LAST quote of a run: `"""say "hi""""` holds `say "hi"`.
                        var run: Int = 0
                        while (i + run < text.length && text[i + run] == '"') run++
                        closeString(i + run)
                        blank(run)
                        contexts.removeLast(); dollars.removeLast()
                        lastEnd = i
                    }
                    c == '$' -> stringDollar()
                    else -> blank(1)
                }
            }
        }
        return TokenizedFile(tokens, code.toString(), comments.toString(), lineStarts)
    }

    /** The start offset of every line of [text] as `String.lines()` splits it (CRLF, LF and a lone CR each end a line). */
    private fun lineStartsOf(text: String): IntArray {
        val starts: ArrayList<Int> = ArrayList()
        starts += 0
        var k: Int = 0
        while (k < text.length) {
            val c: Char = text[k]
            if (c == '\n') starts += k + 1
            else if (c == '\r') {
                if (k + 1 < text.length && text[k + 1] == '\n') k++
                starts += k + 1
            }
            k++
        }
        return starts.toIntArray()
    }
}
