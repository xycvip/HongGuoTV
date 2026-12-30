// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hongguotv.core.LocalReservation
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.d

/**
 * 应用内「预约已上线」集中提醒弹窗（TV 端）。
 *
 * 多部剧同时上线时在一个界面横向展示，不再逐部排队弹出：
 *  - 点击某张海报：只确认该剧已读并进入该剧详情；
 *  - 点击该剧下方「已读」：只确认该剧已读，不跳转；
 *  - 点击「全部已读」或关闭弹窗：批量确认本批全部已读，不删除任何预约记录。
 */
@Composable
fun ReservationAlertDialog(
    alerts: List<LocalReservation>,
    onOpen: (LocalReservation) -> Unit,
    onAcknowledge: (LocalReservation) -> Unit,
    onAcknowledgeAll: () -> Unit,
) {
    if (alerts.isEmpty()) return
    AppDialog(
        title = "预约已上线",
        message = "有 ${alerts.size} 部预约剧集已上线，点击海报查看详情",
        dismissText = null,
        confirmText = "全部已读",
        onConfirm = onAcknowledgeAll,
        onDismiss = onAcknowledgeAll,
        content = {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(d(12)),
                verticalAlignment = Alignment.Top,
            ) {
                alerts.forEach { item ->
                    val series = item.series
                    Column(
                        Modifier.width(d(126)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(d(6)),
                    ) {
                        PosterCard(
                            series = series,
                            onClick = { onOpen(item) },
                            width = d(126),
                            showTitle = false,
                            genre = series.genreLabel(),
                            subtitle = item.publishText.ifBlank { "已上线" },
                        )
                        Text(
                            series.title,
                            style = MaterialTheme.typography.labelMedium,
                            color = Paper.Primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                        TvButton(
                            text = "已读",
                            onClick = { onAcknowledge(item) },
                            modifier = Modifier.width(d(126)),
                            tone = ButtonTone.Ghost,
                        )
                    }
                }
            }
        },
    )
}
