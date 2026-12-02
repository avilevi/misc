package com.hcexport.ui.journal

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.hcexport.CalendarAccount
import com.hcexport.CalendarHelper
import com.hcexport.JournalHiddenStore
import com.hcexport.JournalKeys
import com.hcexport.Prefs
import com.hcexport.RecordLogic
import com.hcexport.ScheduledSession
import com.hcexport.ScheduledSessionStore
import com.hcexport.SettingsBackend
import com.hcexport.Workout
import com.hcexport.WorkoutStore
import com.hcexport.WorkoutText
import com.hcexport.WorkoutTypes
import com.hcexport.ui.LocalMinimalDesign
import com.hcexport.ui.PrimaryButton
import com.hcexport.ui.SectionLabel
import com.hcexport.ui.settings.SettingsChoice
import com.hcexport.ui.settings.SettingsChoiceDialog
import com.hcexport.ui.settings.SettingsToggleRow
import com.hcexport.ui.theme.Card
import com.hcexport.ui.theme.CardHigh
import com.hcexport.ui.theme.Hairline
import com.hcexport.ui.theme.Mist
import com.hcexport.ui.theme.Slate
import com.hcexport.ui.theme.Snow
import com.hcexport.ui.theme.Teal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** User-written workouts sort after the day's programmed ones. */
private const val CUSTOM_SORT_ORDER = 1_000

/**
 * Write a workout for this day — the athlete's own text, no pull needed.
 *
 * It is stored as a real workout row (under the reserved `custom-` keys, so
 * no sync can overwrite it) plus the schedule that puts it on the journal.
 * From there it is an ordinary workout: the AI plan, the live session, the
 * records and the watch snapshot all work exactly as for a pulled one, and a
 * calendar event created here is what lets a watch recording merge into it.
 */
@Composable
fun CustomWorkoutDialog(
    date: String,
    suggestedStartMs: Long,
    onDismiss: () -> Unit,
    onCreated: (typeKey: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var calendars by remember { mutableStateOf<List<CalendarAccount>?>(null) }
    var calendarId by remember { mutableStateOf<Long?>(null) }
    var addToCalendar by remember { mutableStateOf(true) }
    var showCalendarPicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var startMs by remember(date, suggestedStartMs) { mutableStateOf(suggestedStartMs) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { SettingsBackend.loadGoogleCalendars(context) }
                .getOrDefault(emptyList())
        }
        calendars = loaded
        val preferred = Prefs.getScheduledCalendarId(context) ?: Prefs.getCalendarId(context)
        calendarId = loaded.firstOrNull { it.id == preferred }?.id
            ?: loaded.firstOrNull()?.id
        if (loaded.isEmpty()) addToCalendar = false
    }

    val chosenCalendar = calendars?.firstOrNull { it.id == calendarId }

    fun save() {
        val body = text.trim()
        if (body.isEmpty() || saving) return
        saving = true
        scope.launch {
            val calendar = if (addToCalendar) chosenCalendar else null
            val label = WorkoutTypes.customLabel(title, body)
            val endMs = startMs + SessionMs
            var eventId: Long? = null
            var calendarFailed = false

            if (calendar != null) {
                eventId = withContext(Dispatchers.IO) {
                    runCatching {
                        CalendarHelper.insertEvent(
                            context = context,
                            calendarId = calendar.id,
                            title = WorkoutText.displayType(label),
                            description = body,
                            startMs = startMs,
                            endMs = endMs,
                        )
                    }.getOrNull()
                }
                if (eventId == null) {
                    calendarFailed = true
                } else {
                    Prefs.setScheduledCalendarId(context, calendar.id)
                }
            }

            val typeKey = withContext(Dispatchers.IO) {
                val taken = runCatching {
                    WorkoutStore.getByDate(context, date).map { it.typeKey }.toSet()
                }.getOrDefault(emptySet())
                WorkoutTypes.newCustomKey(taken = taken)
            }
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    WorkoutStore.upsertAll(
                        context,
                        listOf(
                            Workout(
                                date = date,
                                typeKey = typeKey,
                                typeLabel = label,
                                content = body,
                                sortOrder = CUSTOM_SORT_ORDER,
                            )
                        ),
                    )
                    ScheduledSessionStore.put(
                        context,
                        ScheduledSession(
                            date = date,
                            typeKey = typeKey,
                            startMs = startMs,
                            endMs = endMs,
                            calendarId = calendar?.id,
                            eventId = eventId,
                            createdAtMs = System.currentTimeMillis(),
                        ),
                    )
                    // Creating a workout brings it back if the day was deleted before.
                    JournalHiddenStore.unhide(context, JournalKeys.workout(date, typeKey))
                }.isSuccess
            }

            saving = false
            if (!saved) {
                // Do not leave an orphan event behind when the entry could not be written.
                eventId?.let { orphan ->
                    withContext(Dispatchers.IO) {
                        runCatching { CalendarHelper.deleteEvent(context, orphan) }
                    }
                }
                Toast.makeText(context, "Could not save the workout.", Toast.LENGTH_SHORT)
                    .show()
                return@launch
            }
            val message = when {
                calendar != null && !calendarFailed ->
                    "$label added to the journal and ${calendar.displayName}."
                calendarFailed ->
                    "$label added to the journal; the calendar event could not be created."
                else -> "$label added to the journal."
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            onCreated(typeKey)
            onDismiss()
        }
    }

    Dialog(onDismissRequest = { if (!saving) onDismiss() }) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(CardHigh)
                .border(1.dp, Hairline, RoundedCornerShape(28.dp))
                .padding(20.dp)
        ) {
            Text(
                "CUSTOM WORKOUT",
                style = MaterialTheme.typography.labelSmall,
                color = Teal,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                RecordLogic.formatDate(date),
                style = MaterialTheme.typography.headlineSmall,
                color = Snow,
            )
            if (!LocalMinimalDesign.current) {
                Text(
                    "Write the session yourself — its AI plan, live workout and records " +
                        "work exactly as for a pulled workout.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Slate,
                )
            }
            Spacer(Modifier.height(14.dp))

            Column(
                Modifier
                    .weight(1f, fill = false)
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                SectionLabel("Name", color = Slate)
                Spacer(Modifier.height(6.dp))
                DialogField(
                    value = title,
                    onValueChange = { title = it },
                    placeholder = "Optional — e.g. Home WOD",
                    singleLine = true,
                    minHeight = 46.dp,
                )
                Spacer(Modifier.height(14.dp))

                SectionLabel("Workout", color = Slate)
                Spacer(Modifier.height(6.dp))
                DialogField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = "5 rounds:\n10 burpees\n15 kettlebell swings\n200 m run",
                    singleLine = false,
                    minHeight = 170.dp,
                )
                Spacer(Modifier.height(14.dp))

                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Card)
                        .border(1.dp, Hairline, RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp)
                ) {
                    SettingsToggleRow(
                        title = "Add to Google Calendar",
                        subtitle = calendars?.let { loaded ->
                            if (loaded.isEmpty()) {
                                "No Google calendars found on this device."
                            } else {
                                "A recorded watch session merges only with a workout on the calendar."
                            }
                        } ?: "Reading your calendars…",
                        checked = addToCalendar && !calendars.isNullOrEmpty(),
                        accent = Teal,
                        enabled = !calendars.isNullOrEmpty(),
                        onCheckedChange = { addToCalendar = it },
                    )
                }
                if (addToCalendar && !calendars.isNullOrEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    OptionRow(
                        label = "CALENDAR",
                        value = chosenCalendar?.displayName ?: "Choose a calendar",
                        subtitle = chosenCalendar?.accountName,
                        onClick = { showCalendarPicker = true },
                    )
                    Spacer(Modifier.height(10.dp))
                    OptionRow(
                        label = "TIME",
                        value = "${clockTime(startMs)} – ${clockTime(startMs + SessionMs)}",
                        subtitle = "One hour, on this day",
                        onClick = { showTimePicker = true },
                    )
                }
                if (!LocalMinimalDesign.current) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "The journal entry is added even without a calendar event.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Mist,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            PrimaryButton(
                text = if (addToCalendar && chosenCalendar != null) {
                    "Add to journal & calendar"
                } else {
                    "Add to journal"
                },
                onClick = { save() },
                accent = Teal,
                enabled = text.isNotBlank() && !saving,
            )
            Spacer(Modifier.height(2.dp))
            TextButton(
                onClick = { if (!saving) onDismiss() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Cancel", color = Slate, style = MaterialTheme.typography.titleSmall)
            }
        }
    }

    if (showCalendarPicker) {
        val options = calendars.orEmpty()
        if (options.isNotEmpty()) {
            SettingsChoiceDialog(
                title = "Calendar",
                options = options.map {
                    SettingsChoice(it.id, it.displayName, it.accountName)
                },
                selected = calendarId,
                accent = Teal,
                onSelect = { calendarId = it },
                onDismiss = { showCalendarPicker = false },
            )
        }
    }

    if (showTimePicker) {
        SessionTimeDialog(
            date = date,
            startMs = startMs,
            onConfirm = {
                startMs = it
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
    }
}

/** A text input in the dialog's own surface: quiet card, hairline, teal cursor. */
@Composable
private fun DialogField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    singleLine: Boolean,
    minHeight: androidx.compose.ui.unit.Dp,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .clip(RoundedCornerShape(14.dp))
            .background(Card)
            .border(1.dp, Hairline, RoundedCornerShape(14.dp))
            .padding(12.dp),
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = Snow),
        cursorBrush = SolidColor(Teal),
        singleLine = singleLine,
        decorationBox = { inner ->
            if (value.isEmpty()) {
                Text(
                    placeholder,
                    style = MaterialTheme.typography.bodySmall,
                    color = Slate,
                )
            }
            inner()
        },
    )
}
