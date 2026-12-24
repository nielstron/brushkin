package io.github.nielstron.brushkin.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shown at launch after Brushkin crashed, before the editor (and GEGL and the GPU) start: the
 * report can be sent even when starting the editor is what crashes.
 */
@Composable
fun CrashReportScreen(summary: String, details: String, onSend: () -> Unit, onContinue: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(Ui.ground).safeDrawingPadding().padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(24.dp))
        Text("Brushkin closed unexpectedly", color = Ui.text, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "Last time, Brushkin $summary. Sending a report helps fix it.",
            color = Ui.muted, fontSize = 15.sp, lineHeight = 21.sp,
        )
        Box(
            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Ui.panel)
                .border(1.dp, Ui.border, RoundedCornerShape(14.dp)).padding(12.dp)
                .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()),
        ) {
            Text(details, color = Ui.muted, fontFamily = Ui.mono, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Choice("Continue", false, Modifier.weight(1f), onContinue)
            Choice("Send report", true, Modifier.weight(1f), onSend)
        }
    }
}

@Composable
private fun Choice(label: String, primary: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(52.dp).clip(RoundedCornerShape(14.dp)).background(if (primary) Ui.accent else Ui.panel2)
            .border(1.dp, if (primary) Ui.accent else Ui.border, RoundedCornerShape(14.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (primary) Ui.onAccent else Ui.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}
