package com.publabs.bigspender.ui.importing

import com.publabs.bigspender.AppContainer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.WeakHashMap

/* Small helpers shared by the import, inbox, chat and settings screens. */

/** One instance of [T] per [AppContainer]: state that must outlive a screen (running imports, a pending chat answer). */
class PerContainer<T : Any>(private val create: (AppContainer) -> T) {
    private val instances = WeakHashMap<AppContainer, T>()

    @Synchronized
    fun of(container: AppContainer): T = instances.getOrPut(container) { create(container) }
}

object DateText {
    private val SHORT = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
    private val WITH_YEAR = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH)
    private val DATE_TIME = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.ENGLISH)

    /** "Mar 3", with the year when it is not [today]'s. */
    fun short(date: LocalDate, today: LocalDate = LocalDate.now()): String =
        if (date.year == today.year) SHORT.format(date) else WITH_YEAR.format(date)

    fun dateTime(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DATE_TIME.format(Instant.ofEpochMilli(epochMs).atZone(zone))

    /** "just now", "5 min ago", "3 h ago", then the date and time. */
    fun ago(epochMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val minutes = (nowMs - epochMs) / 60_000
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "$minutes min ago"
            minutes < 24 * 60 -> "${minutes / 60} h ago"
            else -> dateTime(epochMs)
        }
    }
}

fun plural(count: Int, one: String, many: String = one + "s"): String = "$count ${if (count == 1) one else many}"
