package com.dashbackup.app

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.LocalDate

private enum class DateOption(val label: String) {
    ALL("Wszystkie daty"), TODAY("Dzisiaj"), YESTERDAY("Wczoraj"), THREE("Ostatnie 3 dni"), WEEK("Ostatnie 7 dni"), DAY("Konkretny dzień"), RANGE("Własny zakres dat")
}
@Composable
internal fun RecordingDateDialog(close: () -> Unit, confirm: (RecordingRange) -> Unit) {
    val context = LocalContext.current
    val today = remember { LocalDate.now() }
    var option by remember { mutableStateOf(DateOption.ALL) }
    var from by remember { mutableStateOf(today.minusDays(6)) }
    var to by remember { mutableStateOf(today) }
    fun pick(date: LocalDate, change: (LocalDate) -> Unit) {
        DatePickerDialog(context, { _, y, m, d -> change(LocalDate.of(y, m + 1, d)) }, date.year, date.monthValue - 1, date.dayOfMonth).show()
    }
    val range = when (option) {
        DateOption.ALL -> RecordingRange.ALL
        DateOption.TODAY -> RecordingRange(today, today)
        DateOption.YESTERDAY -> RecordingRange(today.minusDays(1), today.minusDays(1))
        DateOption.THREE -> RecordingRange(today.minusDays(2), today)
        DateOption.WEEK -> RecordingRange(today.minusDays(6), today)
        DateOption.DAY -> RecordingRange(from, from)
        DateOption.RANGE -> if (from <= to) RecordingRange(from, to) else null
    }
    AlertDialog(onDismissRequest = close, title = { Text("Wybierz daty nagrań") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            DateOption.entries.forEach { item ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    RadioButton(selected = option == item, onClick = { option = item; if (item == DateOption.DAY) from = today })
                    Text(item.label)
                }
            }
            if (option == DateOption.DAY || option == DateOption.RANGE) {
                OutlinedButton(onClick = { pick(from) { from = it } }, modifier = Modifier.fillMaxWidth()) { Text("${if (option == DateOption.DAY) "Dzień" else "Od"}: $from") }
            }
            if (option == DateOption.RANGE) OutlinedButton(onClick = { pick(to) { to = it } }, modifier = Modifier.fillMaxWidth()) { Text("Do: $to") }
            if (range == null) Text("Data końcowa nie może być wcześniejsza.", color = MaterialTheme.colorScheme.error)
            else Text("Wybrano: ${range.label}")
            Text("Zakres obejmuje oba dni graniczne. VIOFO: data z nazwy pliku, dla innych plików data modyfikacji. Przód i tył są uwzględniane zgodnie z zakresem backupu. Limit pamięci nadal obowiązuje.", style = MaterialTheme.typography.bodySmall)
        } }, confirmButton = { TextButton(enabled = range != null, onClick = { range?.let(confirm) }) { Text("Rozpocznij backup") } },
        dismissButton = { TextButton(onClick = close) { Text("Anuluj") } })
}
