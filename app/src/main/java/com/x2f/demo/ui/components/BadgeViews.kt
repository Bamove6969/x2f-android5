package com.x2f.demo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.BadgeDef
import com.x2f.demo.core.state.BadgeTone
import com.x2f.demo.core.state.FEATURED_BADGES
import com.x2f.demo.core.state.KIT_GLYPHS
import com.x2f.demo.core.state.badgeSheetTitle
import com.x2f.demo.core.state.chipLabel
import com.x2f.demo.core.state.moreBadgesLabel
import com.x2f.demo.core.state.svgPathData
import com.x2f.demo.ui.theme.LocalX2fColors

/*
 * The kit's badge seal, chip, "+N", row and phone sheet (web ui/Badges.tsx). The glyphs are the web's stroke paths
 * (ui/kitGlyphs.tsx), drawn as vectors here: no icon font, no material-icons-extended.
 */

private val glyphCache = HashMap<Pair<String, Float>, ImageVector>()

/** kitGlyphs.tsx `KitGlyph`: a 24-unit stroke glyph (round caps and joins), tinted where it is drawn. */
fun kitGlyph(name: String, stroke: Float = 1.75f): ImageVector = synchronized(glyphCache) {
    glyphCache.getOrPut(name to stroke) {
        ImageVector.Builder(name = "kit-$name", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(
                pathData = addPathNodes(svgPathData(KIT_GLYPHS.getValue(name))),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = stroke,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
    }
}

@Composable
private fun toneColor(tone: BadgeTone): Color {
    val x2f = LocalX2fColors.current
    return when (tone) {
        BadgeTone.ESCROW -> x2f.escrow
        BadgeTone.CAUTION -> x2f.caution
        BadgeTone.INK -> x2f.ink
        BadgeTone.INK_MUTED -> x2f.inkMuted
    }
}

/** Badges.tsx `GLYPH`: the glyph size for each seal size. */
private fun glyphSize(size: Int): Int = when (size) {
    22 -> 13
    28 -> 16
    else -> 20
}

/** Badges.tsx `BadgeSeal` (3.2): a 16% tone wash with a 55% ring; hidden from accessibility (the text beside it names it). */
@Composable
fun BadgeSeal(badge: BadgeDef, size: Int = 40) {
    val c = toneColor(badge.tone)
    Box(
        modifier = Modifier
            .size(size.dp)
            .background(c.copy(alpha = 0.16f), CircleShape)
            .border(1.dp, c.copy(alpha = 0.55f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        val glyph = badge.glyph
        if (glyph != null) {
            Icon(kitGlyph(glyph), contentDescription = null, tint = c, modifier = Modifier.size(glyphSize(size).dp))
        } else {
            val num = (if (size == 40) badge.num40 ?: badge.num else badge.num).orEmpty()
            Text(
                num,
                color = c,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = if (size == 40) 11.sp else if (size == 28) 9.sp else 8.sp,
                maxLines = 1,
            )
        }
    }
}

/** Badges.tsx `BadgeChip` (3.3): the 30 dp pill (seal and name) in a 44 dp touch target; named by [chipLabel]. */
@Composable
fun BadgeChip(badge: BadgeDef, onOpen: () -> Unit) {
    val x2f = LocalX2fColors.current
    val c = toneColor(badge.tone)
    val label = chipLabel(badge)
    Box(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .clickable(role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 30.dp)
                .border(1.dp, c.copy(alpha = 0.55f), RoundedCornerShape(15.dp))
                .padding(start = 4.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BadgeSeal(badge, 22)
            Text(badge.name, color = x2f.ink, fontSize = 13.sp)
        }
    }
}

/** Badges.tsx `BadgeRow` (3.5): the 40 seal, the name and the meaning. */
@Composable
fun BadgeRow(badge: BadgeDef) {
    val x2f = LocalX2fColors.current
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        BadgeSeal(badge, 40)
        Column {
            Text(badge.name, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(badge.meaning, color = x2f.inkMuted, fontSize = 13.sp)
        }
    }
}

/** Badges.tsx `BadgeSheet` (3.6): "<name>'s badges" over every visible badge. */
@Composable
fun BadgeSheet(name: String, badges: List<BadgeDef>, onClose: () -> Unit) {
    X2fSheet(title = badgeSheetTitle(name), onClose = onClose) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { badges.forEach { BadgeRow(it) } }
    }
}

/**
 * Badges.tsx `BadgeChips` (kit 2.6.3): up to [featured] chips, then "+N" with the chevron. On a phone any chip and the
 * "+N" open the sheet of all the badges (the desktop hover card has no touch counterpart).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BadgeChips(name: String, badges: List<BadgeDef>, featured: Int = FEATURED_BADGES) {
    if (badges.isEmpty()) return
    val x2f = LocalX2fColors.current
    var open by remember { mutableStateOf(false) }
    val shown = badges.take(featured.coerceAtLeast(0))
    val rest = badges.drop(featured.coerceAtLeast(0))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.Center) {
        shown.forEach { b -> BadgeChip(b) { open = true } }
        if (rest.isNotEmpty()) {
            val label = moreBadgesLabel(rest.size)
            Box(
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .clickable(role = Role.Button) { open = !open }
                    .semantics(mergeDescendants = true) { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .heightIn(min = 30.dp)
                        .border(1.dp, x2f.line, RoundedCornerShape(15.dp))
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("+${rest.size}", color = x2f.ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    Icon(kitGlyph("chevron-down", 2f), contentDescription = null, tint = x2f.inkMuted, modifier = Modifier.size(14.dp))
                }
            }
        }
    }
    if (open) BadgeSheet(name, badges) { open = false }
}
