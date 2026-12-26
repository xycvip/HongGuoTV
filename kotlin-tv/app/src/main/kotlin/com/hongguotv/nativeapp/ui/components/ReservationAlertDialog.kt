// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hongguotv.core.LocalReservation
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.d

/**
 * 应用内「预约已上线」弹窗（TV 端）。
 *
 * 海报即入口：整张 [PosterCard] 可聚焦、可按遥控器确定键直接进详情；
 * 主按钮「去看看」与海报是同一动作（确认已读并跳详情），次按钮「知道了」只确认已读不跳转。
 * 关闭/确认后由调用方调用 acknowledgeReservationAlert 推进队列，下一部已上线剧会接着弹。
 */
@Composable
fun ReservationAlertDialog(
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
    AppDialog(
        title = "预约已上线",
        message = message,
        confirmText = "去看看",
        dismissText = "知道了",
        onConfirm = onOpen,
        onDismiss = onDismiss,
        content = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(d(10)),
            ) {
                PosterCard(
                    series = series,
                    onClick = onOpen,
                    width = d(156),
                    showTitle = false,
                    genre = series.genreLabel(),
                )
                Text(
                    "点击海报查看详情",
                    style = MaterialTheme.typography.labelSmall,
                    color = Paper.Tertiary,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }
        },
    )
}
