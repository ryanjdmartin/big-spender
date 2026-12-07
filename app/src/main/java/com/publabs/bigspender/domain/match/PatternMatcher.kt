package com.publabs.bigspender.domain.match

import java.util.concurrent.ConcurrentHashMap

/**
 * The one definition of how a rule pattern matches a bank descriptor, shared by category rules
 * and exclusion rules: case-insensitive, as a substring when [isRegex] is false and with
 * `containsMatchIn` when true. A blank pattern or an invalid regex matches nothing (never throws).
 */
object PatternMatcher {
    private val cache = ConcurrentHashMap<String, CompiledPattern>()

    private class CompiledPattern(val regex: Regex?)

    fun matches(pattern: String, isRegex: Boolean, text: String): Boolean {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return false
        if (!isRegex) return text.contains(trimmed, ignoreCase = true)
        val regex = compile(trimmed) ?: return false
        return try {
            regex.containsMatchIn(text)
        } catch (e: StackOverflowError) {
            false // pathological user regex on a long descriptor
        }
    }

    /** True when [pattern] can be used: non-blank and, for a regex, syntactically valid. */
    fun isValid(pattern: String, isRegex: Boolean): Boolean {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return false
        return !isRegex || compile(trimmed) != null
    }

    private fun compile(pattern: String): Regex? {
        if (cache.size > MAX_CACHE) cache.clear()
        return cache.getOrPut(pattern) {
            CompiledPattern(runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull())
        }.regex
    }

    private const val MAX_CACHE = 500
}
