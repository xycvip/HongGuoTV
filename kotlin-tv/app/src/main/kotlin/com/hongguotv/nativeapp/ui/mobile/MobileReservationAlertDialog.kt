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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
 * 应用内「预约已上线」弹窗（手机端）。
 *
 * 海报本身可点击：点海报或「去看看」→ 写已读并打开详情；点「知道了」/点遮罩 → 只写已读。
 * 多条上线提醒按队列依次弹出，由调用方在确认后推进队列。
 */
@Composable
fun MobileReservationAlertDialog(
    reservation: LocalReservation,
    pendingCount: Int,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val series = reservation.series
    val message = buildString {
        append("你预约的《${series.title}》已经上线啦")
        if (pendingCount > 1) append("，还有 ${pendingCount - 1} 部已上线")
        append("。")
    }
    Dialog(
        onDismissRequest = onDismiss,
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
                    .padding(horizontal = 30.dp)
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
                    message,
                    fontSize = 13.sp,
                    color = MobileColors.Muted,
                    textAlign = TextAlign.Center,
                    lineHeight = 19.sp,
                )
                Spacer(Modifier.height(16.dp))
                // 海报即入口：整张可点击，直接进详情。
                Box(
                    Modifier
                        .width(132.dp)
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MobileColors.CanvasDeep)
                        .clickable(onClick = onOpen),
                ) {
                    MobileImage(series.cover, Modifier.fillMaxSize(), fallback = series.title)
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                    ) {
                        Text(
                            series.title,
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("点击海报查看详情", fontSize = 11.5.sp, color = MobileColors.Subtle)
                Spacer(Modifier.height(18.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            .clip(RoundedCornerShape(23.dp))
                            .background(MobileColors.Cream)
                            .border(1.dp, MobileColors.Line, RoundedCornerShape(23.dp))
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("知道了", color = MobileColors.InkSoft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(Modifier.weight(1.2f)) {
                        MobilePrimaryButton(
                            text = "去看看",
                            onClick = onOpen,
                            icon = null,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
