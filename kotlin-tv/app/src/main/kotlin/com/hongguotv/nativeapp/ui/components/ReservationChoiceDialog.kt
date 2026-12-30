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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.hongguotv.core.Series
import com.hongguotv.nativeapp.ui.theme.Paper
import com.hongguotv.nativeapp.ui.theme.d

/**
 * 预约已上线入口解析到多部同名剧时的选择弹窗（TV 端）。
 *
 * 未登录态没有预约凭证 ↔ 正片的绑定字段；当官方搜索/季签返回多部同名可播剧时，
 * 不替用户猜，列出候选由用户选择（选中的映射由 AppViewModel 持久化）。
 */
@Composable
fun ReservationChoiceDialog(
    entryTitle: String,
    candidates: List<Series>,
    onSelect: (Series) -> Unit,
    onDismiss: () -> Unit,
) {
    if (candidates.isEmpty()) return
    AppDialog(
        title = "选择要看的剧",
        message = if (entryTitle.isBlank()) {
            "有多部同名剧集，请选择要观看的一部"
        } else {
            "《$entryTitle》有多部同名剧集，请选择要观看的一部"
        },
        dismissText = null,
        confirmText = "关闭",
        onConfirm = onDismiss,
        onDismiss = onDismiss,
        content = {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(d(12)),
                verticalAlignment = Alignment.Top,
            ) {
                candidates.forEach { candidate ->
                    Column(
                        Modifier.width(d(126)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(d(6)),
                    ) {
                        PosterCard(
                            series = candidate,
                            onClick = { onSelect(candidate) },
                            width = d(126),
                            showTitle = false,
                            subtitle = candidate.badge.takeIf { it.isNotBlank() },
                        )
                        Text(
                            candidate.badge.ifBlank { "共 ${candidate.episodes.size} 集" },
                            style = MaterialTheme.typography.labelMedium,
                            color = Paper.Secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                        if (candidate.description.isNotBlank()) {
                            Text(
                                candidate.description.trim(),
                                style = MaterialTheme.typography.labelSmall,
                                color = Paper.Secondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        },
    )
}
