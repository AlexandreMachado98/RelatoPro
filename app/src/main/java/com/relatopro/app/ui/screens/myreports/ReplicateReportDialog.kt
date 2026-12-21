package com.relatopro.app.ui.screens.myreports

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relatopro.app.data.local.entity.ReportEntity
import com.relatopro.app.ui.theme.AppTheme
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Escolha da nova data e do novo horário para replicar um relatório já feito.
 * A cópia abre como rascunho, para revisar e trocar as fotos que precisar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReplicateReportDialog(
    source: ReportEntity,
    isWorking: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (newDate: Long) -> Unit
) {
    val colors = AppTheme.colors
    // Padrão: hoje, agora.
    var selected by remember { mutableStateOf(Calendar.getInstance().apply { set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }

    val dateText = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(selected.time)
    val timeText = SimpleDateFormat("HH:mm", Locale.getDefault()).format(selected.time)
    val originalText = SimpleDateFormat("dd/MM/yyyy 'às' HH:mm", Locale.getDefault()).format(Date(source.date))

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.ContentCopy, contentDescription = null, tint = colors.primary)
                Spacer(Modifier.width(10.dp))
                Text("Replicar Relatório", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = colors.textPrimary)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(source.title.ifBlank { "Relatório #${source.id}" }, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = colors.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("${source.companyName} · original de $originalText", fontSize = 11.sp, color = colors.textSecondary)
                    }
                }

                Text("Nova data e horário do relatório:", fontSize = 13.sp, color = colors.textSecondary)
                PickerRow(Icons.Default.CalendarMonth, "Data", dateText, enabled = !isWorking) { showDatePicker = true }
                PickerRow(Icons.Default.Schedule, "Horário", timeText, enabled = !isWorking) { showTimePicker = true }

                Text(
                    "A cópia leva as respostas, fotos, observações e assinaturas, e abre como rascunho. " +
                        "Na edição, toque numa foto e use \"Substituir\" para trocar por outra. " +
                        "O relatório original não é alterado.",
                    fontSize = 11.sp, color = colors.textSecondary, lineHeight = 15.sp
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(selected.timeInMillis) },
                enabled = !isWorking,
                colors = ButtonDefaults.buttonColors(containerColor = colors.primary),
                shape = RoundedCornerShape(8.dp)
            ) {
                if (isWorking) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Replicando...", color = Color.White, fontWeight = FontWeight.Bold)
                } else {
                    Text("Replicar e Abrir", color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isWorking) { Text("Cancelar", color = colors.textSecondary) }
        },
        containerColor = colors.surface,
        shape = RoundedCornerShape(16.dp)
    )

    if (showDatePicker) {
        // O DatePicker trabalha com meia-noite em UTC do dia escolhido.
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(selected.get(Calendar.YEAR), selected.get(Calendar.MONTH), selected.get(Calendar.DAY_OF_MONTH))
        }
        val state = rememberDatePickerState(initialSelectedDateMillis = utc.timeInMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { millis ->
                        val picked = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = millis }
                        selected = (selected.clone() as Calendar).apply {
                            set(picked.get(Calendar.YEAR), picked.get(Calendar.MONTH), picked.get(Calendar.DAY_OF_MONTH))
                        }
                    }
                    showDatePicker = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text("Cancelar") } }
        ) {
            DatePicker(state = state)
        }
    }

    if (showTimePicker) {
        val state = rememberTimePickerState(
            initialHour = selected.get(Calendar.HOUR_OF_DAY),
            initialMinute = selected.get(Calendar.MINUTE),
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text("Horário do relatório", fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = { TimePicker(state = state) },
            confirmButton = {
                TextButton(onClick = {
                    selected = (selected.clone() as Calendar).apply {
                        set(Calendar.HOUR_OF_DAY, state.hour)
                        set(Calendar.MINUTE, state.minute)
                    }
                    showTimePicker = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showTimePicker = false }) { Text("Cancelar") } }
        )
    }
}

@Composable
private fun PickerRow(icon: ImageVector, label: String, value: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = AppTheme.colors
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(8.dp)
    ) {
        Icon(icon, contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(label, color = colors.textSecondary, fontSize = 13.sp)
        Spacer(Modifier.weight(1f))
        Text(value, color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
    }
}
