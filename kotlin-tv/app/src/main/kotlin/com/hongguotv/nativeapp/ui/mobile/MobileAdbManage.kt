// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.ui.mobile

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hongguotv.nativeapp.AdbConsole
import com.hongguotv.nativeapp.AdbLink
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

// ──────────────────────────────────────────────────────────────────────────────
// 应用管理：搜索 + 过滤 + 列表 + 应用信息弹层（启动 / 强制停止 / 停用 / 启用 / 卸载）
// ──────────────────────────────────────────────────────────────────────────────

private sealed interface AdbAppAction {
    val app: AdbConsole.AppInfo

    data class Launch(override val app: AdbConsole.AppInfo) : AdbAppAction
    data class Stop(override val app: AdbConsole.AppInfo) : AdbAppAction
    data class Enable(override val app: AdbConsole.AppInfo) : AdbAppAction
    data class Disable(override val app: AdbConsole.AppInfo) : AdbAppAction
    data class Uninstall(override val app: AdbConsole.AppInfo) : AdbAppAction
}

@Composable
internal fun AdbAppsPage(
    status: AdbLink.Status,
) {
    val context = LocalContext.current
    val iconBusy by AdbConsole.iconBusy.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf<List<AdbConsole.AppInfo>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<AdbConsole.AppInfo?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var busyPkg by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<AdbAppAction?>(null) }
    var installBusy by remember { mutableStateOf(false) }
    var downloadPkg by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        onDispose { AdbConsole.cancelPendingIcons() }
    }

    fun reload() {
        if (loading) return
        loading = true
        scope.launch {
            AdbConsole.listApps()
                .onSuccess {
                    apps = it
                    error = ""
                }
                .onFailure { e ->
                    val message = e.message?.takeIf { it.isNotBlank() } ?: "读取电视应用列表失败"
                    if (apps == null) error = message else adbToast(context, message)
                }
            loading = false
        }
    }

    // 从手机里选一个 APK 安装到电视（与应用管理列表/状态无关，不强制是红果TV）。
    val installLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && !installBusy) {
            installBusy = true
            scope.launch {
                AdbConsole.installLocalApk(context, uri)
                    .onSuccess { outcome ->
                        val message = when (outcome) {
                            AdbLink.InstallOutcome.INSTALLED -> "已安装到电视"
                            AdbLink.InstallOutcome.ALREADY_INSTALLED -> "电视已安装该应用"
                            AdbLink.InstallOutcome.BLOCKED_BY_VENDOR -> "电视拦截了静默安装，请在电视上用遥控器确认"
                            AdbLink.InstallOutcome.FAILED -> "安装未完成，请查看提示"
                        }
                        adbToast(context, message)
                        reload()
                    }
                    .onFailure { e ->
                        adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "安装失败，请检查所选 APK")
                    }
                installBusy = false
            }
        }
    }

    fun openDetail(app: AdbConsole.AppInfo) {
        detail = app
        detailLoading = true
        scope.launch {
            // 连续点不同应用时以最后一次选择为准：旧请求的结果回来时直接丢弃。
            val sameTarget = { detail?.pkg == app.pkg }
            AdbConsole.appDetail(app.pkg)
                .onSuccess { if (sameTarget()) detail = it }
                .onFailure { e ->
                    if (sameTarget()) {
                        adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "读取应用信息失败")
                    }
                }
            if (sameTarget()) detailLoading = false
        }
    }

    fun runAction(action: AdbAppAction) {
        val pkg = action.app.pkg
        if (busyPkg.isNotBlank()) return
        busyPkg = pkg
        val transform: (AdbConsole.AppInfo) -> AdbConsole.AppInfo = { info ->
            when (action) {
                is AdbAppAction.Launch -> info.copy(enabled = true, running = true)
                is AdbAppAction.Stop -> info.copy(running = false)
                is AdbAppAction.Enable -> info.copy(enabled = true)
                is AdbAppAction.Disable -> info.copy(enabled = false, running = false)
                is AdbAppAction.Uninstall -> info
            }
        }
        scope.launch {
            val result: Result<Unit> = when (action) {
                is AdbAppAction.Launch -> AdbConsole.launchApp(pkg)
                is AdbAppAction.Stop -> AdbConsole.forceStop(pkg)
                is AdbAppAction.Enable -> AdbConsole.setEnabled(pkg, true)
                is AdbAppAction.Disable -> AdbConsole.setEnabled(pkg, false)
                is AdbAppAction.Uninstall -> AdbConsole.uninstallApp(pkg)
            }
            result.onSuccess {
                adbToast(
                    context,
                    when (action) {
                        is AdbAppAction.Launch -> "已启动 $pkg"
                        is AdbAppAction.Stop -> "已强制停止 $pkg"
                        is AdbAppAction.Enable -> "已启用 $pkg"
                        is AdbAppAction.Disable -> "已停用 $pkg"
                        is AdbAppAction.Uninstall -> "已卸载 $pkg"
                    },
                )
                apps = apps?.map { if (it.pkg == pkg) transform(it) else it }
                    ?.filterNot { action is AdbAppAction.Uninstall && it.pkg == pkg }
                detail = when {
                    detail?.pkg != pkg -> detail
                    action is AdbAppAction.Uninstall -> null
                    else -> detail?.let(transform)
                }
            }.onFailure { e ->
                adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "操作失败")
            }
            busyPkg = ""
        }
    }

    fun downloadAppApk(app: AdbConsole.AppInfo) {
        if (downloadPkg.isNotBlank()) return
        downloadPkg = app.pkg
        adbToast(context, "正在下载安装包到手机…")
        scope.launch {
            AdbConsole.downloadAppApk(context, app)
                .onSuccess { saved ->
                    val size = AdbConsole.formatSize(saved.sizeBytes)
                    adbToast(context, "已保存到 ${saved.displayPath}（$size）")
                }
                .onFailure { e ->
                    adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "下载安装包失败")
                }
            downloadPkg = ""
        }
    }

    LaunchedEffect(Unit) { reload() }

    val filtered = apps.orEmpty().filter { app ->
        val matchType = when (filter) {
            1 -> !app.system
            2 -> app.system
            else -> true
        }
        matchType && (query.isBlank() || app.pkg.contains(query.trim(), ignoreCase = true))
    }
    val counts = apps?.let { list ->
        listOf(list.size, list.count { !it.system }, list.count { it.system })
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 10.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .height(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MobileColors.Card)
                        .border(1.dp, MobileColors.Line, RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Search, null, tint = MobileColors.Muted, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(7.dp))
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        textStyle = TextStyle(color = MobileColors.Ink, fontSize = 12.5.sp),
                        cursorBrush = SolidColor(MobileColors.Accent),
                        decorationBox = { inner ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (query.isEmpty()) {
                                    Text("搜索应用包名", color = MobileColors.Subtle, fontSize = 12.5.sp)
                                }
                                inner()
                            }
                        },
                    )
                    if (query.isNotEmpty()) {
                        Icon(
                            Icons.Rounded.Close,
                            "清空搜索",
                            tint = MobileColors.Muted,
                            modifier = Modifier
                                .size(15.dp)
                                .clickable { query = "" },
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                AdbAccentButton(
                    text = if (installBusy) "安装中…" else "安装",
                    onClick = { installLauncher.launch("application/vnd.android.package-archive") },
                    icon = Icons.Rounded.Add,
                    enabled = !installBusy && !status.busy,
                    height = 40.dp,
                    radius = 12.dp,
                    fontSize = 12.5.sp,
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf("全部", "第三方", "系统").forEachIndexed { index, label ->
                    val count = counts?.getOrNull(index)
                    AdbChip(
                        label = if (count != null) "$label $count" else label,
                        active = filter == index,
                        onClick = { filter = index },
                    )
                }
                Spacer(Modifier.weight(1f))
                if (loading && apps != null) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 1.8.dp,
                        color = MobileColors.Accent,
                    )
                } else if (iconBusy) {
                    Text("图标加载中…", color = MobileColors.Muted, fontSize = 10.sp, maxLines = 1)
                } else {
                    Text("点击应用查看信息", color = MobileColors.Subtle, fontSize = 10.sp, maxLines = 1)
                }
            }
            if (status.transferring || status.installing) {
                Box(
                    Modifier
                        .padding(horizontal = 16.dp)
                        .padding(top = 8.dp),
                ) {
                    AdbTransferProgress(status)
                }
            }
            Spacer(Modifier.height(9.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 10.dp)
                    .mobileCard(18.dp),
            ) {
                when {
                    apps == null && loading -> CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(22.dp),
                        strokeWidth = 2.dp,
                        color = MobileColors.Accent,
                    )
                    apps == null && error.isNotBlank() -> Column(
                        Modifier
                            .align(Alignment.Center)
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            error,
                            color = MobileColors.Muted,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(10.dp))
                        AdbGhostButton(
                            text = "重试",
                            onClick = { reload() },
                            height = 38.dp,
                            fontSize = 12.sp,
                        )
                    }
                    filtered.isEmpty() -> Text(
                        if (query.isNotBlank()) "没有匹配的应用" else "电视上没有可列出的应用",
                        color = MobileColors.Subtle,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    else -> LazyColumn(
                        Modifier
                            .fillMaxSize()
                            .padding(horizontal = 14.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        itemsIndexed(filtered, key = { _, app -> app.pkg }) { index, app ->
                            AdbAppRow(
                                app = app,
                                busy = busyPkg.isNotBlank(),
                                onOpen = { openDetail(app) },
                                onLaunch = { runAction(AdbAppAction.Launch(app)) },
                                onStop = { runAction(AdbAppAction.Stop(app)) },
                            )
                            if (index < filtered.lastIndex) AdbHairline()
                        }
                    }
                }
            }
        }

        MobileSheet(visible = detail != null, onDismiss = { detail = null }) {
            val app = detail ?: return@MobileSheet
            MobileSheetTitle(title = "应用信息", subtitle = app.pkg)
            AdbAppDetailContent(
                app = app,
                loading = detailLoading,
                busy = busyPkg.isNotBlank(),
                downloading = downloadPkg == app.pkg,
                onDownload = { downloadAppApk(app) },
                onRun = { action -> runAction(action) },
                onConfirm = { action -> confirm = action },
            )
        }
    }

    confirm?.let { action ->
        when (action) {
            is AdbAppAction.Disable -> LanConfirmDialog(
                title = "停用应用",
                message = "确认停用「${action.app.pkg}」？\n将执行 pm disable-user --user 0。停用后应用会从电视桌面隐藏，不会删除数据，可随时重新启用。",
                okText = "确认停用",
                danger = true,
                onConfirm = {
                    confirm = null
                    runAction(action)
                },
                onDismiss = { confirm = null },
            )
            is AdbAppAction.Uninstall -> LanConfirmDialog(
                title = "卸载第三方应用",
                message = "确认卸载「${action.app.pkg}」？\n将执行 pm uninstall --user 0，应用数据会被删除。",
                okText = "确认卸载",
                danger = true,
                onConfirm = {
                    confirm = null
                    detail = null
                    runAction(action)
                },
                onDismiss = { confirm = null },
            )
            else -> Unit
        }
    }
}

@Composable
private fun AdbAppRow(
    app: AdbConsole.AppInfo,
    busy: Boolean,
    onOpen: () -> Unit,
    onLaunch: () -> Unit,
    onStop: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AdbAppIcon(app = app, size = 36.dp, radius = 10.dp, fontSize = 14.sp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    app.pkg,
                    color = if (app.enabled) MobileColors.Ink else MobileColors.Muted,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!app.enabled) {
                    Spacer(Modifier.width(5.dp))
                    AdbMiniBadge("已停用")
                }
                if (app.running && app.enabled) {
                    Spacer(Modifier.width(5.dp))
                    AdbMiniBadge("运行中", accent = true)
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                buildString {
                    append(if (app.system) "系统应用" else "第三方应用")
                    if (app.versionName.isNotBlank() && app.versionName != "—") append(" · v").append(app.versionName)
                },
                color = MobileColors.Muted,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        AdbMiniButton("启动", onClick = onLaunch, enabled = app.enabled && !busy, accent = true)
        Spacer(Modifier.width(5.dp))
        AdbMiniButton("停止", onClick = onStop, enabled = app.enabled && !busy)
    }
}

/** 真实应用图标：优先缓存，否则从电视拉取 APK 解析；加载中/失败回退到首字母图标。 */
@Composable
private fun AdbAppIcon(
    app: AdbConsole.AppInfo,
    size: androidx.compose.ui.unit.Dp,
    radius: androidx.compose.ui.unit.Dp,
    fontSize: androidx.compose.ui.unit.TextUnit,
    cancelWhenHidden: Boolean = true,
) {
    val context = LocalContext.current
    val iconRevision by AdbConsole.iconRevision.collectAsStateWithLifecycle()
    fun decodeCached(): ImageBitmap? =
        AdbConsole.cachedAppIcon(context, app.pkg)?.let { file ->
            runCatching { BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() }.getOrNull()
        }
    var bitmap by remember(app.pkg) { mutableStateOf(decodeCached()) }
    // 列表滚动离开时取消该行还在排队的图标请求，让当前可见应用的图标优先加载；
    // 已开始拉取的任务不打断，完成后写缓存。
    DisposableEffect(app.pkg, cancelWhenHidden) {
        onDispose {
            if (cancelWhenHidden) AdbConsole.cancelIconRequest(app.pkg)
        }
    }
    LaunchedEffect(app.pkg, iconRevision) {
        if (bitmap != null) return@LaunchedEffect
        val cached = decodeCached()
        if (cached != null) {
            bitmap = cached
            return@LaunchedEffect
        }
        // 与行生命周期解耦：滚动出屏不取消、不误记失败，后台拉完自动刷新这一行。
        AdbConsole.requestAppIcon(context, app.pkg)
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = app.pkg,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(radius)),
        )
    } else {
        AdbAppLetterIcon(app = app, size = size, radius = radius, fontSize = fontSize)
    }
}

@Composable
private fun AdbAppLetterIcon(app: AdbConsole.AppInfo, size: androidx.compose.ui.unit.Dp, radius: androidx.compose.ui.unit.Dp, fontSize: androidx.compose.ui.unit.TextUnit) {
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(radius))
            .background(if (app.system) MobileColors.Cream else MobileColors.SoftAccent),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            app.pkg.firstOrNull()?.uppercase() ?: "A",
            color = if (app.system) MobileColors.Muted else MobileColors.AccentText,
            fontSize = fontSize,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun AdbAppDetailContent(
    app: AdbConsole.AppInfo,
    loading: Boolean,
    busy: Boolean,
    downloading: Boolean,
    onDownload: () -> Unit,
    onRun: (AdbAppAction) -> Unit,
    onConfirm: (AdbAppAction) -> Unit,
) {
    val disabled = busy || loading
    Column(
        Modifier
            .padding(horizontal = 20.dp)
            .padding(top = 8.dp, bottom = 18.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AdbAppIcon(app = app, size = 46.dp, radius = 13.dp, fontSize = 18.sp, cancelWhenHidden = false)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        app.pkg,
                        color = MobileColors.Ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!app.enabled) {
                        Spacer(Modifier.width(5.dp))
                        AdbMiniBadge("已停用")
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    if (app.system) "系统预装应用" else "第三方应用",
                    color = MobileColors.Muted,
                    fontSize = 11.sp,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .mobileCard(16.dp)
                .padding(horizontal = 13.dp, vertical = 2.dp),
        ) {
            val rows = listOf(
                "版本" to "v${app.versionName.ifBlank { "—" }}",
                "占用空间" to if (app.apkSizeBytes > 0L) AdbConsole.formatSize(app.apkSizeBytes) else "—",
                "安装来源" to if (app.system) "系统预装 (/system)" else "第三方安装 (/data/app)",
                "运行状态" to when {
                    !app.enabled -> "已停用"
                    app.running -> "运行中"
                    else -> "未运行"
                },
                "启用状态" to if (app.enabled) "已启用" else "已停用",
            )
            rows.forEachIndexed { index, (key, value) ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(key, color = MobileColors.Muted, fontSize = 11.5.sp, modifier = Modifier.width(76.dp))
                    Text(
                        value,
                        color = MobileColors.Ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (index < rows.lastIndex) AdbHairline()
            }
        }
        if (loading) {
            Spacer(Modifier.height(8.dp))
            Text("正在读取更多应用信息…", color = MobileColors.Subtle, fontSize = 11.sp)
        }
        Spacer(Modifier.height(12.dp))
        AdbAccentButton(
            text = if (downloading) "正在下载安装包…" else "下载到本机",
            onClick = onDownload,
            icon = Icons.Rounded.Download,
            enabled = !disabled && !downloading && !busy,
            modifier = Modifier.fillMaxWidth(),
            height = 44.dp,
            fontSize = 12.5.sp,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AdbGhostButton(
                text = "启动",
                onClick = { onRun(AdbAppAction.Launch(app)) },
                icon = Icons.Rounded.PlayArrow,
                enabled = app.enabled && !disabled,
                modifier = Modifier.weight(1f),
                height = 44.dp,
                fontSize = 12.5.sp,
            )
            AdbGhostButton(
                text = "强制停止",
                onClick = { onRun(AdbAppAction.Stop(app)) },
                icon = Icons.Rounded.Stop,
                enabled = app.enabled && !disabled,
                modifier = Modifier.weight(1f),
                height = 44.dp,
                fontSize = 12.5.sp,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (app.enabled) {
                AdbGhostButton(
                    text = "停用应用",
                    onClick = { onConfirm(AdbAppAction.Disable(app)) },
                    icon = Icons.Rounded.PowerSettingsNew,
                    enabled = !disabled,
                    modifier = Modifier.weight(1f),
                    height = 44.dp,
                    fontSize = 12.5.sp,
                )
            } else {
                AdbGhostButton(
                    text = "启用应用",
                    onClick = { onRun(AdbAppAction.Enable(app)) },
                    icon = Icons.Rounded.PowerSettingsNew,
                    enabled = !disabled,
                    contentColor = MobileColors.AccentText,
                    modifier = Modifier.weight(1f),
                    height = 44.dp,
                    fontSize = 12.5.sp,
                )
            }
            if (app.system) {
                AdbGhostButton(
                    text = "卸载",
                    onClick = {},
                    icon = Icons.Rounded.DeleteOutline,
                    enabled = false,
                    modifier = Modifier.weight(1f),
                    height = 44.dp,
                    fontSize = 12.5.sp,
                )
            } else {
                AdbGhostButton(
                    text = "卸载",
                    onClick = { onConfirm(AdbAppAction.Uninstall(app)) },
                    icon = Icons.Rounded.DeleteOutline,
                    enabled = !disabled,
                    contentColor = MobileColors.Danger,
                    modifier = Modifier.weight(1f),
                    height = 44.dp,
                    fontSize = 12.5.sp,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            if (app.system) "系统预装应用不可卸载，可停用；停用后不会删除数据" else "停用后应用从电视桌面隐藏，可随时重新启用；卸载会删除应用数据",
            color = MobileColors.Subtle,
            fontSize = 10.5.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 文件管理：内部共享存储浏览 / 上传 / 下载 / 新建 / 重命名 / 删除
// ──────────────────────────────────────────────────────────────────────────────

private const val GB = 1024.0 * 1024.0 * 1024.0

@Composable
internal fun AdbFilesPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var path by remember { mutableStateOf("/sdcard") }
    var files by remember { mutableStateOf<List<AdbConsole.FileEntry>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var storage by remember { mutableStateOf<AdbConsole.Storage?>(null) }
    var busy by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<AdbConsole.FileEntry?>(null) }
    var renameTarget by remember { mutableStateOf<AdbConsole.FileEntry?>(null) }
    var deleteTarget by remember { mutableStateOf<AdbConsole.FileEntry?>(null) }
    var newFolder by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }

    /** 刷新当前目录：统一交给下方 LaunchedEffect 载入，避免和切目录并发两路请求。 */
    fun reload() {
        reloadTick++
    }

    fun openDir(dir: String) {
        if (dir != path) {
            files = null
            error = ""
            path = dir
        }
    }

    fun download(entry: AdbConsole.FileEntry) {
        if (busy) return
        busy = true
        adbToast(context, "正在下载到手机…")
        scope.launch {
            AdbConsole.downloadFile(context, entry)
                .onSuccess { saved ->
                    adbToast(context, "已保存到 ${saved.displayPath}")
                    detail = null
                }
                .onFailure { e -> adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "下载失败") }
            busy = false
        }
    }

    val uploadLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (busy) {
            adbToast(context, "正在处理上一个操作，请稍候")
            return@rememberLauncherForActivityResult
        }
        busy = true
        val targetDir = path
        scope.launch {
            val outcome = runCatching {
                val name = adbDisplayName(context, uri) ?: "upload-${System.currentTimeMillis()}"
                val dir = File(context.cacheDir, "adb-upload").also { it.mkdirs() }
                val copied = File(dir, name.replace('/', '_').replace('\\', '_'))
                val input = context.contentResolver.openInputStream(uri) ?: error("无法读取所选文件")
                input.use { source ->
                    copied.outputStream().buffered().use { output -> source.copyTo(output) }
                }
                if (!copied.isFile || copied.length() <= 0L) {
                    copied.delete()
                    error("所选文件为空")
                }
                try {
                    AdbConsole.pushFile(copied, targetDir).getOrThrow()
                } finally {
                    runCatching { copied.delete() }
                }
            }
            outcome.onSuccess { remote ->
                adbToast(context, "已上传到 $remote")
                if (path == targetDir) reload()
            }.onFailure { e ->
                adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "上传失败")
            }
            busy = false
        }
    }

    // 存储容量与当前目录无关，仅在进入页面时查询一次，避免每进一个子目录都重复执行 df。
    LaunchedEffect(Unit) {
        AdbConsole.storage("/sdcard").onSuccess { storage = it }
    }

    LaunchedEffect(path, reloadTick) {
        val target = path
        val tick = reloadTick
        files = null
        loading = true
        error = ""
        try {
            AdbConsole.listFiles(target)
                .onSuccess {
                    if (path == target && reloadTick == tick) {
                        files = it
                        error = ""
                    }
                }
                .onFailure { e ->
                    if (path == target && reloadTick == tick) {
                        files = emptyList()
                        error = e.message?.takeIf { it.isNotBlank() } ?: "读取电视文件失败"
                    }
                }
        } finally {
            if (path == target && reloadTick == tick) loading = false
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                AdbStorageCard(storage)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MobileColors.Card)
                        .border(1.dp, MobileColors.Line, RoundedCornerShape(12.dp))
                        .padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        adbBreadcrumb(path),
                        color = MobileColors.AccentText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    val parent = AdbConsole.remoteParent(path)
                    if (parent != null) {
                        Spacer(Modifier.width(8.dp))
                        AdbMiniButton(
                            text = "上一级",
                            onClick = { openDir(parent) },
                            icon = Icons.Rounded.ArrowUpward,
                        )
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        "/sdcard" to "根目录",
                        "/sdcard/Download" to "Download",
                        "/sdcard/Movies" to "Movies",
                        "/sdcard/DCIM" to "DCIM",
                        "/sdcard/Pictures" to "Pictures",
                    ).forEach { (dir, label) ->
                        AdbChip(label = label, active = path == dir, onClick = { openDir(dir) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AdbAccentButton(
                        text = "上传到此目录",
                        onClick = { uploadLauncher.launch("*/*") },
                        icon = Icons.Rounded.UploadFile,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        height = 42.dp,
                        fontSize = 12.5.sp,
                    )
                    AdbGhostButton(
                        text = "新建",
                        onClick = { newFolder = true },
                        icon = Icons.Rounded.CreateNewFolder,
                        enabled = !busy,
                        height = 42.dp,
                        fontSize = 12.5.sp,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 16.dp)
                    .mobileCard(18.dp),
            ) {
                val list = files
                when {
                    list == null && error.isNotBlank() -> AdbFilesState(
                        text = error,
                        modifier = Modifier.align(Alignment.Center),
                        actionText = "重试",
                        onAction = { reload() },
                    )
                    list == null -> CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(22.dp),
                        strokeWidth = 2.dp,
                        color = MobileColors.Accent,
                    )
                    list.isEmpty() && error.isNotBlank() -> AdbFilesState(
                        text = error,
                        modifier = Modifier.align(Alignment.Center),
                        actionText = "重试",
                        onAction = { reload() },
                    )
                    list.isEmpty() -> Text(
                        if (loading) "正在读取目录…" else "此目录为空",
                        color = MobileColors.Subtle,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    else -> LazyColumn(
                        Modifier
                            .fillMaxSize()
                            .padding(horizontal = 14.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        itemsIndexed(list, key = { _, entry -> entry.path }) { index, entry ->
                            AdbFileRow(
                                entry = entry,
                                onOpen = {
                                    if (entry.isDir) openDir(entry.path) else detail = entry
                                },
                                onMore = { detail = entry },
                            )
                            if (index < list.lastIndex) AdbHairline()
                        }
                    }
                }
            }
            Text(
                "点击目录进入 · 点击文件下载、重命名或删除 · 文件夹不支持删除 · 仅支持操作 /sdcard 共享存储",
                color = MobileColors.Subtle,
                fontSize = 10.5.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
            )
        }

        MobileSheet(visible = detail != null, onDismiss = { detail = null }) {
            val entry = detail ?: return@MobileSheet
            val safe = AdbConsole.isSafeSharedPath(entry.path)
            val metaTime = AdbConsole.formatTime(entry.modifiedAtSec).takeIf { it.isNotBlank() }
            MobileSheetTitle(
                title = entry.name,
                subtitle = buildString {
                    append(entry.path)
                    append(" · ")
                    append(if (entry.isDir) "文件夹" else AdbConsole.formatSize(entry.sizeBytes))
                    if (metaTime != null) append(" · ").append(metaTime)
                },
            )
            Column(
                Modifier
                    .padding(horizontal = 20.dp)
                    .padding(top = 10.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!entry.isDir) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AdbAccentButton(
                            text = if (busy) "处理中…" else "下载到手机",
                            onClick = { download(entry) },
                            icon = Icons.Rounded.Download,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            height = 44.dp,
                            fontSize = 12.5.sp,
                        )
                        AdbGhostButton(
                            text = "重命名",
                            onClick = {
                                if (safe) {
                                    renameTarget = entry
                                    detail = null
                                }
                            },
                            icon = Icons.Rounded.DriveFileRenameOutline,
                            enabled = safe && !busy,
                            height = 44.dp,
                            fontSize = 12.5.sp,
                        )
                    }
                } else {
                    AdbGhostButton(
                        text = "重命名",
                        onClick = {
                            if (safe) {
                                renameTarget = entry
                                detail = null
                            }
                        },
                        icon = Icons.Rounded.DriveFileRenameOutline,
                        enabled = safe && !busy,
                        modifier = Modifier.fillMaxWidth(),
                        height = 44.dp,
                        fontSize = 12.5.sp,
                    )
                    Text(
                        "为防止误删，文件夹不支持直接删除；请进入文件夹逐个删除文件",
                        color = MobileColors.Subtle,
                        fontSize = 10.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                    )
                }
                if (!entry.isDir) {
                    AdbAccentButton(
                        text = "删除文件",
                        onClick = {
                            if (safe) {
                                deleteTarget = entry
                                detail = null
                            }
                        },
                        icon = Icons.Rounded.DeleteOutline,
                        enabled = safe && !busy,
                        danger = true,
                        modifier = Modifier.fillMaxWidth(),
                        height = 44.dp,
                        fontSize = 12.5.sp,
                    )
                }
                if (!safe) {
                    Text(
                        "仅支持重命名或删除 /sdcard 共享存储中的文件",
                        color = MobileColors.Subtle,
                        fontSize = 10.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    if (newFolder) {
        AdbTextInputDialog(
            title = "新建文件夹",
            placeholder = "文件夹名称",
            initial = "",
            confirmText = "新建",
            onConfirm = { name ->
                newFolder = false
                if (name.isNotBlank() && !busy) {
                    busy = true
                    val targetDir = path
                    scope.launch {
                        AdbConsole.createFolder(targetDir, name)
                            .onSuccess { target ->
                                adbToast(context, "已新建 ${target.substringAfterLast('/')}")
                                if (path == targetDir) reload()
                            }
                            .onFailure { e -> adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "新建失败") }
                        busy = false
                    }
                }
            },
            onDismiss = { newFolder = false },
        )
    }

    renameTarget?.let { entry ->
        AdbTextInputDialog(
            title = "重命名",
            placeholder = "新名称",
            initial = entry.name,
            confirmText = "保存",
            onConfirm = { name ->
                renameTarget = null
                if (name.isNotBlank() && name != entry.name && !busy) {
                    busy = true
                    val targetDir = path
                    scope.launch {
                        AdbConsole.renamePath(entry.path, name)
                            .onSuccess { target ->
                                adbToast(context, "已重命名为 ${target.substringAfterLast('/')}")
                                if (path == targetDir) reload()
                            }
                            .onFailure { e -> adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "重命名失败") }
                        busy = false
                    }
                }
            },
            onDismiss = { renameTarget = null },
        )
    }

    deleteTarget?.let { entry ->
        LanConfirmDialog(
            title = "删除电视文件",
            message = "确认删除「${entry.name}」？\n路径：${entry.path}\n删除后不可恢复。",
            okText = "确认删除",
            danger = true,
            onConfirm = {
                deleteTarget = null
                if (!busy) {
                    busy = true
                    val targetDir = path
                    scope.launch {
                        AdbConsole.deletePath(entry.path)
                            .onSuccess {
                                adbToast(context, "已删除 ${entry.name}")
                                if (path == targetDir) reload()
                            }
                            .onFailure { e -> adbToast(context, e.message?.takeIf { it.isNotBlank() } ?: "删除失败") }
                        busy = false
                    }
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

@Composable
private fun AdbStorageCard(storage: AdbConsole.Storage?) {
    val percent = storage?.percent ?: -1
    Column(
        Modifier
            .fillMaxWidth()
            .mobileCard(18.dp)
            .padding(horizontal = 13.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "内部共享存储",
                color = MobileColors.Ink,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (storage != null && storage.totalBytes > 0L) {
                    String.format(Locale.US, "%.1f / %.0f GB", storage.usedBytes / GB, storage.totalBytes / GB)
                } else "—",
                color = MobileColors.Muted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(5.dp)
                .clip(CircleShape)
                .background(MobileColors.Cream),
        ) {
            if (percent > 0) {
                Box(
                    Modifier
                        .fillMaxWidth(percent.coerceIn(0, 100) / 100f)
                        .height(5.dp)
                        .clip(CircleShape)
                        .background(MobileColors.Accent),
                )
            }
        }
    }
}

@Composable
private fun AdbFileRow(
    entry: AdbConsole.FileEntry,
    onOpen: () -> Unit,
    onMore: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(35.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(if (entry.isDir) MobileColors.SoftAccent else MobileColors.Cream),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (entry.isDir) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                null,
                tint = if (entry.isDir) MobileColors.AccentText else MobileColors.Muted,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                color = MobileColors.Ink,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                if (entry.isDir) {
                    "文件夹"
                } else {
                    listOfNotNull(
                        AdbConsole.formatSize(entry.sizeBytes),
                        AdbConsole.formatTime(entry.modifiedAtSec).takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                },
                color = MobileColors.Muted,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(6.dp))
        if (entry.isDir) {
            Icon(Icons.Rounded.ChevronRight, null, tint = MobileColors.Subtle, modifier = Modifier.size(17.dp))
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onMore),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.MoreVert, "更多操作", tint = MobileColors.Muted, modifier = Modifier.size(18.dp))
            }
        } else {
            Icon(Icons.Rounded.ChevronRight, null, tint = MobileColors.Subtle, modifier = Modifier.size(17.dp))
        }
    }
}

@Composable
private fun AdbFilesState(
    text: String,
    modifier: Modifier = Modifier,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier.padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text,
            color = MobileColors.Muted,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            textAlign = TextAlign.Center,
        )
        if (!actionText.isNullOrBlank() && onAction != null) {
            Spacer(Modifier.height(10.dp))
            AdbGhostButton(text = actionText, onClick = onAction, height = 38.dp, fontSize = 12.sp)
        }
    }
}

@Composable
private fun AdbTextInputDialog(
    title: String,
    placeholder: String,
    initial: String,
    confirmText: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = MobileColors.Ink, fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                placeholder = { Text(placeholder, fontSize = 12.5.sp) },
                shape = RoundedCornerShape(14.dp),
                colors = adbFieldColors(),
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (value.isNotBlank()) onConfirm(value.trim()) }),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(value.trim()) },
                enabled = value.isNotBlank(),
            ) {
                Text(
                    confirmText,
                    color = if (value.isNotBlank()) MobileColors.AccentText else MobileColors.Subtle,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = MobileColors.Muted) }
        },
        containerColor = MobileColors.Card,
    )
}

private fun adbDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
    }
}.getOrNull()?.ifBlank { null }

private fun adbBreadcrumb(path: String): String {
    val rest = path.trimEnd('/').removePrefix("/sdcard").trim('/')
    if (rest.isEmpty()) return "内部存储"
    return "内部存储 / " + rest.split('/').joinToString(" › ")
}
