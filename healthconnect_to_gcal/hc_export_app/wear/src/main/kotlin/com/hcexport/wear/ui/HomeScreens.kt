package com.hcexport.wear.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Text
import com.hcexport.shared.ClassDto
import com.hcexport.shared.JournalItemDto
import com.hcexport.shared.Snapshot
import com.hcexport.wear.update.WatchUpdates
import kotlinx.coroutines.delay
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle as JavaTextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

private enum class CalendarMode(val label: String) { DAY("Day"), WEEK("Week"), MONTH("Month") }

/**
 * The four full-screen widgets — journal, workouts, records and settings —
 * paged horizontally. Each page owns the whole round screen; nothing is
 * shared between two. The four-segment line on the right is the position
 * indicator: it appears while the pager moves and fades a second after it
 * settles.
 */
@Composable
fun HomeScreen(
    snapshot: Snapshot?,
    refreshing: Boolean,
    onJournal: () -> Unit,
    onWorkouts: () -> Unit,
    onRecords: () -> Unit,
    onSettings: () -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { WatchUpdates.ensureChecked(context) }
    val today = LocalDate.now().toString()
    val todayItems = snapshot?.days?.firstOrNull { it.date == today }?.items.orEmpty()
    val workoutsToday = todayItems.filter { it.kind == "workout" }
    val lifts = snapshot?.records?.weights?.map { it.exerciseName }?.distinct()?.size ?: 0
    val benchmarks = snapshot?.records?.benchmarks?.size ?: 0
    WatchBackground(accent = Teal) {
        val listState = rememberScalingLazyListState()
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            autoCentering = null,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 36.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("HC SYNC", style = LabelStyle, color = Teal)
                    Text(
                        LocalDate.now()
                            .format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault()))
                            .uppercase() +
                            " · " + when {
                                refreshing -> "SYNCING…"
                                snapshot == null -> "WAITING FOR PHONE"
                                else -> "UPDATED ${relativeTime(snapshot.updatedAt)}"
                            },
                        style = TinyLabelStyle,
                        color = Slate,
                        maxLines = 1,
                    )
                }
            }
            item {
                WidgetCard(
                    title = "Journal",
                    subtitle = if (todayItems.isEmpty()) {
                        "Nothing logged today"
                    } else {
                        todayItems.joinToString(" · ") { it.title }
                    },
                    accent = Teal,
                    onClick = onJournal,
                )
            }
            item {
                WidgetCard(
                    title = "Workouts",
                    subtitle = if (workoutsToday.isEmpty()) {
                        "No workout today"
                    } else {
                        workoutsToday.joinToString(" · ") { it.title }
                    },
                    accent = Amber,
                    onClick = onWorkouts,
                )
            }
            item {
                WidgetCard(
                    title = "Records",
                    subtitle = if (lifts + benchmarks == 0) {
                        "No records yet"
                    } else {
                        "$lifts lifts · $benchmarks benchmarks"
                    },
                    accent = Periwinkle,
                    onClick = onRecords,
                )
            }
            item {
                WidgetCard(
                    title = "Settings",
                    subtitle = "Watch ${com.hcexport.wear.update.WatchUpdate.installedVersionName(context)} · sync and updates",
                    accent = Slate,
                    onClick = onSettings,
                )
            }
            if (snapshot == null && !refreshing) {
                item { RoundAction("Try again", Teal, onRefresh) }
            }
        }
    }
}

/**
 * One widget on the home screen: a big, full-width target with a title, a
 * one-line summary and the widget's accent.
 */
@Composable
private fun WidgetCard(
    title: String,
    subtitle: String,
    accent: Color,
    onClick: () -> Unit,
) {
    WatchCard(
        accent = accent,
        onClick = onClick,
        modifier = Modifier.heightIn(min = 74.dp),
        contentPadding = 13.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .width(4.dp)
                    .height(40.dp)
                    .clip(RoundedCornerShape(50))
                    .background(accent)
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = TitleStyle.copy(fontSize = 20.sp, lineHeight = 22.sp),
                    color = Snow,
                    maxLines = 1,
                )
                Spacer(Modifier.height(1.dp))
                Text(
                    subtitle,
                    style = CaptionStyle,
                    color = Mist,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(6.dp))
            Text("›", style = TitleStyle, color = accent)
        }
    }
}

/** A widget's own header: the big back chip and its name. */
@Composable
private fun WidgetTop(
    title: String,
    accent: Color,
    onBack: () -> Unit,
    gear: Boolean = false,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        BackGlyph(onBack)
        Spacer(Modifier.width(9.dp))
        if (gear) {
            GearGlyph(28.dp, accent)
            Spacer(Modifier.width(7.dp))
        }
        Text(title, style = LabelStyle, color = accent, maxLines = 1)
    }
}

/**
 * Day / Week / Month as large square buttons — at this size they sit well
 * below the bezel and are a comfortable target mid-workout.
 */
@Composable
private fun BigTabs(mode: CalendarMode, accent: Color, onChange: (CalendarMode) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CalendarMode.entries.forEach { candidate ->
            val selected = candidate == mode
            val shape = RoundedCornerShape(16.dp)
            Box(
                Modifier
                    .weight(1f)
                    .height(52.dp)
                    .clip(shape)
                    .background(if (selected) accent.copy(alpha = 0.22f) else CardHigh)
                    .border(1.dp, if (selected) accent.copy(alpha = 0.65f) else Hairline, shape)
                    .clickable { onChange(candidate) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    candidate.label.uppercase(),
                    style = TitleSmallStyle.copy(fontSize = 11.sp, lineHeight = 13.sp),
                    color = if (selected) accent else Slate,
                )
            }
        }
    }
}

// ── Journal / Workouts ──────────────────────────────────────────────────────

@Composable
private fun DayPage(
    title: String,
    accent: Color,
    snapshot: Snapshot?,
    refreshing: Boolean,
    filter: (JournalItemDto) -> Boolean,
    emptyLabel: String,
    onBack: () -> Unit,
    onEntry: (date: String, key: String) -> Unit,
    onRefresh: () -> Unit,
) {
    WatchBackground(accent = accent) {
        if (snapshot == null) {
            val emptyState = rememberScalingLazyListState()
            ScalingLazyColumn(
                state = emptyState,
                modifier = Modifier.fillMaxSize(),
                autoCentering = null,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item { WidgetTop(title, accent, onBack) }
                item {
                    EmptyMessage(
                        "Waiting for the phone",
                        if (refreshing) {
                            "Reading the latest snapshot…"
                        } else {
                            "Sync on the phone to send the journal and your workouts."
                        },
                    )
                }
                item { RoundAction("Try again", accent, onRefresh) }
            }
            return@WatchBackground
        }

        var modeName by rememberSaveable { mutableStateOf(CalendarMode.DAY.name) }
        var selectedIso by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
        val mode = CalendarMode.valueOf(modeName)
        val selected = runCatching { LocalDate.parse(selectedIso) }.getOrDefault(LocalDate.now())
        val itemsByDate = remember(snapshot) {
            snapshot.days.associate { day -> day.date to day.items }
        }
        val firstDay = remember(snapshot) {
            DayOfWeek.of(snapshot.settings.firstDayOfWeek.coerceIn(1, 7))
        }
        val entries = itemsByDate[selectedIso].orEmpty().filter(filter)

        val listState = rememberScalingLazyListState()
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            autoCentering = null,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 26.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { WidgetTop(title, accent, onBack) }
            item {
                BigTabs(mode, accent) { modeName = it.name }
            }
            item {
                CalendarBlock(
                    mode = mode,
                    selected = selected,
                    firstDay = firstDay,
                    itemsByDate = itemsByDate,
                    filter = filter,
                    accent = accent,
                    onSelect = { selectedIso = it.toString() },
                )
            }
            if (mode != CalendarMode.DAY) {
                item { DayHeading(selected, entries.size, accent) }
            }
            if (entries.isEmpty()) {
                item {
                    Spacer(Modifier.height(4.dp))
                    EmptyMessage(emptyLabel, "Pick another day above.")
                }
            } else {
                items(entries, key = { it.key }) { item ->
                    EntryPill(item = item, onClick = { onEntry(item.date, item.key) })
                }
            }
            item {
                Spacer(Modifier.height(2.dp))
                Text(
                    "UPDATED ${relativeTime(snapshot.updatedAt)}",
                    modifier = Modifier.fillMaxWidth(),
                    style = TinyLabelStyle,
                    color = Slate,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
fun JournalScreen(
    snapshot: Snapshot?,
    refreshing: Boolean,
    onBack: () -> Unit,
    onEntry: (date: String, key: String) -> Unit,
    onRefresh: () -> Unit,
) = DayPage(
    title = "JOURNAL",
    accent = Teal,
    snapshot = snapshot,
    refreshing = refreshing,
    filter = { true },
    emptyLabel = "Nothing on this day",
    onBack = onBack,
    onEntry = onEntry,
    onRefresh = onRefresh,
)

@Composable
fun WorkoutsScreen(
    snapshot: Snapshot?,
    refreshing: Boolean,
    onBack: () -> Unit,
    onEntry: (date: String, key: String) -> Unit,
    onRefresh: () -> Unit,
) = DayPage(
    title = "WORKOUTS",
    accent = Amber,
    snapshot = snapshot,
    refreshing = refreshing,
    filter = { it.kind == "workout" },
    emptyLabel = "No workout on this day",
    onBack = onBack,
    onEntry = onEntry,
    onRefresh = onRefresh,
)

// ── The calendar block ──────────────────────────────────────────────────────

@Composable
private fun CalendarBlock(
    mode: CalendarMode,
    selected: LocalDate,
    firstDay: DayOfWeek,
    itemsByDate: Map<String, List<JournalItemDto>>,
    filter: (JournalItemDto) -> Boolean,
    accent: Color,
    onSelect: (LocalDate) -> Unit,
) {
    fun hasEntries(date: LocalDate): Boolean =
        itemsByDate[date.toString()].orEmpty().any(filter)

    when (mode) {
        CalendarMode.DAY -> DayNav(selected, accent, onSelect)
        CalendarMode.WEEK -> WeekStrip(selected, firstDay, accent, ::hasEntries, onSelect)
        CalendarMode.MONTH -> MonthGrid(selected, firstDay, accent, ::hasEntries, onSelect)
    }
}

@Composable
private fun DayNav(selected: LocalDate, accent: Color, onSelect: (LocalDate) -> Unit) {
    val today = LocalDate.now()
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CalendarArrow("‹", accent) { onSelect(selected.minusDays(1)) }
        Column(
            Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                if (selected == today) "TODAY" else {
                    selected.dayOfWeek.getDisplayName(JavaTextStyle.FULL, Locale.getDefault()).uppercase()
                },
                style = TinyLabelStyle,
                color = accent,
            )
            Text(
                selected.format(DateTimeFormatter.ofPattern("d MMMM", Locale.getDefault())),
                style = TitleSmallStyle,
                color = Snow,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        CalendarArrow("›", accent) { onSelect(selected.plusDays(1)) }
    }
}

@Composable
private fun WeekStrip(
    selected: LocalDate,
    firstDay: DayOfWeek,
    accent: Color,
    hasEntries: (LocalDate) -> Boolean,
    onSelect: (LocalDate) -> Unit,
) {
    val start = selected.with(TemporalAdjusters.previousOrSame(firstDay))
    val days = (0 until 7).map { start.plusDays(it.toLong()) }
    val today = LocalDate.now()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CalendarArrow("‹", accent) { onSelect(selected.minusWeeks(1)) }
            Text(
                start.format(DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())) +
                    " – " +
                    days.last().format(DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())),
                modifier = Modifier.weight(1f),
                style = TinyLabelStyle,
                color = Slate,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            CalendarArrow("›", accent) { onSelect(selected.plusWeeks(1)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            days.forEach { day ->
                val selectedDay = day == selected
                val shape = RoundedCornerShape(14.dp)
                Column(
                    Modifier
                        .weight(1f)
                        .clip(shape)
                        .background(if (selectedDay) accent.copy(alpha = 0.20f) else CardHigh)
                        .border(
                            1.dp,
                            if (selectedDay) accent else Hairline,
                            shape,
                        )
                        .clickable { onSelect(day) }
                        .padding(vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        day.dayOfWeek.getDisplayName(JavaTextStyle.NARROW, Locale.getDefault()),
                        style = TinyLabelStyle,
                        color = if (selectedDay) accent else Slate,
                    )
                    Text(
                        day.dayOfMonth.toString(),
                        style = TitleSmallStyle,
                        color = when {
                            selectedDay -> Snow
                            day == today -> accent
                            else -> Mist
                        },
                    )
                    Box(
                        Modifier
                            .size(3.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    hasEntries(day) -> accent
                                    else -> Color.Transparent
                                }
                            )
                    )
                }
            }
        }
    }
}

@Composable
private fun MonthGrid(
    selected: LocalDate,
    firstDay: DayOfWeek,
    accent: Color,
    hasEntries: (LocalDate) -> Boolean,
    onSelect: (LocalDate) -> Unit,
) {
    val month = YearMonth.from(selected)
    val today = LocalDate.now()
    val leading = (month.atDay(1).dayOfWeek.value - firstDay.value + 7) % 7
    val cells = leading + month.lengthOfMonth()
    val rows = (cells + 6) / 7
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CalendarArrow("‹", accent) { onSelect(selected.minusMonths(1)) }
            Text(
                month.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault()))
                    .uppercase(),
                modifier = Modifier.weight(1f),
                style = TinyLabelStyle,
                color = Slate,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            CalendarArrow("›", accent) { onSelect(selected.plusMonths(1)) }
        }
        Row(Modifier.fillMaxWidth()) {
            repeat(7) { index ->
                Text(
                    firstDay.plus(index.toLong())
                        .getDisplayName(JavaTextStyle.NARROW, Locale.getDefault()),
                    modifier = Modifier.weight(1f),
                    style = TinyLabelStyle,
                    color = Slate,
                    textAlign = TextAlign.Center,
                )
            }
        }
        repeat(rows) { row ->
            Row(Modifier.fillMaxWidth()) {
                repeat(7) { column ->
                    val index = row * 7 + column
                    val dayNumber = index - leading + 1
                    if (dayNumber in 1..month.lengthOfMonth()) {
                        val day = month.atDay(dayNumber)
                        val selectedDay = day == selected
                        Column(
                            Modifier
                                .weight(1f)
                                .height(24.dp)
                                .padding(1.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (selectedDay) accent.copy(alpha = 0.20f)
                                    else Color.Transparent
                                )
                                .border(
                                    1.dp,
                                    if (selectedDay) accent else Color.Transparent,
                                    RoundedCornerShape(10.dp),
                                )
                                .clickable { onSelect(day) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                dayNumber.toString(),
                                style = CaptionStyle,
                                color = when {
                                    selectedDay -> Snow
                                    day == today -> accent
                                    else -> Mist
                                },
                                maxLines = 1,
                            )
                            Box(
                                Modifier
                                    .size(3.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (hasEntries(day)) accent.copy(alpha = 0.8f)
                                        else Color.Transparent
                                    )
                            )
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarArrow(glyph: String, accent: Color, onClick: () -> Unit) {
    Box(
        Modifier
            .size(24.dp)
            .clip(CircleShape)
            .background(CardHigh)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(glyph, style = TitleSmallStyle, color = accent)
    }
}

@Composable
private fun DayHeading(selected: LocalDate, count: Int, accent: Color) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            prettyDate(selected.toString()).uppercase(),
            style = TinyLabelStyle,
            color = accent,
            modifier = Modifier.weight(1f),
        )
        Text(
            if (count == 1) "1 ENTRY" else "$count ENTRIES",
            style = TinyLabelStyle,
            color = Slate,
        )
    }
}

// ── An entry as a tall pill ─────────────────────────────────────────────────

@Composable
private fun EntryPill(item: JournalItemDto, onClick: () -> Unit) {
    val accent = entryAccent(item)
    val shape = RoundedCornerShape(26.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 96.dp)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(accent.copy(alpha = 0.20f), CardHigh, Card)
                )
            )
            .border(1.dp, accent.copy(alpha = 0.32f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                item.title,
                modifier = Modifier.weight(1f),
                style = TitleStyle.copy(fontSize = 18.sp, lineHeight = 20.sp),
                color = Snow,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.startMs > 0) {
                Spacer(Modifier.width(5.dp))
                Text(clockOf(item.startMs), style = TinyLabelStyle, color = Slate)
            }
        }
        val subtitle = buildList {
            if (item.typeLabel.isNotBlank() && item.typeLabel != item.title) {
                add(item.typeLabel)
            }
            if (item.summary.isNotBlank()) add(item.summary)
        }.joinToString(" · ")
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = CaptionStyle,
                color = Mist,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val tags = buildList {
            if (item.hasPlan) add("AI" to Teal)
            if (item.scheduled) add("SCHEDULED" to Periwinkle)
            if (item.planned) add("SOON" to Amber)
            if (item.planLoggedSets > 0) {
                add("${item.planLoggedSets} LOGGED" to Success)
            }
            item.stats.firstOrNull()?.let { add(it.value to Slate) }
        }
        if (tags.isNotEmpty()) {
            Spacer(Modifier.height(5.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                tags.take(3).forEach { (text, color) -> TagPill(text, color) }
            }
        }
    }
}

private fun entryAccent(item: JournalItemDto): Color = when (item.kind) {
    "sleep" -> Periwinkle
    "activity" -> Teal
    else -> workoutAccent(item.typeKey)
}

// ── Records ─────────────────────────────────────────────────────────────────

@Composable
fun RecordsScreen(
    snapshot: Snapshot?,
    refreshing: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
) {
    WatchBackground(accent = Periwinkle) {
        if (snapshot == null) {
            val emptyState = rememberScalingLazyListState()
            ScalingLazyColumn(
                state = emptyState,
                modifier = Modifier.fillMaxSize(),
                autoCentering = null,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item { WidgetTop("RECORDS", Periwinkle, onBack) }
                item {
                    EmptyMessage(
                        "Waiting for the phone",
                        if (refreshing) {
                            "Reading the latest snapshot…"
                        } else {
                            "Sync on the phone to bring your records."
                        },
                    )
                }
                item { RoundAction("Try again", Periwinkle, onRefresh) }
            }
            return@WatchBackground
        }
        val records = snapshot.records
        val lifts = records.weights
            .groupBy { it.exerciseName }
            .entries
            .sortedBy { it.key.lowercase() }
        val listState = rememberScalingLazyListState()
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            autoCentering = null,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 26.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { WidgetTop("RECORDS", Periwinkle, onBack) }
            if (lifts.isEmpty() && records.benchmarks.isEmpty()) {
                item {
                    Spacer(Modifier.height(8.dp))
                    EmptyMessage("No records yet", "Records are set from the journal on the phone.")
                }
            }
            if (lifts.isNotEmpty()) {
                item { SectionLabel("BEST LIFTS", Amber) }
                items(lifts, key = { "l:${it.key}" }) { (exercise, bests) ->
                    WatchCard(accent = Amber) {
                        Text(
                            exercise,
                            style = TitleSmallStyle,
                            color = Snow,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            bests.sortedBy { it.reps }
                                .joinToString("  ·  ") { "${it.reps}RM ${formatKg(it.weightKg)}" },
                            style = CaptionStyle,
                            color = Mist,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (records.benchmarks.isNotEmpty()) {
                item { SectionLabel("BENCHMARKS", Periwinkle) }
                items(records.benchmarks, key = { "b:${it.name}" }) { benchmark ->
                    WatchCard(accent = Periwinkle) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    benchmark.name,
                                    style = TitleSmallStyle,
                                    color = Snow,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "Best ${benchmark.achievedDate}" +
                                        if (benchmark.attempts > 1) {
                                            " · ${benchmark.attempts} results"
                                        } else {
                                            ""
                                        },
                                    style = TinyLabelStyle,
                                    color = Slate,
                                    maxLines = 1,
                                )
                            }
                            Text(
                                benchmark.score,
                                style = TitleSmallStyle,
                                color = Periwinkle,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            item {
                Text(
                    "UPDATED ${relativeTime(snapshot.updatedAt)}",
                    modifier = Modifier.fillMaxWidth(),
                    style = TinyLabelStyle,
                    color = Slate,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private fun formatKg(kg: Double): String {
    val rounded = Math.round(kg * 10.0) / 10.0
    val text = if (rounded == rounded.toLong().toDouble()) {
        rounded.toLong().toString()
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
    return "$text kg"
}

// ── Settings ────────────────────────────────────────────────────────────────

@Composable
fun SettingsScreen(
    snapshot: Snapshot?,
    refreshing: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    WatchBackground(accent = Periwinkle) {
        val listState = rememberScalingLazyListState()
        ScalingLazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            autoCentering = null,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 26.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { WidgetTop("SETTINGS", Periwinkle, onBack, gear = true) }
            item { WatchUpdateRow() }
            item {
                WatchCard(accent = Teal, onClick = onRefresh) {
                    Text("Sync from phone", style = TitleSmallStyle, color = Snow)
                    Text(
                        when {
                            refreshing -> "Reading the latest snapshot…"
                            snapshot != null -> "Updated ${relativeTime(snapshot.updatedAt)} · tap to refresh"
                            else -> "Tap to pull the journal and workouts"
                        },
                        style = CaptionStyle,
                        color = Mist,
                        maxLines = 2,
                    )
                }
            }
            item {
                WatchCard {
                    Text("HC Sync", style = TitleSmallStyle, color = Snow)
                    Text(
                        "Watch ${com.hcexport.wear.update.WatchUpdate.installedVersionName(context)}",
                        style = CaptionStyle,
                        color = Mist,
                    )
                }
            }
            item {
                Text(
                    "Training settings — lead-in, sound and vibration — are managed on the phone.",
                    modifier = Modifier.padding(horizontal = 4.dp),
                    style = TinyLabelStyle,
                    color = Slate,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** A drawn gear: works with any font and stays crisp at watch scale. */
@Composable
private fun GearGlyph(size: Dp, color: Color) {
    Canvas(Modifier.size(size)) {
        val c = center
        val radius = this.size.minDimension / 2f
        val teeth = 8
        repeat(teeth) { index ->
            rotate(degrees = index * 360f / teeth, pivot = c) {
                drawRect(
                    color = color,
                    topLeft = Offset(c.x - radius * 0.10f, c.y - radius * 0.95f),
                    size = Size(radius * 0.20f, radius * 0.34f),
                )
            }
        }
        drawCircle(
            color = color,
            radius = radius * 0.52f,
            center = c,
            style = Stroke(width = radius * 0.22f),
        )
    }
}

/** The watch's own updater, as a row in settings. */
@Composable
private fun WatchUpdateRow() {
    val context = LocalContext.current
    LaunchedEffect(Unit) { WatchUpdates.ensureChecked(context) }

    val available = WatchUpdates.available
    val downloading = WatchUpdates.downloading
    val ready = WatchUpdates.ready
    val title = when {
        downloading -> if (WatchUpdates.progress >= 0) {
            "Downloading ${WatchUpdates.progress}%"
        } else {
            "Downloading…"
        }
        ready -> "Install update"
        available != null -> "Update to ${available.versionName}"
        WatchUpdates.checking -> "Checking for updates"
        else -> "Check for updates"
    }
    val caption = WatchUpdates.note ?: when {
        downloading -> "Wi-Fi or the phone; the watch installs it itself"
        ready -> "Tap to open the installer"
        else -> "Installed ${WatchUpdates.installedName}"
    }
    WatchCard(
        accent = if (available != null || ready) Teal else null,
        onClick = {
            when {
                downloading -> Unit
                ready -> WatchUpdates.installReady(context)
                available != null -> WatchUpdates.downloadAndInstall(context)
                else -> WatchUpdates.refresh(context)
            }
        },
    ) {
        Text(
            title,
            style = TitleSmallStyle,
            color = Snow,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            caption,
            style = CaptionStyle,
            color = Mist,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
