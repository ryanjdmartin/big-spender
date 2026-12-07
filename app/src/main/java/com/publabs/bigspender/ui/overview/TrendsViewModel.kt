package com.publabs.bigspender.ui.overview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.domain.report.EntryKind
import com.publabs.bigspender.domain.report.GroupBy
import com.publabs.bigspender.domain.report.ReportData
import com.publabs.bigspender.domain.report.ReportService
import com.publabs.bigspender.ui.components.charts.MAX_CHART_SERIES
import com.publabs.bigspender.ui.components.charts.PlotSeries
import com.publabs.bigspender.ui.components.charts.rollingMean
import com.publabs.bigspender.ui.monthAxisLabel
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/** What the trends view is set to. */
data class TrendsConfig(
    val kind: EntryKind = EntryKind.EXPENSE,
    val groupBy: GroupBy = GroupBy.CATEGORY,
    /** Months shown; [ALL] = since the first transaction. */
    val spanMonths: Int = 24,
    /** 1 = the monthly figures; 3 / 6 / 12 = trailing average over that many months. */
    val smoothing: Int = 1,
    /** The month in progress is left out by default: a part month reads as a drop. */
    val includeCurrentMonth: Boolean = false,
    /**
     * Chosen series -> colour slot. Null until the user picks: the largest few are shown meanwhile.
     * A series keeps its slot (and so its colour) for as long as it stays selected.
     */
    val selection: Map<String?, Int>? = null,
) {
    companion object {
        const val ALL = 0
        val SPANS = listOf(12, 24, 36, ALL)
        val SMOOTHINGS = listOf(1, 3, 6, 12)
    }
}

/** One selectable series with its trailing averages (null when the data is shorter than the window). */
data class TrendRow(
    val key: String?,
    val label: String,
    /** Colour slot when selected, else null. */
    val slot: Int?,
    val lastMonthCents: Long,
    val average3: Long?,
    val average6: Long?,
    val average12: Long?,
) {
    /** How the last 3 months compare with the last 12 (0.1 = running 10% higher); null without both. */
    val drift: Double?
        get() = if (average3 == null || average12 == null || average12 == 0L) null else (average3 - average12).toDouble() / average12
}

data class TrendsView(
    val labels: List<String>,
    val lines: List<PlotSeries>,
    val rows: List<TrendRow>,
    val lastMonth: YearMonth,
)

data class TrendsState(
    val config: TrendsConfig = TrendsConfig(),
    /** Null while loading. */
    val view: TrendsView? = null,
    val error: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class TrendsViewModel(
    private val reports: ReportService,
    private val transactions: TransactionRepository,
    private val today: () -> LocalDate = LocalDate::now,
) : ViewModel() {

    private val config = MutableStateFlow(TrendsConfig())

    /** The newest view, kept so toggling a series can resolve the default selection. */
    @Volatile
    private var latest: TrendsView? = null

    private data class Window(val last: YearMonth, val shown: Int)

    private val window = config
        .map { Triple(it.spanMonths, it.includeCurrentMonth, Unit) }
        .distinctUntilChanged()
        .flatMapLatest { (span, includeCurrent, _) ->
            flow {
                val last = YearMonth.from(today()).let { if (includeCurrent) it else it.minusMonths(1) }
                val shown = if (span != TrendsConfig.ALL) span else {
                    val first = transactions.earliestDate()?.let(YearMonth::from) ?: last
                    (ChronoUnit.MONTHS.between(first, last).toInt() + 1).coerceIn(12, MAX_ALL_MONTHS)
                }
                emit(Window(last, shown))
            }
        }

    private val data = window.flatMapLatest { w ->
        // Extra lead months so the trailing average has history behind the first month shown.
        reports.observe(DateRange.trailingMonths(w.last, w.shown + LEAD_MONTHS)).map { w to it }
    }

    val state: StateFlow<TrendsState> = combine(config, data) { c, (w, report) ->
        val view = buildView(report, c, w.shown)
        latest = view
        TrendsState(c, view)
    }
        .flowOn(Dispatchers.Default)
        .catch { emit(TrendsState(config.value, null, it.message ?: "Could not load trends")) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TrendsState())

    fun setKind(kind: EntryKind) = config.update { it.copy(kind = kind, selection = null) }
    fun setGroupBy(groupBy: GroupBy) = config.update { it.copy(groupBy = groupBy, selection = null) }
    fun setSpan(months: Int) = config.update { it.copy(spanMonths = months) }
    fun setSmoothing(window: Int) = config.update { it.copy(smoothing = window) }
    fun setIncludeCurrentMonth(include: Boolean) = config.update { it.copy(includeCurrentMonth = include) }

    /** Selects or deselects a series. Returns false when the chart is already full. */
    fun toggle(key: String?): Boolean {
        var accepted = true
        config.update { c ->
            val current = c.selection ?: latest?.rows?.filter { it.slot != null }?.associate { it.key to it.slot!! }.orEmpty()
            val next = toggled(current, key)
            accepted = next != null
            c.copy(selection = next ?: current)
        }
        return accepted
    }

    companion object {
        const val LEAD_MONTHS = 11
        const val MAX_ALL_MONTHS = 120
        const val DEFAULT_SERIES = 3

        /** [selection] with [key] removed, or added on the lowest free colour slot; null when full. */
        fun toggled(selection: Map<String?, Int>, key: String?): Map<String?, Int>? {
            if (key in selection) return selection - key
            if (selection.size >= MAX_CHART_SERIES) return null
            val slot = (0 until MAX_CHART_SERIES).first { it !in selection.values }
            return selection + (key to slot)
        }

        /**
         * Turns a report covering `shown + LEAD_MONTHS` months into the chart lines (last [shown]
         * months) and the series table. Totals, series and trailing averages are `ReportData`'s;
         * only the optional smoothing of the plotted line is computed here.
         */
        fun buildView(report: ReportData, config: TrendsConfig, shown: Int): TrendsView {
            val months = report.months.takeLast(shown)
            val all = report.series(config.groupBy, config.kind)
            val averages = report.trailingAverages(config.groupBy, config.kind).associateBy { it.key }
            val duplicateNames = all.groupingBy { it.label }.eachCount().filterValues { it > 1 }.keys
            fun labelOf(key: String?, label: String): String {
                if (config.groupBy != GroupBy.SUBCATEGORY || label !in duplicateNames) return label
                val category = report.catalog.subcategories[key]?.categoryName ?: return label
                return "$label ($category)"
            }
            // Rank by what is on screen, so the default picks are the biggest lines in view.
            val ranked = all.sortedByDescending { s -> s.points.takeLast(shown).sumOf { it.amountCents } }
            val selection = config.selection
                ?: ranked.take(DEFAULT_SERIES).mapIndexed { i, s -> s.key to i }.toMap()
            val rows = ranked.map { s ->
                val a = averages[s.key]?.averages.orEmpty()
                TrendRow(
                    key = s.key,
                    label = labelOf(s.key, s.label),
                    slot = selection[s.key],
                    lastMonthCents = s.points.lastOrNull()?.amountCents ?: 0L,
                    average3 = a[3],
                    average6 = a[6],
                    average12 = a[12],
                )
            }
            val lines = ranked.filter { it.key in selection }
                .sortedBy { selection.getValue(it.key) }
                .map { s ->
                    val values = rollingMean(s.points.map { it.amountCents }, config.smoothing).takeLast(shown)
                    PlotSeries(labelOf(s.key, s.label), values, selection.getValue(s.key))
                }
            val labels = months.mapIndexed { i, m -> monthAxisLabel(m, withYear = i == 0 || m.monthValue == 1) }
            return TrendsView(labels, lines, rows, report.months.last())
        }
    }
}
