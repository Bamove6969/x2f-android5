package com.x2f.demo.ui.screens

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.BAD_PHRASES
import com.x2f.demo.core.state.FEEDBACK_LINE
import com.x2f.demo.core.state.REVIEW_PENDING_CODE
import com.x2f.demo.core.state.RateFirstCopy
import com.x2f.demo.core.state.RateFirstFlow
import com.x2f.demo.core.state.ReviewCardActions
import com.x2f.demo.core.state.ReviewCardState
import com.x2f.demo.core.state.ReviewCopy
import com.x2f.demo.core.state.STAR_MAX
import com.x2f.demo.core.state.feedbackHref
import com.x2f.demo.ui.components.X2fLinkedLine
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.components.X2fSheet
import com.x2f.demo.ui.theme.LocalX2fColors

/**
 * RateFirstSheet.tsx: the rate-first gate's sheet on the quote ("Rate your last trade to continue"): why, the
 * count while more than one trade waits, the rating card for the oldest, Try again and Skip review when a read
 * failed, and the owner's feedback line. Closing it leaves RATE_FIRST.inline on the quote.
 */
@Composable
fun RateFirstSheet(flow: RateFirstFlow, onClose: () -> Unit, onLink: ((String) -> Unit)?) {
    val x2f = LocalX2fColors.current
    val s by flow.state.collectAsState()
    val card = flow.shownCard(s)
    X2fSheet(title = RateFirstCopy.TITLE, onClose = onClose) {
        Text(RateFirstCopy.BODY, color = x2f.ink, fontSize = 14.sp)
        if (s.count > 1) Text(RateFirstCopy.count(s.count), color = x2f.inkMuted, fontSize = 13.sp)
        if (card != null) {
            ReviewCard(card, flow)
        } else if (s.failed) {
            Text(ReviewCopy.FAILED, color = x2f.danger, fontSize = 13.sp)
            X2fSecondaryButton(ReviewCopy.RETRY, onClick = { flow.reload() }, enabled = !s.skipping)
            if (s.current != null) {
                TextButton(onClick = { flow.skipFailed() }, enabled = !s.skipping, modifier = Modifier.fillMaxWidth()) {
                    Text(ReviewCopy.SKIP, color = x2f.inkMuted)
                }
            }
        }
        X2fLinkedLine(FEEDBACK_LINE, onLink?.let { go -> { go(feedbackHref(REVIEW_PENDING_CODE)) } })
    }
}

/**
 * ReviewCard.tsx: "How was trading with <name>?", five stars (a radio group), the phrase chips for the side
 * rated (good, then bad), a one-line note, Submit rating (once a star is picked), Neutral, skip details and
 * Skip review.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReviewCard(c: ReviewCardState, flow: ReviewCardActions) {
    val x2f = LocalX2fColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.semantics { contentDescription = ReviewCopy.rateLabel(c.counterparty) }) {
        Text(ReviewCopy.title(c.counterparty), color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        Text(ReviewCopy.SHOWN, color = x2f.inkMuted, fontSize = 12.sp)
        Row(modifier = Modifier.selectableGroup().semantics { contentDescription = ReviewCopy.STARS_LABEL }) {
            (1..STAR_MAX).forEach { n ->
                val on = c.stars != null && n <= c.stars
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .selectable(selected = c.stars == n, role = Role.RadioButton, onClick = { flow.setStars(n) })
                        .semantics { contentDescription = ReviewCopy.star(n) },
                ) {
                    Icon(
                        Icons.Filled.Star,
                        contentDescription = null,
                        tint = if (on) x2f.monero else x2f.line,
                        modifier = Modifier.size(40.dp).padding(4.dp),
                    )
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.semantics { contentDescription = ReviewCopy.PHRASES_LABEL },
        ) {
            c.phrases.forEach { p ->
                val picked = p in c.picked
                val tone = if (p in BAD_PHRASES) x2f.danger else x2f.good
                Box(
                    modifier = Modifier
                        .toggleable(value = picked, role = Role.Checkbox, onValueChange = { flow.togglePhrase(p) })
                        .border(if (picked) 2.dp else 1.dp, if (picked) tone else x2f.line, RoundedCornerShape(50))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(p, color = if (picked) tone else x2f.ink, fontSize = 14.sp)
                }
            }
        }
        OutlinedTextField(
            value = c.note,
            onValueChange = { flow.setNote(it) },
            label = { Text(ReviewCopy.NOTE) },
            placeholder = { Text(ReviewCopy.NOTE_PLACEHOLDER) },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = x2f.ink,
                unfocusedTextColor = x2f.ink,
                focusedBorderColor = x2f.monero,
                unfocusedBorderColor = x2f.line,
                cursorColor = x2f.monero,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        c.error?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
        X2fPrimaryButton(ReviewCopy.SUBMIT, onClick = { flow.submit() }, enabled = c.canSubmit, modifier = Modifier.fillMaxWidth())
        TextButton(onClick = { flow.neutral() }, enabled = !c.busy, modifier = Modifier.fillMaxWidth()) {
            Text(ReviewCopy.NEUTRAL, color = x2f.inkMuted)
        }
        TextButton(onClick = { flow.skipCard() }, enabled = !c.busy, modifier = Modifier.fillMaxWidth()) {
            Text(ReviewCopy.SKIP, color = x2f.inkMuted)
        }
    }
}
