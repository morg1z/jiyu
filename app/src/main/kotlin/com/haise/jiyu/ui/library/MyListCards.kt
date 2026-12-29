package com.haise.jiyu.ui.library

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState


import com.haise.jiyu.ui.components.plainCombinedClickable
import compose.icons.TablerIcons
import compose.icons.tablericons.*


import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember

import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.ui.theme.GlowCyan
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.violetGlow

/**
 * Dlazdicova karta titulu v knihovne - vytazeno z MyListScreen.kt.
 */
@Composable
internal fun AnimeMangaCard(
    manga: MangaEntity,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    isSelected: Boolean = false,
    unreadCount: Int = 0,
    totalCount: Int = 0,
    hasDownloads: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessHigh),
        label = "card_scale",
    )
    Box(
        modifier = Modifier
            .aspectRatio(0.74f)
            .scale(scale)
            .violetGlow(radius = 16f, alpha = if (isSelected) 0.4f else 0.15f)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF101829))
            .then(
                // Ramecek kolem cele karty jen pri vyberu - normalne postup cteni ukazuje
                // uzsi lista dole (stejne jako v seznamovem zobrazeni, LibraryListRow), ne
                // ramecek na vsech stranach (uzivatelsky pozadavek - v gridu to vypadalo jako
                // "bary i na bocich" oproti cistemu spodnimu baru v listu).
                if (isSelected) {
                    Modifier.border(width = 2.dp, color = GlowViolet, shape = RoundedCornerShape(12.dp))
                } else {
                    Modifier
                },
            )
            .plainCombinedClickable(interaction, onLongClick = { onLongPress() }) { onClick() },
    ) {
        AsyncImage(model = manga.coverUrl, contentDescription = manga.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        // Dimming overlay when selected
        if (isSelected) {
            Box(modifier = Modifier.fillMaxSize().background(GlowViolet.copy(alpha = 0.35f)))
        }
        Box(modifier = Modifier.fillMaxWidth().height(80.dp).align(Alignment.BottomCenter).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE5070B14)))))
        Column(modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 7.dp, vertical = 6.dp)) {
            Text(text = manga.title, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 14.sp)
            if (totalCount > 0) {
                val readCount = totalCount - unreadCount
                Text(text = stringResource(R.string.mylist_read_total_count, readCount, totalCount), color = Color.White.copy(alpha = 0.55f), fontSize = 9.sp, lineHeight = 11.sp)
                Spacer(Modifier.height(4.dp))
                val progress = (readCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
                Box(modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.2f))) {
                    Box(modifier = Modifier.fillMaxWidth(progress).fillMaxHeight().background(GlowViolet, RoundedCornerShape(50)))
                }
            }
        }
        // Selection checkmark — top-left when selected
        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .background(GlowViolet, CircleShape)
                    .size(22.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(TablerIcons.CircleCheck, contentDescription = stringResource(R.string.mylist_selected_desc), tint = Color.White, modifier = Modifier.size(16.dp))
            }
        }
        // Top-right badges stacked in a Column so they never overlap at large font scales
        if (!isSelected && (unreadCount > 0 || manga.contentType != "MANGA")) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (unreadCount > 0) {
                    Box(
                        modifier = Modifier
                            .background(GlowViolet, RoundedCornerShape(50))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = if (unreadCount > 99) "99+" else "$unreadCount", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold, lineHeight = 11.sp)
                    }
                }
                if (manga.contentType != "MANGA") {
                    val badgeColor = contentTypeBadgeColor(manga.contentType)
                    Box(
                        modifier = Modifier
                            .background(badgeColor.copy(alpha = 0.90f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Text(text = manga.contentType, color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold, lineHeight = 10.sp)
                    }
                }
            }
        }
        // Offline icon — top-left (only when not selected)
        if (hasDownloads && !isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .background(GlowCyan.copy(alpha = 0.85f), RoundedCornerShape(50))
                    .padding(3.dp),
            ) {
                Icon(TablerIcons.CloudDownload, contentDescription = stringResource(R.string.mylist_downloaded_offline), tint = Color.White, modifier = Modifier.size(10.dp))
            }
        }
    }
}
