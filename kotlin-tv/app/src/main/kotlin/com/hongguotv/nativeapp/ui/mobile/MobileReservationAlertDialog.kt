// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.hongguotv.core.LocalReservation

/**
 * 应用内「预约已上线」集中提醒弹窗（手机端）。
 *
 * 多部剧同时上线时集中在一个界面展示，不再逐部弹出：
 *  - 点击某张海报或该剧「去看看」：只确认该剧已读并进入该剧详情；
 *  - 点击该剧「已读」：只确认该剧已读，不跳转；
 *  - 点击「全部已读」或点遮罩关闭：批量确认本批全部已读，不删除预约记录。
 */
@Composable
fun MobileReservationAlertDialog(
    alerts: List<LocalReservation>,
    onOpen: (LocalReservation) -> Unit,
    onAcknowledge: (LocalReservation) -> Unit,
    onAcknowledgeAll: () -> Unit,
) {
    if (alerts.isEmpty()) return
    Dialog(
        onDismissRequest = onAcknowledgeAll,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xAA000000)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .padding(horizontal = 24.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(MobileColors.Card)
                    .border(1.dp, MobileColors.Line, RoundedCornerShape(24.dp))
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .width(40.dp)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(MobileColors.Accent),
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    "预约已上线",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MobileColors.Ink,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "有 ${alerts.size} 部预约剧集已上线，点击海报查看详情",
                    fontSize = 13.sp,
                    color = MobileColors.Muted,
                    textAlign = TextAlign.Center,
                    lineHeight = 19.sp,
                )
                Spacer(Modifier.height(16.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    alerts.forEach { item ->
                        val series = item.series
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(MobileColors.CanvasDeep)
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .width(66.dp)
                                    .aspectRatio(2f / 3f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(onClick = { onOpen(item) }),
                            ) {
                                MobileImage(series.cover, Modifier.fillMaxSize(), fallback = series.title)
                                Box(
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        series.title,
                                        color = Color.White,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    series.title,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MobileColors.Ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    item.publishText.ifBlank { "已上线 · 点击海报查看详情" },
                                    fontSize = 11.5.sp,
                                    color = MobileColors.Muted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(MobileColors.Cream)
                                            .border(1.dp, MobileColors.Line, RoundedCornerShape(14.dp))
                                            .clickable(onClick = { onAcknowledge(item) })
                                            .padding(horizontal = 12.dp, vertical = 5.dp),
                                    ) {
                                        Text("已读", fontSize = 11.5.sp, color = MobileColors.InkSoft)
                                    }
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(MobileColors.Accent)
                                            .clickable(onClick = { onOpen(item) })
                                            .padding(horizontal = 12.dp, vertical = 5.dp),
                                    ) {
                                        Text("去看看", fontSize = 11.5.sp, color = Color.White, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(RoundedCornerShape(23.dp))
                        .background(MobileColors.Cream)
                        .border(1.dp, MobileColors.Line, RoundedCornerShape(23.dp))
                        .clickable(onClick = onAcknowledgeAll),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("全部已读", color = MobileColors.InkSoft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
