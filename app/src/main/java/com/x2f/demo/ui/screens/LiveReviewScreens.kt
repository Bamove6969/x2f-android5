package com.x2f.demo.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.DisputeReviewCopy
import com.x2f.demo.core.state.DisputeReviewFlow
import com.x2f.demo.core.state.DisputeReviewPhase
import com.x2f.demo.core.state.FeedbackCopy
import com.x2f.demo.core.state.FeedbackFlow
import com.x2f.demo.core.state.FeedbackPhase
import com.x2f.demo.core.state.LiveProfileFlow
import com.x2f.demo.core.state.Mood
import com.x2f.demo.core.state.ProfileCopy
import com.x2f.demo.core.state.ProfileLoad
import com.x2f.demo.core.state.RecordCopy
import com.x2f.demo.core.state.badgesFromApi
import com.x2f.demo.core.state.PublicReview
import com.x2f.demo.core.state.ReviewCopy
import com.x2f.demo.core.state.ReviewOutcome
import com.x2f.demo.core.state.STAR_MAX
import com.x2f.demo.core.state.TradeReviewFlow
import com.x2f.demo.core.state.TraderProfile
import com.x2f.demo.core.state.UNDER_REVIEW_LABEL
import com.x2f.demo.core.state.canDisputeReview
import com.x2f.demo.core.state.enNumber
import com.x2f.demo.core.state.jsNumber
import com.x2f.demo.core.state.reviewRating
import com.x2f.demo.core.state.reviewWords
import com.x2f.demo.ui.components.BadgeChips
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors

@Composable
private fun x2fFieldColors() = LocalX2fColors.current.let { x2f ->
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = x2f.ink,
        unfocusedTextColor = x2f.ink,
        focusedBorderColor = x2f.monero,
        unfocusedBorderColor = x2f.line,
        cursorColor = x2f.monero,
    )
}

/**
 * TradeReview.tsx in the live room: nothing while loading, after a failed read or once this side is done; the rating
 * card while the API says this side may rate; "Rating saved" (then "How's X2F doing?" when asked) after a star or
 * Neutral rating; the neutral line after a 409 nothing-to-rate; nothing after Skip review.
 */
@Composable
fun TradeReviewSection(flow: TradeReviewFlow) {
    val x2f = LocalX2fColors.current
    val s by flow.state.collectAsState()
    val m = s.mount ?: return
    when {
        s.outcome == ReviewOutcome.Skipped -> Unit
        s.outcome == ReviewOutcome.Gone -> Text(ReviewCopy.GONE, color = x2f.inkMuted, fontSize = 14.sp)
        s.saved -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RatingSaved(m.counterparty)
            if (s.ask) FeedbackCardView(flow.feedback)
        }
        else -> s.shownCard?.let { X2fCard { ReviewCard(it, flow) } }
    }
}

/** ReviewCard.tsx `RatingSaved`. */
@Composable
private fun RatingSaved(counterparty: String) {
    val x2f = LocalX2fColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.semantics { contentDescription = ReviewCopy.SAVED_LABEL },
    ) {
        Icon(Icons.Filled.Check, contentDescription = null, tint = x2f.good, modifier = Modifier.size(20.dp))
        Text(ReviewCopy.saved(counterparty), color = x2f.ink, fontSize = 14.sp)
    }
}

/** FeedbackCard.tsx: "How's X2F doing?". */
@Composable
fun FeedbackCardView(flow: FeedbackFlow) {
    val x2f = LocalX2fColors.current
    val s by flow.state.collectAsState()
    when (s.phase) {
        FeedbackPhase.Closed -> return
        FeedbackPhase.Sent -> {
            Text(FeedbackCopy.SENT, color = x2f.inkMuted, fontSize = 14.sp)
            return
        }
        else -> Unit
    }
    X2fCard(modifier = Modifier.semantics { contentDescription = FeedbackCopy.HEADING }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(FeedbackCopy.HEADING, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text(FeedbackCopy.SUB, color = x2f.inkMuted, fontSize = 13.sp)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.selectableGroup().semantics { contentDescription = FeedbackCopy.MOODS_LABEL },
            ) {
                Mood.entries.forEach { mood ->
                    X2fBadgePill(
                        text = mood.label,
                        accent = if (s.mood == mood) x2f.monero else null,
                        modifier = Modifier.selectable(selected = s.mood == mood, role = Role.RadioButton, onClick = { flow.setMood(mood) }),
                    )
                }
            }
            OutlinedTextField(
                value = s.note,
                onValueChange = { flow.setNote(it) },
                label = { Text(FeedbackCopy.NOTE) },
                placeholder = { Text(FeedbackCopy.NOTE_PLACEHOLDER) },
                minLines = 3,
                colors = x2fFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(FeedbackCopy.PRIVACY, color = x2f.inkMuted, fontSize = 12.sp)
            s.error?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
            X2fSecondaryButton(s.sendLabel, onClick = { flow.submit() }, enabled = s.canSend, modifier = Modifier.fillMaxWidth())
            TextButton(onClick = { flow.later() }, modifier = Modifier.fillMaxWidth()) {
                Text(FeedbackCopy.LATER, color = x2f.inkMuted)
            }
        }
    }
}

/** Profile.tsx `Stars`: filled then empty stars, or Neutral. */
@Composable
private fun ReviewStars(r: PublicReview) {
    val x2f = LocalX2fColors.current
    val stars = r.stars
    if (r.neutral || stars == null) {
        Text(ProfileCopy.NEUTRAL, color = x2f.inkMuted, fontSize = 13.sp)
        return
    }
    Row(modifier = Modifier.semantics { contentDescription = ProfileCopy.starsLabel(stars) }) {
        Text("★".repeat(stars), color = x2f.monero, fontSize = 14.sp)
        Text("★".repeat(STAR_MAX - stars), color = x2f.line, fontSize = 14.sp)
    }
}

/** Profile.tsx `Review`: never who left it, month and year only. */
@Composable
private fun ReviewRow(r: PublicReview, onDispute: ((String) -> Unit)?) {
    val x2f = LocalX2fColors.current
    Column(modifier = Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ReviewStars(r)
            Text("${r.age} · ${r.method}", color = x2f.inkMuted, fontSize = 12.sp)
        }
        // Task 19: a disputed review shows "Under review" at once, to everyone.
        if (r.underReview) Text(UNDER_REVIEW_LABEL, color = x2f.caution, fontSize = 12.sp)
        reviewWords(r)?.let { Text(it, color = x2f.ink, fontSize = 13.sp) }
        r.note?.let { Text(it, color = x2f.ink, fontSize = 13.sp) }
        val id = r.id
        if (onDispute != null && id != null && canDisputeReview(r)) {
            TextButton(onClick = { onDispute(id) }) { Text(DisputeReviewCopy.DISPUTE, color = x2f.monero) }
        }
    }
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    val x2f = LocalX2fColors.current
    Column(modifier = modifier) {
        Text(value, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        Text(label, color = x2f.inkMuted, fontSize = 12.sp)
    }
}

/**
 * Profile.tsx `ProfileView`: presence, stats, the badge chips (with "Choose badges" on my own), the reviews, the record
 * line ("Verify" while the record is public), then my own links (Signed record) or, on another trader's, [theirActions]
 * (Block and the private notes).
 */
@Composable
fun LiveProfileView(
    p: TraderProfile,
    onDispute: ((String) -> Unit)?,
    onChooseBadges: (() -> Unit)? = null,
    onRecordSettings: (() -> Unit)? = null,
    onPublicRecord: ((String) -> Unit)? = null,
    theirActions: (@Composable () -> Unit)? = null,
    onMyOffers: (() -> Unit)? = null,
) {
    val x2f = LocalX2fColors.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        X2fCard {
            Text(p.tradeTag, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 20.sp)
            Text(ProfileCopy.presence(p.online, p.memberSince), color = x2f.inkMuted, fontSize = 13.sp)
            if (p.away) X2fBadgePill(ProfileCopy.AWAY)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Stat(enNumber(p.stats.completedTrades), ProfileCopy.COMPLETED, Modifier.weight(1f))
            val pct = p.stats.positivePct
            if (pct != null) {
                Stat("${jsNumber(pct)}%", ProfileCopy.positive(p.stats.ratedReviews), Modifier.weight(1f))
            } else {
                Stat("–", ProfileCopy.NO_PCT, Modifier.weight(1f))
            }
            p.stats.typicalMinutes?.let { Stat(ProfileCopy.typicalValue(it), ProfileCopy.TYPICAL, Modifier.weight(1f)) }
        }
        Text(ProfileCopy.disputes(p.stats.disputesWon, p.stats.disputesLost), color = x2f.inkMuted, fontSize = 13.sp)
        p.tradedOverXmr?.let { Text(ProfileCopy.traded(it), color = x2f.inkMuted, fontSize = 13.sp) }
        p.imported.forEach { Text(ProfileCopy.imported(it), color = x2f.inkMuted, fontSize = 13.sp) }
        X2fCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(ProfileCopy.BADGES, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                if (p.self && onChooseBadges != null) {
                    TextButton(onClick = onChooseBadges) { Text(RecordCopy.CHOOSE_BADGES, color = x2f.monero) }
                }
            }
            // Only the badges the app knows are drawn; Featured are the first ones (New included).
            val badges = badgesFromApi(p.featuredBadges + p.moreBadges)
            if (badges.isEmpty()) {
                Text(ProfileCopy.NO_BADGES, color = x2f.inkMuted, fontSize = 13.sp)
            } else {
                BadgeChips(p.tradeTag, badges, badgesFromApi(p.featuredBadges).size)
            }
        }
        X2fCard {
            Text(ProfileCopy.RECENT_REVIEWS, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            if (p.reviews.isEmpty()) {
                Text(ProfileCopy.NO_REVIEWS, color = x2f.inkMuted, fontSize = 13.sp)
            } else {
                p.reviews.forEach { ReviewRow(it, onDispute.takeIf { p.self }) }
            }
        }
        if (p.pgpProtected) Text(ProfileCopy.PGP, color = x2f.inkMuted, fontSize = 13.sp)
        if (p.recordPublic) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(RecordCopy.PROFILE_LINE, color = x2f.inkMuted, fontSize = 13.sp)
                if (onPublicRecord != null) {
                    TextButton(onClick = { onPublicRecord(p.tradeTag) }) { Text(RecordCopy.VERIFY, color = x2f.monero) }
                } else {
                    Text(" ${RecordCopy.VERIFY}", color = x2f.inkMuted, fontSize = 13.sp)
                }
            }
        }
        if (p.self && onMyOffers != null) {
            // Profile.tsx own-links: "My offers (N)" opens My offers (/profile/offers).
            X2fSecondaryButton(ProfileCopy.myOffers(p.offers), onClick = onMyOffers, modifier = Modifier.fillMaxWidth())
        } else {
            Text(if (p.self) ProfileCopy.myOffers(p.offers) else ProfileCopy.offers(p.offers), color = x2f.inkMuted, fontSize = 13.sp)
        }
        if (p.self) {
            if (onRecordSettings != null) X2fSecondaryButton(RecordCopy.TITLE, onClick = onRecordSettings, modifier = Modifier.fillMaxWidth())
        } else {
            theirActions?.invoke()
        }
    }
}

/** Profile.tsx `Loaded`: the profile, or Loading, "No trader has that name." or the failure with Try again. */
@Composable
fun LiveProfileScreen(
    flow: LiveProfileFlow,
    onDispute: ((String) -> Unit)?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onChooseBadges: (() -> Unit)? = null,
    onRecordSettings: (() -> Unit)? = null,
    onPublicRecord: ((String) -> Unit)? = null,
    theirActions: (@Composable (TraderProfile) -> Unit)? = null,
    onMyOffers: (() -> Unit)? = null,
) {
    val x2f = LocalX2fColors.current
    val load by flow.state.collectAsState()
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = ProfileCopy.TITLE, onBack = onBack)
        when (val l = load) {
            ProfileLoad.Loading -> Text(ProfileCopy.LOADING, color = x2f.inkMuted)
            ProfileLoad.Missing -> Text(ProfileCopy.NOT_FOUND, color = x2f.inkMuted)
            ProfileLoad.Failed -> {
                Text(ProfileCopy.LOAD_FAILED, color = x2f.danger)
                X2fPrimaryButton(ProfileCopy.RETRY, onClick = { flow.retry() }, modifier = Modifier.fillMaxWidth())
            }
            is ProfileLoad.Ok -> LiveProfileView(
                l.profile,
                onDispute,
                onChooseBadges,
                onRecordSettings,
                onPublicRecord,
                theirActions?.let { slot -> { slot(l.profile) } },
                onMyOffers,
            )
        }
    }
}

/** DisputeReview.tsx: the review as my profile shows it, a required reason, Send to a moderator, Back to my profile. */
@Composable
fun LiveDisputeReviewScreen(flow: DisputeReviewFlow, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val s by flow.state.collectAsState()
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = DisputeReviewCopy.TITLE, onBack = onBack)
        when (s.phase) {
            DisputeReviewPhase.Loading -> Text(DisputeReviewCopy.LOADING, color = x2f.inkMuted)
            DisputeReviewPhase.Missing -> Text(DisputeReviewCopy.MISSING, color = x2f.inkMuted)
            DisputeReviewPhase.Sent -> Text(DisputeReviewCopy.SENT, color = x2f.ink)
            else -> Unit
        }
        val review = s.review
        if (review != null) {
            X2fCard {
                Text("${reviewRating(review)} · ${review.age} · ${review.method}", color = x2f.inkMuted, fontSize = 13.sp)
                reviewWords(review)?.let { Text(it, color = x2f.inkMuted, fontSize = 13.sp) }
                review.note?.let { Text(it, color = x2f.ink, fontSize = 14.sp) }
            }
            Text(DisputeReviewCopy.INTRO, color = x2f.inkMuted, fontSize = 13.sp)
            OutlinedTextField(
                value = s.reason,
                onValueChange = { flow.setReason(it) },
                label = { Text(DisputeReviewCopy.REASON) },
                supportingText = { Text(DisputeReviewCopy.REASON_HINT) },
                minLines = 6,
                colors = x2fFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            (s.phase as? DisputeReviewPhase.Failed)?.let { Text(it.message, color = x2f.danger, fontSize = 13.sp) }
            X2fPrimaryButton(DisputeReviewCopy.SEND, onClick = { flow.submit() }, enabled = s.canSend, modifier = Modifier.fillMaxWidth())
        }
        // With no review to dispute, the way back is the screen's one action (the primary).
        if (review == null && s.phase != DisputeReviewPhase.Loading) {
            X2fPrimaryButton(DisputeReviewCopy.CANCEL, onClick = onBack, modifier = Modifier.fillMaxWidth())
        } else {
            X2fSecondaryButton(DisputeReviewCopy.CANCEL, onClick = onBack, modifier = Modifier.fillMaxWidth())
        }
    }
}
