package com.priyocodex.pyrunner

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

fun interface ConsoleUpdateObserver {
    fun onConsoleUpdated(snapshot: CharSequence)
}

object ConsoleLogStore {

    private const val CONSOLE_FLUSH_DELAY_MS = 24L
    private const val MAX_CONSOLE_LINES = 60
    private const val TRIM_OLDEST_LINES = 30
    private const val MAX_CONSOLE_CHARS = 50_000

    private val mainHandler = Handler(Looper.getMainLooper())
    private val consoleBuffer = SpannableStringBuilder()
    private val pendingLogQueue = ConcurrentLinkedQueue<Pair<LogStream, String>>()
    private val flushScheduled = AtomicBoolean(false)
    private val observers = CopyOnWriteArraySet<ConsoleUpdateObserver>()
    private val ansiRenderer = TermuxAnsiConsoleRenderer()

    @Volatile
    private var appContext: Context? = null

    private val flushRunnable = Runnable {
        flushScheduled.set(false)
        flushInternal()
    }

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    fun addObserver(observer: ConsoleUpdateObserver) {
        observers.add(observer)
        mainHandler.post {
            observer.onConsoleUpdated(SpannableStringBuilder(consoleBuffer))
        }
    }

    fun removeObserver(observer: ConsoleUpdateObserver) {
        observers.remove(observer)
    }

    fun enqueue(stream: LogStream, text: String) {
        if (text.isEmpty()) return
        pendingLogQueue.add(stream to text)
        if (flushScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(flushRunnable, CONSOLE_FLUSH_DELAY_MS)
        }
    }

    fun getSnapshot(): CharSequence {
        return SpannableStringBuilder(consoleBuffer)
    }

    private fun flushInternal() {
        val ctx = appContext ?: return
        var appendedAny = false
        while (true) {
            val item = pendingLogQueue.poll() ?: break
            val defaultColor = when (item.first) {
                LogStream.STDOUT -> ContextCompat.getColor(ctx, R.color.text_console_stdout)
                LogStream.STDERR -> ContextCompat.getColor(ctx, R.color.text_console_stderr)
                LogStream.SYSTEM -> ContextCompat.getColor(ctx, R.color.accent_cyan)
            }
            ansiRenderer.appendChunk(consoleBuffer, item.second, defaultColor)
            appendedAny = true
        }
        if (!appendedAny) return

        trimOldestLinesIfNeeded(consoleBuffer)
        val snapshot = SpannableStringBuilder(consoleBuffer)
        for (observer in observers) {
            observer.onConsoleUpdated(snapshot)
        }
    }

    private fun trimOldestLinesIfNeeded(buffer: SpannableStringBuilder) {
        var newlineCount = 0
        for (i in 0 until buffer.length) {
            if (buffer[i] == '\n') {
                newlineCount++
            }
        }
        if (newlineCount >= MAX_CONSOLE_LINES) {
            val targetRemaining = MAX_CONSOLE_LINES - TRIM_OLDEST_LINES
            val linesToRemove = (newlineCount - targetRemaining).coerceAtLeast(TRIM_OLDEST_LINES)
            var seen = 0
            var cutIndex = 0
            for (i in 0 until buffer.length) {
                if (buffer[i] == '\n') {
                    seen++
                    if (seen >= linesToRemove) {
                        cutIndex = i + 1
                        break
                    }
                }
            }
            if (cutIndex > 0 && cutIndex <= buffer.length) {
                buffer.delete(0, cutIndex)
            }
        }

        if (buffer.length > MAX_CONSOLE_CHARS) {
            val excess = buffer.length - MAX_CONSOLE_CHARS
            val nextNewline = buffer.indexOf('\n', excess)
            val cutEnd = if (nextNewline in excess until buffer.length) nextNewline + 1 else excess
            buffer.delete(0, cutEnd)
        }
    }
}

internal class TermuxAnsiConsoleRenderer {

    private var fgColor: Int? = null
    private var bgColor: Int? = null
    private var isBold = false
    private var isUnderline = false
    private var isReverse = false
    private var pendingTail = ""

    fun appendChunk(target: SpannableStringBuilder, rawText: String, defaultFgColor: Int) {
        val combined = if (pendingTail.isNotEmpty()) {
            val merged = pendingTail + rawText
            pendingTail = ""
            merged
        } else {
            rawText
        }

        val normalized = combined.replace("\r\n", "\n")
        val textStart = extractIncompleteEscapeTail(normalized)
        val processable = if (textStart < normalized.length) {
            pendingTail = normalized.substring(textStart)
            normalized.substring(0, textStart)
        } else {
            normalized
        }

        var index = 0
        val len = processable.length
        val plainSegment = StringBuilder()

        fun flushPlainSegment() {
            if (plainSegment.isEmpty()) return
            val segmentText = plainSegment.toString()
            plainSegment.setLength(0)

            var pos = 0
            while (pos < segmentText.length) {
                val crIndex = segmentText.indexOf('\r', pos)
                val end = if (crIndex == -1) segmentText.length else crIndex
                if (end > pos) {
                    val chunk = segmentText.substring(pos, end)
                    val start = target.length
                    target.append(chunk)
                    applyCurrentStyle(target, start, target.length, defaultFgColor)
                }
                if (crIndex != -1) {
                    val lastNewline = target.lastIndexOf('\n')
                    val lineStart = if (lastNewline == -1) 0 else lastNewline + 1
                    if (lineStart < target.length) {
                        target.delete(lineStart, target.length)
                    }
                    pos = crIndex + 1
                } else {
                    break
                }
            }
        }

        while (index < len) {
            val ch = processable[index]

            if (ch == '\u001B') {
                flushPlainSegment()
                if (index + 1 >= len) {
                    pendingTail = processable.substring(index)
                    break
                }
                val next = processable[index + 1]
                when (next) {
                    '[' -> {
                        val csiEnd = findCsiEnd(processable, index + 2)
                        if (csiEnd == -1) {
                            pendingTail = processable.substring(index)
                            break
                        }
                        val params = processable.substring(index + 2, csiEnd)
                        val finalByte = processable[csiEnd]
                        handleCsiSequence(target, params, finalByte)
                        index = csiEnd + 1
                    }

                    ']' -> {
                        val oscEnd = findOscEnd(processable, index + 2)
                        if (oscEnd == -1) {
                            pendingTail = processable.substring(index)
                            break
                        }
                        index = oscEnd
                    }

                    'c' -> {
                        target.clear()
                        resetAttributes()
                        index += 2
                    }

                    else -> {
                        index += 2
                    }
                }
                continue
            }

            if (ch == '[') {
                val strayMatch = STRAY_SGR_REGEX.matchAt(processable, index)
                if (strayMatch != null) {
                    flushPlainSegment()
                    val inner = strayMatch.groupValues[1]
                    applySgrParams(inner)
                    index = strayMatch.range.last + 1
                    continue
                }
                val strayCursorMatch = STRAY_CSI_REGEX.matchAt(processable, index)
                if (strayCursorMatch != null) {
                    flushPlainSegment()
                    val params = strayCursorMatch.groupValues[1]
                    val finalByte = strayCursorMatch.groupValues[2].first()
                    handleCsiSequence(target, params, finalByte)
                    index = strayCursorMatch.range.last + 1
                    continue
                }
            }

            plainSegment.append(ch)
            index++
        }

        flushPlainSegment()
    }

    private fun extractIncompleteEscapeTail(text: String): Int {
        val escIdx = text.lastIndexOf('\u001B')
        if (escIdx != -1 && text.length - escIdx <= 32) {
            if (escIdx == text.length - 1) return escIdx
            if (text[escIdx + 1] == '[' && findCsiEnd(text, escIdx + 2) == -1) {
                return escIdx
            }
            if (text[escIdx + 1] == ']' && findOscEnd(text, escIdx + 2) == -1) {
                return escIdx
            }
        }
        return text.length
    }

    private fun findCsiEnd(text: String, start: Int): Int {
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (c in '@'..'~') {
                return i
            }
            if (c !in '0'..'?' && c != ' ') {
                return -1
            }
            i++
        }
        return -1
    }

    private fun findOscEnd(text: String, start: Int): Int {
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (c == '\u0007') return i + 1
            if (c == '\u001B' && i + 1 < text.length && text[i + 1] == '\\') return i + 2
            i++
        }
        return -1
    }

    private fun handleCsiSequence(target: SpannableStringBuilder, params: String, finalByte: Char) {
        when (finalByte) {
            'm' -> applySgrParams(params)
            'J' -> {
                if (params == "2" || params == "3" || params.isEmpty()) {
                    target.clear()
                }
            }
            'K' -> {
                if (params == "2") {
                    val lastNewline = target.lastIndexOf('\n')
                    val lineStart = if (lastNewline == -1) 0 else lastNewline + 1
                    if (lineStart < target.length) {
                        target.delete(lineStart, target.length)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun applySgrParams(params: String) {
        if (params.isEmpty()) {
            resetAttributes()
            return
        }

        val codes = params.split(';').map { token ->
            if (token.isEmpty()) 0 else token.toIntOrNull() ?: 0
        }

        var i = 0
        while (i < codes.size) {
            val code = codes[i]
            when (code) {
                0 -> resetAttributes()
                1 -> isBold = true
                4 -> isUnderline = true
                7 -> isReverse = true
                22 -> isBold = false
                24 -> isUnderline = false
                27 -> isReverse = false
                in 30..37 -> fgColor = ANSI_16_PALETTE[code - 30]
                39 -> fgColor = null
                in 40..47 -> bgColor = ANSI_16_PALETTE[code - 40]
                49 -> bgColor = null
                in 90..97 -> fgColor = ANSI_16_PALETTE[8 + (code - 90)]
                in 100..107 -> bgColor = ANSI_16_PALETTE[8 + (code - 100)]
                38, 48 -> {
                    val isForeground = (code == 38)
                    if (i + 2 < codes.size && codes[i + 1] == 5) {
                        val color = xterm256ToColor(codes[i + 2].coerceIn(0, 255))
                        if (isForeground) fgColor = color else bgColor = color
                        i += 2
                    } else if (i + 4 < codes.size && codes[i + 1] == 2) {
                        val r = codes[i + 2].coerceIn(0, 255)
                        val g = codes[i + 3].coerceIn(0, 255)
                        val b = codes[i + 4].coerceIn(0, 255)
                        val color = Color.rgb(r, g, b)
                        if (isForeground) fgColor = color else bgColor = color
                        i += 4
                    }
                }
            }
            i++
        }
    }

    private fun resetAttributes() {
        fgColor = null
        bgColor = null
        isBold = false
        isUnderline = false
        isReverse = false
    }

    private fun applyCurrentStyle(
        target: SpannableStringBuilder,
        start: Int,
        end: Int,
        defaultFgColor: Int
    ) {
        if (start >= end) return

        val resolvedFg = if (isReverse) bgColor ?: Color.parseColor("#070A10") else fgColor ?: defaultFgColor
        val resolvedBg = if (isReverse) fgColor ?: defaultFgColor else bgColor

        target.setSpan(
            ForegroundColorSpan(resolvedFg),
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        if (resolvedBg != null) {
            target.setSpan(
                BackgroundColorSpan(resolvedBg),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        if (isBold) {
            target.setSpan(
                StyleSpan(Typeface.BOLD),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        if (isUnderline) {
            target.setSpan(
                UnderlineSpan(),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun xterm256ToColor(index: Int): Int {
        if (index < 16) return ANSI_16_PALETTE[index]
        if (index < 232) {
            val offset = index - 16
            val rIdx = offset / 36
            val gIdx = (offset % 36) / 6
            val bIdx = offset % 6
            val levels = intArrayOf(0, 95, 135, 175, 215, 255)
            return Color.rgb(levels[rIdx], levels[gIdx], levels[bIdx])
        }
        val gray = 8 + (index - 232) * 10
        return Color.rgb(gray, gray, gray)
    }

    companion object {
        private val STRAY_SGR_REGEX = Regex(
            """\[(0*(?:0|1|2|3|4|7|9|22|23|24|27|29|3[0-9]|4[0-9]|9[0-7]|10[0-7])(?:;\d{1,3})*)m"""
        )
        private val STRAY_CSI_REGEX = Regex(
            """\[(\?\d+[hl]|\d+(?:;\d+)*[JKH])"""
        )

        private val ANSI_16_PALETTE = intArrayOf(
            Color.parseColor("#1E293B"),
            Color.parseColor("#EF4444"),
            Color.parseColor("#22C55E"),
            Color.parseColor("#EAB308"),
            Color.parseColor("#3B82F6"),
            Color.parseColor("#D946EF"),
            Color.parseColor("#06B6D4"),
            Color.parseColor("#E2E8F0"),
            Color.parseColor("#64748B"),
            Color.parseColor("#F87171"),
            Color.parseColor("#4ADE80"),
            Color.parseColor("#FACC15"),
            Color.parseColor("#60A5FA"),
            Color.parseColor("#E879F9"),
            Color.parseColor("#22D3EE"),
            Color.parseColor("#FFFFFF")
        )
    }
}
