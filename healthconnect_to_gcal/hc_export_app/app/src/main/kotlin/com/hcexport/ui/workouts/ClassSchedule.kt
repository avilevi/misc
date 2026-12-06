package com.hcexport.ui.workouts

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.hcexport.ArboxPull
import com.hcexport.BoostPull
import com.hcexport.ClassSource
import com.hcexport.ClassText
import com.hcexport.RecordLogic
import com.hcexport.ScheduledClass
import com.hcexport.WorkoutScheduleStore
import com.hcexport.ui.ConfirmDialog
import com.hcexport.ui.PrimaryButton
import com.hcexport.ui.SecondaryButton
import com.hcexport.ui.Tag
import com.hcexport.ui.theme.Amber
import com.hcexport.ui.theme.CardHigh
import com.hcexport.ui.theme.Danger
import com.hcexport.ui.theme.Hairline
import com.hcexport.ui.theme.Mist
import com.hcexport.ui.theme.Slate
import com.hcexport.ui.theme.Snow
import com.hcexport.ui.theme.Success
import com.hcexport.ui.theme.Teal
import com.hcexport.ui.theme.workoutAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * One live class on the timetable, as a row. It is the same card in the
 * Workouts day list and in a journal entry.
 */
@Composable
fun ClassCard(
    cls: ScheduledClass,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = if (cls.booked) Teal else workoutAccent(cls.typeKey)
    com.hcexport.ui.HcCard(
        modifier = modifier,
        accent = if (cls.booked) Teal else null,
        contentPadding = PaddingValues(horizontal = 15.dp, vertical = 12.dp),
        onClick = onClick,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.width(58.dp)) {
                Text(
                    cls.startTime,
                    style = MaterialTheme.typography.titleMedium,
                    color = Snow,
                )
                if (cls.endTime.isNotBlank()) {
                    Text(
                        cls.endTime,
                        style = MaterialTheme.typography.labelSmall,
                        color = Slate,
                    )
                }
            }
            Box(
                Modifier
                    .width(3.dp)
                    .height(36.dp)
                    .clip(RoundedCornerShape(50))
                    .background(accent)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        cls.typeLabel.ifBlank { "Class" },
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleSmall,
                        color = Snow,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    ClassStatusTag(cls, accent)
                }
                if (cls.coach.isNotBlank()) {
                    Text(
                        cls.coach,
                        style = MaterialTheme.typography.bodySmall,
                        color = Mist,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    ClassText.spotShort(cls),
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        cls.free > 0 -> Slate
                        cls.booked -> Teal
                        else -> Amber
                    },
                )
            }
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = Slate,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun ClassStatusTag(cls: ScheduledClass, accent: Color) {
    when (val status = ClassText.myStatus(cls)) {
        null -> Unit
        "WAITLIST" -> {
            Spacer(Modifier.width(6.dp))
            Tag(status, Amber)
        }
        "BOOKED" -> {
            Spacer(Modifier.width(6.dp))
            Tag(status, Success)
        }
        else -> {
            Spacer(Modifier.width(6.dp))
            Tag(status, accent)
        }
    }
}

/**
 * Everything about one class: coach, spots, participants, price and the
 * booking itself. Refresh re-reads the club's own API; booking and cancelling
 * are real commitments and go through a confirmation.
 */
@Composable
fun ClassDetailDialog(
    initial: ScheduledClass,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var row by remember(initial.source, initial.classId) { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val accent = workoutAccent(row.typeKey)

    fun reloadStored() {
        val fresh = WorkoutScheduleStore.get(context, row.source, row.classId)
        if (fresh != null) row = fresh
    }

    // Boost's listing carries no registration id or cancellation policy; its
    // details call does. Arbox already sends participants with the timetable.
    LaunchedEffect(initial.source, initial.classId) {
        if (initial.source == ClassSource.BOOST) {
            busy = true
            val result = BoostPull.details(context, initial.classId, initial)
            busy = false
            result.row?.let { row = it }
            result.error?.let { error = it }
            if (result.row != null) onChanged()
        }
    }

    fun refresh() {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            when (row.source) {
                ClassSource.ARBOX -> {
                    val result = ArboxPull.refreshDay(context, LocalDate.parse(row.date))
                    reloadStored()
                    if (!result.ok) error = result.error
                }
                ClassSource.BOOST -> {
                    val result = BoostPull.details(context, row.classId, row)
                    result.row?.let { row = it }
                    result.error?.let { error = it }
                }
            }
            busy = false
            onChanged()
        }
    }

    fun book() {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            val message = when (row.source) {
                ClassSource.ARBOX -> ArboxPull.book(context, row.classId, row.date)
                else -> BoostPull.book(context, row.classId, row.date)
            }
            busy = false
            if (message != null) {
                error = message
            } else {
                reloadStored()
                Toast.makeText(context, "You're booked in", Toast.LENGTH_SHORT).show()
                onChanged()
            }
        }
    }

    fun cancel() {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            val message = when (row.source) {
                ClassSource.ARBOX -> ArboxPull.cancel(context, row.classId, row.date)
                else -> BoostPull.cancel(context, row.classId, row.date)
            }
            busy = false
            if (message != null) {
                error = message
            } else {
                reloadStored()
                Toast.makeText(context, "Booking cancelled", Toast.LENGTH_SHORT).show()
                onChanged()
            }
        }
    }

    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .clip(RoundedCornerShape(26.dp))
                .background(CardHigh)
                .border(1.dp, Hairline, RoundedCornerShape(26.dp)),
        ) {
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            row.typeLabel.ifBlank { "Class" },
                            style = MaterialTheme.typography.headlineSmall,
                            color = Snow,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            RecordLogic.formatDate(row.date) + " · " + ClassText.timeRange(row),
                            style = MaterialTheme.typography.bodySmall,
                            color = Mist,
                        )
                    }
                    ClassStatusTag(row, accent)
                }

                Spacer(Modifier.height(16.dp))
                CoachLine(row)
                DetailLine(
                    "Spots",
                    "${row.registered} of ${row.maxUsers} registered · " +
                        if (row.free > 0) "${row.free} free" else "full",
                )
                if (row.standby > 0) DetailLine("Waitlist", "${row.standby} waiting")
                if (row.onWaitlist) {
                    DetailLine(
                        "Your place",
                        row.waitlistPosition?.let { "waitlist #$it" } ?: "on the waitlist",
                    )
                }
                row.location?.takeIf { it.isNotBlank() }?.let {
                    DetailLine(if (row.source == ClassSource.BOOST) "Branch" else "Room", it)
                }
                row.address?.takeIf { it.isNotBlank() }?.let { DetailLine("Address", it) }
                row.phone?.takeIf { it.isNotBlank() }?.let { DetailLine("Phone", it) }
                row.price?.takeIf { it.isNotBlank() }?.let { price ->
                    DetailLine(
                        "Price",
                        if (price == "0" || price == "0.00") "Free"
                        else "₪$price drop-in · a membership may cover it",
                    )
                }
                ClassText.cancelCutoff(row)?.let { DetailLine("Cancellation", it) }
                row.cancellationNote?.takeIf { it.isNotBlank() }?.let {
                    DetailLine("Cancellation", it)
                }

                // Both clubs expose the roster: Arbox on the timetable itself,
                // Boost through the same class-info call the app's "צפה ברשימה"
                // link uses (registered_list).
                if (row.participants.isNotEmpty() || row.standbyNames.isNotEmpty() ||
                    row.source == ClassSource.ARBOX || !busy
                ) {
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "REGISTERED (${row.participants.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = Slate,
                    )
                    Spacer(Modifier.height(8.dp))
                    if (row.participants.isEmpty()) {
                        Text(
                            if (busy) "Reading the registrant list…" else "Nobody has registered yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Slate,
                        )
                    } else {
                        row.participants.forEach { participant ->
                            Row(
                                Modifier.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Avatar(
                                    image = participant.image,
                                    name = participant.name,
                                    size = 30.dp,
                                )
                                Spacer(Modifier.width(9.dp))
                                Text(
                                    participant.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Mist,
                                )
                                if (participant.checkedIn) {
                                    Spacer(Modifier.width(7.dp))
                                    Text(
                                        "checked in",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Success,
                                    )
                                }
                            }
                        }
                    }
                    if (row.standbyNames.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "WAITLIST",
                            style = MaterialTheme.typography.labelMedium,
                            color = Slate,
                        )
                        Spacer(Modifier.height(6.dp))
                        row.standbyNames.forEach { name ->
                            Text(
                                name,
                                modifier = Modifier.padding(vertical = 2.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = Mist,
                            )
                        }
                    }
                }

                error?.let {
                    Spacer(Modifier.height(14.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Danger)
                }
            }

            Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                if (busy) {
                    Text(
                        "Talking to ${ClassSource.label(row.source)}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = Slate,
                    )
                    Spacer(Modifier.height(10.dp))
                }
                if (row.booked) {
                    SecondaryButton(
                        text = "Cancel booking",
                        onClick = { confirm = "cancel" },
                        accent = Danger,
                        enabled = !busy,
                    )
                } else {
                    PrimaryButton(
                        text = when {
                            row.pastNow() -> "Class has passed"
                            row.free <= 0 && row.standby > 0 -> "Join the waitlist"
                            else -> "Book this class"
                        },
                        onClick = { confirm = "book" },
                        accent = Teal,
                        enabled = !busy && !row.pastNow(),
                    )
                }
                Spacer(Modifier.height(8.dp))
                SecondaryButton(
                    text = "Refresh",
                    onClick = ::refresh,
                    accent = Mist,
                    enabled = !busy,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Close",
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !busy) { onDismiss() }
                        .padding(vertical = 8.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = Slate,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }

    if (confirm != null) {
        val message = if (confirm == "book") {
            buildString {
                append("${row.typeLabel} on ${RecordLogic.formatDate(row.date)} at ${row.startTime}")
                if (row.coach.isNotBlank()) append(" with ${row.coach}")
                append(". ")
                if (row.free <= 0) {
                    append("The class is full — booking puts you on the waitlist.")
                } else {
                    append("This books a real spot at ${ClassSource.label(row.source)}.")
                }
            }
        } else {
            buildString {
                append("Cancel your booking for ${row.typeLabel} on ")
                append("${RecordLogic.formatDate(row.date)} at ${row.startTime}?")
                ClassText.cancelCutoff(row)?.let { append(" $it.") }
            }
        }
        ConfirmDialog(
            title = if (confirm == "book") "Book this class?" else "Cancel this booking?",
            message = message,
            confirmText = if (confirm == "book") "Book" else "Cancel booking",
            destructive = confirm != "book",
            onConfirm = {
                val action = confirm
                confirm = null
                if (action == "book") book() else cancel()
            },
            onDismiss = { confirm = null },
        )
    }
}

/** The trainer, with their photo when the club has one. */
@Composable
private fun CoachLine(row: ScheduledClass) {
    val names = listOfNotNull(
        row.coach.takeIf { it.isNotBlank() },
        row.secondCoach?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Coach",
            modifier = Modifier.width(96.dp),
            style = MaterialTheme.typography.bodySmall,
            color = Slate,
        )
        if (names.isBlank() && row.coachImage.isNullOrBlank()) {
            Text(
                "—",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = Mist,
            )
        } else {
            Avatar(image = row.coachImage, name = row.coach, size = 32.dp)
            Spacer(Modifier.width(9.dp))
            Text(
                names.ifBlank { "Coach" },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = Mist,
            )
        }
    }
}

/**
 * A face when one exists, otherwise the person's initial. The clubs only
 * sometimes upload portraits, so absence must look deliberate, not broken.
 */
@Composable
private fun Avatar(image: String?, name: String, size: androidx.compose.ui.unit.Dp) {
    val shape = CircleShape
    if (!image.isNullOrBlank()) {
        AsyncImage(
            model = image,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(shape),
        )
    } else {
        Box(
            Modifier
                .size(size)
                .clip(shape)
                .background(Slate.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                name.trim().take(1).uppercase().ifBlank { "•" },
                style = MaterialTheme.typography.labelSmall,
                color = Mist,
            )
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            label,
            modifier = Modifier.width(96.dp),
            style = MaterialTheme.typography.bodySmall,
            color = Slate,
        )
        Text(
            value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = Mist,
        )
    }
}

/** A section heading row for a day's classes, with a per-day refresh action. */
@Composable
fun ScheduleSectionHeader(
    title: String,
    busy: Boolean,
    onRefresh: () -> Unit,
    accent: Color = Teal,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        com.hcexport.ui.SectionLabel(title, color = accent)
        Text(
            if (busy) "Refreshing…" else "Refresh",
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(accent.copy(alpha = 0.12f))
                .clickable(enabled = !busy, onClick = onRefresh)
                .padding(horizontal = 11.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelSmall,
            color = accent,
        )
    }
}
