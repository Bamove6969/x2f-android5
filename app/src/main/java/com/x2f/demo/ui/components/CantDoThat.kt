package com.x2f.demo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.CantDoSheet
import com.x2f.demo.core.state.LinkedLine
import com.x2f.demo.ui.theme.LocalX2fColors

/**
 * The kit's sheet (web ui/Sheet.tsx on a phone): a bottom sheet with a grab handle, [title] at the top. A tap
 * on the scrim, a swipe down and back call [onClose] unless [dismissible] is false (a step in flight).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun X2fSheet(
    title: String,
    onClose: () -> Unit,
    lead: (@Composable () -> Unit)? = null,
    dismissible: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val x2f = LocalX2fColors.current
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { dismissible })
    ModalBottomSheet(onDismissRequest = { if (dismissible) onClose() }, sheetState = state, containerColor = x2f.surface) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            lead?.invoke()
            Text(title, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            content()
        }
    }
}

/**
 * A sentence with one linked word ([line]). The link is a button when [onLink] is set; with no screen to send
 * it to (null), the sentence is plain text.
 */
@Composable
fun X2fLinkedLine(line: LinkedLine, onLink: (() -> Unit)?, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val text = buildAnnotatedString {
        append(line.before)
        if (onLink != null) {
            withStyle(SpanStyle(color = x2f.monero, textDecoration = TextDecoration.Underline)) { append(line.link) }
        } else {
            append(line.link)
        }
        append(line.after)
    }
    val m = if (onLink != null) modifier.clickable(role = Role.Button, onClick = onLink) else modifier
    Text(text, color = x2f.ink, fontSize = 14.sp, modifier = m)
}

/** The info block led by an 18 dp icon (CantDoThat.tsx `x2f-info-block--icon`). */
@Composable
fun X2fInfoLine(line: LinkedLine, onLink: (() -> Unit)?) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(x2f.surfaceRaised, RoundedCornerShape(10.dp))
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(Icons.Filled.Email, contentDescription = null, tint = x2f.inkMuted, modifier = Modifier.size(18.dp))
        X2fLinkedLine(line, onLink)
    }
}

/**
 * The one popup that tells the person they can't do something (web ui/CantDoThat.tsx, Plan 5 Task 21): an info
 * tile, the title, the message, the owner's feedback line ("feedback" opens the form for [sheet]'s code; a
 * trade ban on take or post shows the ban-notice line instead), and OK, the one orange button. No close button:
 * OK, the scrim, a swipe down and back close it. [onLink] opens the line's address (null: no live screen for it).
 */
@Composable
fun CantDoThat(sheet: CantDoSheet, onClose: () -> Unit, onLink: ((href: String) -> Unit)? = null, items: List<String> = emptyList()) {
    val x2f = LocalX2fColors.current
    X2fSheet(
        title = sheet.shownTitle,
        onClose = onClose,
        lead = {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(x2f.surfaceRaised, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Info, contentDescription = null, tint = x2f.ink, modifier = Modifier.size(20.dp))
            }
        },
    ) {
        Text(sheet.body, color = x2f.ink, fontSize = 15.sp)
        // CantDoThat.tsx `items`: a line per thing the refusal covers (My offers: each offer kept off).
        items.forEach { Text("• $it", color = x2f.ink, fontSize = 14.sp) }
        X2fInfoLine(sheet.line, onLink?.let { go -> { go(sheet.lineHref) } })
        X2fPrimaryButton("OK", onClick = onClose, modifier = Modifier.fillMaxWidth())
    }
}

/** One choice of [X2fRadioChips]. */
data class ChipOption<T>(val id: T, val label: String)

/**
 * A row of chips where exactly one is chosen (web screens/browse/RadioChips.tsx): a radio group named [label].
 * The chosen chip is a 2 dp ink border on surface-raised and semibold; the others a 1 dp line border. Each
 * chip is a 44 dp tap target over its 32 dp pill.
 */
@Composable
fun <T> X2fRadioChips(label: String, options: List<ChipOption<T>>, value: T, onChange: (T) -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = modifier.selectableGroup().semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { o ->
            val on = o.id == value
            val pill = RoundedCornerShape(50)
            Box(
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .selectable(selected = on, role = Role.RadioButton, onClick = { onChange(o.id) }),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .heightIn(min = 32.dp)
                        .then(if (on) Modifier.background(x2f.surfaceRaised, pill) else Modifier)
                        .border(if (on) 2.dp else 1.dp, if (on) x2f.ink else x2f.line, pill)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(o.label, color = x2f.ink, fontSize = 15.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
    }
}
