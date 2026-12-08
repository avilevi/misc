package com.hcexport.wear.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Text
import com.hcexport.shared.ClassDto
import com.hcexport.shared.Snapshot
import com.hcexport.wear.classes.ClassBooking

/**
 * One class on the wrist: its coach, how full it is, who is registered and the
 * one action that matters — book it or cancel the booking. The action is sent
 * to the phone; the row's BOOKED state arrives back with the snapshot.
 */
@Composable
fun ClassDetailScreen(
    snapshot: Snapshot?,
    date: String,
    source: String,
    classId: Long,
    onBack: () -> Unit,
) {
    val cls = snapshot?.classes
        ?.firstOrNull { it.date == date && it.source == source && it.classId == classId }
    val accent = if (source == "arbox") Amber else Periwinkle
    WatchBackground(accent = accent) {
        if (cls == null) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                BackGlyph(onBack)
                Spacer(Modifier.height(8.dp))
                EmptyMessage(
                    "Class not found",
                    "The timetable moved on since the phone's last sync.",
                )
            }
        } else {
            ClassDetail(cls, onBack, accent)
        }
    }
}

@Composable
private fun ClassDetail(cls: ClassDto, onBack: () -> Unit, accent: Color) {
    val context = LocalContext.current
    val club = if (cls.source == "arbox") "HYPR" else "Boost"
    val busy = ClassBooking.busyKey == ClassBooking.key(cls)
    val busyAction = if (busy) ClassBooking.busyAction else null
    LaunchedEffect(ClassBooking.key(cls)) {
        ClassBooking.clearNote()
        // The timetable carries no roster for Boost (and sometimes not for
        // Arbox): ask the phone for it, once per class per process.
        if (cls.participants.isEmpty() && !cls.past) {
            ClassBooking.requestDetails(context, cls)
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
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackGlyph(onBack)
                Spacer(Modifier.width(7.dp))
                Text(club.uppercase(), style = LabelStyle, color = accent)
                Spacer(Modifier.weight(1f))
                Text(prettyDate(cls.date).uppercase(), style = TinyLabelStyle, color = Slate)
            }
        }
        item {
            Text(
                cls.typeLabel,
                style = TitleStyle,
                color = Snow,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item {
            Text(
                "${cls.startTime}–${cls.endTime}",
                style = TitleSmallStyle,
                color = accent,
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                if (cls.booked) TagPill("BOOKED", Success)
                else if (cls.onWaitlist) {
                    TagPill(
                        if (cls.waitlistPosition != null) {
                            "WAITLIST #${cls.waitlistPosition}"
                        } else {
                            "WAITLIST"
                        },
                        Amber,
                    )
                }
                if (cls.past) TagPill("PAST", Slate)
            }
        }
        item {
            WatchCard(accent = accent) {
                InfoLine("Trainer", cls.coach.ifBlank { "—" })
                InfoLine(
                    "Registered",
                    "${cls.registered}" +
                        if (cls.maxUsers > 0) " of ${cls.maxUsers}" else "",
                )
                InfoLine(
                    "Spots left",
                    if (cls.free > 0) "${cls.free}" else "Full",
                )
                cls.location?.let { InfoLine("Where", it) }
                cls.price?.let { InfoLine("Price", it) }
            }
        }
        val cancellationNote = cls.cancellationNote
        if (cancellationNote != null) {
            item {
                Text(
                    cancellationNote,
                    modifier = Modifier.padding(horizontal = 3.dp),
                    style = TinyLabelStyle,
                    color = Slate,
                )
            }
        }
        item {
            SectionLabel(
                if (cls.participants.isEmpty()) "WHO'S IN" else "WHO'S IN · ${cls.participants.size}",
                accent,
            )
        }
        if (cls.participants.isEmpty()) {
            item {
                Text(
                    when {
                        busyAction == "details" -> "Loading the roster from the phone…"
                        else -> "The club is not listing the roster for this class."
                    },
                    modifier = Modifier.padding(horizontal = 3.dp),
                    style = CaptionStyle,
                    color = Slate,
                )
            }
        } else {
            itemsIndexed(cls.participants) { index, person ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(4.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.8f))
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        person.name,
                        modifier = Modifier.weight(1f),
                        style = CaptionStyle,
                        color = Mist,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (person.checkedIn) {
                        Text("✓", style = TinyLabelStyle, color = Success)
                    }
                }
            }
        }
        if (cls.standbyNames.isNotEmpty()) {
            item {
                SectionLabel("WAITLIST · ${cls.standbyNames.size}", Amber)
            }
            itemsIndexed(cls.standbyNames) { index, name ->
                Text(
                    "· $name",
                    modifier = Modifier.padding(horizontal = 4.dp),
                    style = CaptionStyle,
                    color = Mist,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        item { Spacer(Modifier.height(4.dp)) }
        item {
            val (label, color) = when {
                busyAction == "details" -> "Loading roster…" to CardHigh
                busyAction == "cancel" -> "Cancelling…" to CardHigh
                busyAction == "book" -> "Booking…" to CardHigh
                busy -> "Working…" to CardHigh
                cls.past -> "Class has passed" to CardHigh
                cls.booked -> "Cancel booking" to Danger
                cls.onWaitlist -> "Leave waitlist" to Danger
                cls.free > 0 -> "Book class" to Success
                else -> "Join waitlist" to Amber
            }
            // One action at a time across classes: a tap on a second class
            // while the first is still in flight would be refused anyway.
            val enabled = !busy && !cls.past && ClassBooking.busyKey == null
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(color)
                    .then(
                        if (enabled) {
                            Modifier.clickable {
                                ClassBooking.send(
                                    context,
                                    cls,
                                    cancel = cls.booked || cls.onWaitlist,
                                )
                            }
                        } else {
                            Modifier
                        }
                    )
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = TitleSmallStyle,
                    color = if (color == CardHigh) Slate else Abyss,
                    textAlign = TextAlign.Center,
                )
            }
        }
        ClassBooking.note?.let { note ->
            item {
                Text(
                    note,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    style = CaptionStyle,
                    color = Amber,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = TinyLabelStyle, color = Slate, modifier = Modifier.weight(1f))
        Text(
            value,
            style = CaptionStyle,
            color = Snow,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
