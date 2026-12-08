package com.hcexport.wear.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Text
import com.hcexport.InteractivePlan
import com.hcexport.InteractiveRows
import com.hcexport.InteractiveResults
import com.hcexport.LiveWorkout
import com.hcexport.shared.ClassDto
import com.hcexport.shared.JournalItemDto
import com.hcexport.shared.Snapshot
import com.hcexport.wear.live.WatchLiveSync
import kotlinx.coroutines.delay

/**
 * One journal entry, as its own set of swipeable screens.
 *
 * A workout has three: the original description the phone stored, the AI
 * preview it generated (or a "no AI preview" page), and the classes that
 * belong to that workout's club on that day. Any other entry is one detail
 * page. The pages are full-screen; the position line behaves like the main
 * pager's.
 */
@Composable
fun EntryDetailScreen(
    snapshot: Snapshot?,
    date: String,
    entryKey: String,
    onBack: () -> Unit,
    onClass: (date: String, source: String, classId: Long) -> Unit,
    onStartLive: (date: String, typeKey: String) -> Unit,
) {
    val item = snapshot?.days
        ?.firstOrNull { it.date == date }
        ?.items
        ?.firstOrNull { it.key == entryKey }
    val accent = when (item?.kind) {
        "sleep" -> Periwinkle
        "activity" -> Teal
        else -> workoutAccent(item?.typeKey.orEmpty())
    }
    WatchBackground(accent = accent) {
        when {
            item == null -> Column(
                Modifier.fillMaxSize().padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                BackGlyph(onBack)
                Spacer(Modifier.height(8.dp))
                EmptyMessage("Entry not found", "The phone's next snapshot will bring it back.")
            }

            item.kind != "workout" -> SimpleEntryDetail(item, date, accent, onBack)

            else -> WorkoutEntryPager(
                snapshot = snapshot,
                item = item,
                date = date,
                accent = accent,
                onBack = onBack,
                onClass = onClass,
                onStartLive = onStartLive,
            )
        }
    }
}

// ── A workout's three pages ─────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WorkoutEntryPager(
    snapshot: Snapshot?,
    item: JournalItemDto,
    date: String,
    accent: Color,
    onBack: () -> Unit,
    onClass: (date: String, source: String, classId: Long) -> Unit,
    onStartLive: (date: String, typeKey: String) -> Unit,
) {
    val pager = rememberPagerState(pageCount = { 3 })
    var indicatorVisible by remember { mutableStateOf(false) }
    LaunchedEffect(pager.isScrollInProgress) {
        if (pager.isScrollInProgress) {
            indicatorVisible = true
        } else if (indicatorVisible) {
            delay(1_000)
            indicatorVisible = false
        }
    }
    val indicatorAlpha by animateFloatAsState(
        targetValue = if (indicatorVisible) 1f else 0f,
        animationSpec = tween(280),
        label = "entryIndicator",
    )
    val planDto = snapshot?.plans?.firstOrNull { it.date == item.date && it.typeKey == item.typeKey }
    val plan = planDto?.let { InteractivePlan.fromJson(it.planJson) }
    val classes = remember(snapshot, item) { relatedClasses(snapshot, item) }

    Box(Modifier.fillMaxSize()) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
            when (page) {
                0 -> OriginalPage(item, date, accent, onBack)
                1 -> AiPage(item, planDto, plan, accent, onBack, onStartLive)
                else -> ClassesPage(item, classes, accent, onBack) { cls ->
                    onClass(cls.date, cls.source, cls.classId)
                }
            }
        }
        PageIndicator(
            pageCount = 3,
            current = pager.currentPage,
            alpha = indicatorAlpha,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
        )
    }
}

@Composable
private fun OriginalPage(
    item: JournalItemDto,
    date: String,
    accent: Color,
    onBack: () -> Unit,
) {
    val listState = rememberScalingLazyListState()
    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        autoCentering = null,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 26.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item { DetailTop(onBack, "WORKOUT", accent) }
        item {
            Text(
                item.title,
                style = TitleStyle,
                color = Snow,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item {
            Text(
                listOf(prettyDate(date), item.typeLabel)
                    .filter { it.isNotBlank() }
                    .joinToString(" · "),
                style = TinyLabelStyle,
                color = Slate,
            )
        }
        item { EntryTags(item) }
        if (item.stats.isNotEmpty()) {
            item {
                WatchCard(accent = accent) {
                    item.stats.take(4).chunked(2).forEach { row ->
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            row.forEach { stat -> StatTile(stat, accent, Modifier.weight(1f)) }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        item { SectionLabel("THE WORKOUT", accent) }
        item {
            val text = item.content.ifBlank { item.body.ifBlank { item.summary } }
            Text(
                text.ifBlank { "The phone stored no workout text for this entry." },
                modifier = Modifier.padding(horizontal = 3.dp),
                style = BodyStyle,
                color = Mist,
            )
        }
        if (item.note.isNotBlank()) {
            item { SectionLabel("NOTE", Amber) }
            item {
                Row {
                    Box(
                        Modifier
                            .width(2.dp)
                            .height(28.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Amber.copy(alpha = 0.8f))
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(item.note, style = CaptionStyle, color = Mist)
                }
            }
        }
        item {
            Text(
                "Swipe left for the AI preview",
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                style = TinyLabelStyle,
                color = Slate,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun AiPage(
    item: JournalItemDto,
    planDto: com.hcexport.shared.PlanDto?,
    plan: InteractivePlan?,
    accent: Color,
    onBack: () -> Unit,
    onStartLive: (date: String, typeKey: String) -> Unit,
) {
    val context = LocalContext.current
    val pendingRun = remember(planDto?.updatedAt, item.date, item.typeKey) {
        if (planDto != null) {
            WatchLiveSync.loadRun(context, item.date, item.typeKey, planDto.updatedAt)
        } else {
            null
        }
    }
    val listState = rememberScalingLazyListState()
    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        autoCentering = null,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 26.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item { DetailTop(onBack, "AI PREVIEW", Teal) }
        item {
            Text(
                item.title,
                style = TitleStyle,
                color = Snow,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (plan != null && planDto != null) {
            item { PlanSummary(plan, planDto.resultsJson, Teal) }
            item {
                StartButton(
                    label = if (pendingRun != null) "Resume workout" else "Start live workout",
                    accent = accent,
                ) {
                    onStartLive(item.date, item.typeKey)
                }
            }
        } else {
            item {
                Spacer(Modifier.height(8.dp))
                EmptyMessage(
                    "No AI preview",
                    "Build the interactive plan on the phone. The watch runs it but does not generate it.",
                )
            }
        }
        item {
            Text(
                "Swipe left for the day's classes",
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                style = TinyLabelStyle,
                color = Slate,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun ClassesPage(
    item: JournalItemDto,
    classes: List<ClassDto>,
    accent: Color,
    onBack: () -> Unit,
    onOpen: (ClassDto) -> Unit,
) {
    val listState = rememberScalingLazyListState()
    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        autoCentering = null,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 26.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item { DetailTop(onBack, "CLASSES", accent) }
        item {
            Text(
                item.title,
                style = TitleStyle,
                color = Snow,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item {
            Text(
                prettyDate(item.date) + " · " + clubLabel(item.typeKey),
                style = TinyLabelStyle,
                color = Slate,
            )
        }
        if (classes.isEmpty()) {
            item {
                Spacer(Modifier.height(8.dp))
                EmptyMessage(
                    "No classes",
                    "No upcoming classes in this club on this day.\nThe phone's timetable arrives with each sync.",
                )
            }
        } else {
            items(classes, key = { "${it.source}:${it.classId}" }) { cls ->
                ClassPill(cls = cls, onClick = { onOpen(cls) })
            }
        }
    }
}

@Composable
private fun ClassPill(cls: ClassDto, onClick: () -> Unit) {
    val accent = if (cls.source == "arbox") Amber else Periwinkle
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 78.dp)
            .clip(shape)
            .background(
                Brush.linearGradient(listOf(accent.copy(alpha = 0.18f), CardHigh, Card))
            )
            .border(1.dp, accent.copy(alpha = 0.30f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${cls.startTime}–${cls.endTime}",
                style = TinyLabelStyle,
                color = accent,
                modifier = Modifier.weight(1f),
            )
            if (cls.booked) TagPill("BOOKED", Success)
            else if (cls.onWaitlist) TagPill("WAITLIST", Amber)
        }
        Spacer(Modifier.height(1.dp))
        Text(
            cls.typeLabel,
            style = TitleSmallStyle,
            color = Snow,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val line = buildList {
            if (cls.coach.isNotBlank()) add(cls.coach)
            add("${cls.registered} registered")
            if (cls.free > 0) add("${cls.free} spots left") else add("Full")
        }.joinToString(" · ")
        Text(
            line,
            style = CaptionStyle,
            color = Mist,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ── Non-workout entries ─────────────────────────────────────────────────────

@Composable
private fun SimpleEntryDetail(
    item: JournalItemDto,
    date: String,
    accent: Color,
    onBack: () -> Unit,
) {
    val listState = rememberScalingLazyListState()
    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        autoCentering = null,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 26.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item { DetailTop(onBack, item.kind.uppercase(), accent) }
        item {
            Text(
                item.title,
                style = TitleStyle,
                color = Snow,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item {
            Text(
                listOf(prettyDate(date), item.typeLabel)
                    .filter { it.isNotBlank() }
                    .joinToString(" · "),
                style = TinyLabelStyle,
                color = Slate,
            )
        }
        if (item.stats.isNotEmpty()) {
            item {
                WatchCard(accent = accent) {
                    item.stats.take(4).chunked(2).forEach { row ->
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            row.forEach { stat -> StatTile(stat, accent, Modifier.weight(1f)) }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        if (item.body.isNotBlank()) {
            item {
                Text(
                    item.body,
                    modifier = Modifier.padding(horizontal = 3.dp),
                    style = BodyStyle,
                    color = Mist,
                )
            }
        }
        if (item.note.isNotBlank()) {
            item { SectionLabel("NOTE", Amber) }
            item {
                Text(
                    item.note,
                    modifier = Modifier.padding(horizontal = 3.dp),
                    style = CaptionStyle,
                    color = Mist,
                )
            }
        }
    }
}

// ── Shared bits ─────────────────────────────────────────────────────────────

@Composable
private fun DetailTop(onBack: () -> Unit, label: String, accent: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        BackGlyph(onBack)
        Spacer(Modifier.width(7.dp))
        Text(label, style = LabelStyle, color = accent)
    }
}

@Composable
private fun EntryTags(item: JournalItemDto) {
    val tags = buildList {
        if (item.hasPlan) add("AI" to Teal)
        if (item.scheduled) add("SCHEDULED" to Periwinkle)
        if (item.planned) add("PLANNED" to Amber)
        if (item.hasWatchData) add("WATCH DATA" to Teal)
        if (item.planLoggedSets > 0) add("${item.planLoggedSets} LOGGED" to Success)
    }
    if (tags.isEmpty()) return
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        tags.forEach { (text, color) -> TagPill(text, color) }
    }
}

@Composable
private fun PlanSummary(plan: InteractivePlan, resultsJson: String, accent: Color) {
    val results = InteractiveResults.fromJson(resultsJson)
    val live = LiveWorkout.build(plan)
    val logged = if (InteractiveResults.hasAnyValue(results)) {
        var count = 0
        plan.sections.forEachIndexed { index, section ->
            InteractiveRows.scopes(section, index).forEach { scope ->
                if (results[scope]?.values?.any { it.isNotBlank() } == true) count += 1
            }
        }
        count
    } else {
        0
    }
    WatchCard(accent = accent) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("AI PLAN", style = TinyLabelStyle, color = accent, modifier = Modifier.weight(1f))
            if (live.sections.sumOf { it.items.size } > 0) {
                Text(
                    "${live.sections.sumOf { it.items.size }} ROWS",
                    style = TinyLabelStyle,
                    color = Slate,
                )
            }
        }
        if (plan.summary.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                plan.summary,
                style = CaptionStyle,
                color = Mist,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(4.dp))
        live.sections.forEach { section ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(sectionAccent(section.kind))
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    section.title,
                    modifier = Modifier.weight(1f),
                    style = CaptionStyle,
                    color = Snow,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        section.isAmrap -> "AMRAP"
                        section.roundCount > 0 -> "${section.roundCount} RDS"
                        section.items.isNotEmpty() -> "${section.items.size} SETS"
                        else -> ""
                    },
                    style = TinyLabelStyle,
                    color = Slate,
                )
            }
        }
        if (logged > 0) {
            Spacer(Modifier.height(3.dp))
            Text("$logged rows logged", style = TinyLabelStyle, color = Success)
        }
    }
}

/** The workout's own club, and the classes that belong to it that day. */
internal fun clubLabel(typeKey: String): String =
    if (typeKey == "bridgeathletic") "Boost" else "HYPR"

private fun relatedClasses(snapshot: Snapshot?, item: JournalItemDto): List<ClassDto> {
    val source = if (item.typeKey == "bridgeathletic") "boost" else "arbox"
    return snapshot?.classes.orEmpty()
        .filter { it.date == item.date && it.source == source }
        .filter { !it.past || it.booked || it.onWaitlist }
        .sortedBy { it.startTime }
}
