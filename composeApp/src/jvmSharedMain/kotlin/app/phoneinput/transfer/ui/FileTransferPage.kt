package app.phoneinput.transfer.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.phoneinput.transfer.*
import app.phoneinput.ui.components.*
import app.phoneinput.ui.icons.PmIcons
import app.phoneinput.ui.theme.PmColors
import app.phoneinput.ui.theme.PmDisplay
import app.phoneinput.ui.theme.PmMono
import app.phoneinput.ui.theme.PmRadius

/**
 * 随心控「文件互传」页面（电脑端与手机端共用，Halo 深色风格，简体中文）。
 */
@Composable
internal fun FileTransferPage(
    state: TransferUiState,
    canOpenFolder: Boolean,
    canRevealFile: Boolean,
    onBack: (() -> Unit)? = null,
    onRefresh: () -> Unit,
    onAddManualPeer: (String) -> Unit,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onAddText: (String) -> Unit,
    onRemoveQueueItem: (String) -> Unit,
    onClearQueue: () -> Unit,
    onSendQueueTo: (PeerEntry) -> Unit,
    onCancelSession: (String) -> Unit,
    onDismissFinishedTasks: () -> Unit,
    onSetAutoAccept: (Boolean) -> Unit,
    onSetAlias: (String) -> Unit,
    onChangeSavePath: () -> Unit,
    onOpenSaveFolder: () -> Unit,
    onRevealFile: (String) -> Unit,
    onCopyText: (String) -> Unit,
    onClearHistory: () -> Unit,
    onClearNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showTextDialog by remember { mutableStateOf(false) }
    var showAddPeerDialog by remember { mutableStateOf(false) }
    var showAliasDialog by remember { mutableStateOf(false) }
    var showClearHistoryDialog by remember { mutableStateOf(false) }

    BoxWithConstraints(modifier.fillMaxSize().background(PmColors.Bg)) {
        val wide = maxWidth >= 820.dp
        val outerPad = if (wide) 24.dp else 16.dp
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(outerPad),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HeaderBar(
                state = state,
                onBack = onBack,
                onRefresh = onRefresh,
                onAddPeer = { showAddPeerDialog = true },
                onEditAlias = { showAliasDialog = true },
            )

            state.serverError?.let { Banner(it, PmColors.Danger) }
            if (state.portFallback && state.serverRunning) {
                Banner("默认端口 53317 已被占用（可能已运行官方 LocalSend），当前使用备用端口 ${state.listenPort}", PmColors.Warn)
            }
            state.notice?.let { msg ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(PmRadius.Control))
                        .background(PmColors.IrisBg).border(1.dp, PmColors.IrisLine, RoundedCornerShape(PmRadius.Control))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(msg, color = PmColors.IrisSoft, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text(
                        "知道了",
                        color = PmColors.Iris,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClearNotice).padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            if (wide) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        NearbyDevicesCard(
                            peers = state.peers,
                            scanning = state.scanning,
                            queueCount = state.queue.size,
                            onRefresh = onRefresh,
                            onAddPeer = { showAddPeerDialog = true },
                            onSendTo = onSendQueueTo,
                        )
                        SettingsCard(
                            state = state,
                            canOpenFolder = canOpenFolder,
                            onSetAutoAccept = onSetAutoAccept,
                            onChangeSavePath = onChangeSavePath,
                            onOpenSaveFolder = onOpenSaveFolder,
                            onEditAlias = { showAliasDialog = true },
                        )
                    }
                    Column(Modifier.weight(1.15f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        SendQueueCard(
                            queue = state.queue,
                            totalSize = state.queueTotalSize,
                            onPickFiles = onPickFiles,
                            onPickFolder = onPickFolder,
                            onOpenText = { showTextDialog = true },
                            onRemoveItem = onRemoveQueueItem,
                            onClearQueue = onClearQueue,
                        )
                        if (state.tasks.isNotEmpty()) {
                            TransferProgressCard(
                                tasks = state.tasks,
                                onCancelSession = onCancelSession,
                                onDismissFinished = onDismissFinishedTasks,
                                onCopyText = onCopyText,
                                onRevealFile = if (canRevealFile) onRevealFile else null,
                            )
                        }
                        HistoryCard(
                            history = state.history,
                            onCopyText = onCopyText,
                            onRevealFile = if (canRevealFile) onRevealFile else null,
                            onClearClick = { showClearHistoryDialog = true },
                        )
                    }
                }
            } else {
                SendQueueCard(
                    queue = state.queue,
                    totalSize = state.queueTotalSize,
                    onPickFiles = onPickFiles,
                    onPickFolder = onPickFolder,
                    onOpenText = { showTextDialog = true },
                    onRemoveItem = onRemoveQueueItem,
                    onClearQueue = onClearQueue,
                )
                if (state.tasks.isNotEmpty()) {
                    TransferProgressCard(
                        tasks = state.tasks,
                        onCancelSession = onCancelSession,
                        onDismissFinished = onDismissFinishedTasks,
                        onCopyText = onCopyText,
                        onRevealFile = if (canRevealFile) onRevealFile else null,
                    )
                }
                NearbyDevicesCard(
                    peers = state.peers,
                    scanning = state.scanning,
                    queueCount = state.queue.size,
                    onRefresh = onRefresh,
                    onAddPeer = { showAddPeerDialog = true },
                    onSendTo = onSendQueueTo,
                )
                SettingsCard(
                    state = state,
                    canOpenFolder = canOpenFolder,
                    onSetAutoAccept = onSetAutoAccept,
                    onChangeSavePath = onChangeSavePath,
                    onOpenSaveFolder = onOpenSaveFolder,
                    onEditAlias = { showAliasDialog = true },
                )
                HistoryCard(
                    history = state.history,
                    onCopyText = onCopyText,
                    onRevealFile = if (canRevealFile) onRevealFile else null,
                    onClearClick = { showClearHistoryDialog = true },
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    if (showTextDialog) {
        TextInputDialog(
            title = "发送文本消息",
            placeholder = "输入要发送的文字、链接或剪贴板内容…",
            confirmLabel = "加入队列",
            singleLine = false,
            onDismiss = { showTextDialog = false },
            onConfirm = {
                onAddText(it)
                showTextDialog = false
            },
        )
    }
    if (showAddPeerDialog) {
        TextInputDialog(
            title = "手动添加设备",
            placeholder = "输入局域网 IP 或 IP:端口（如 192.168.1.20）",
            confirmLabel = "探测并添加",
            singleLine = true,
            onDismiss = { showAddPeerDialog = false },
            onConfirm = {
                onAddManualPeer(it)
                showAddPeerDialog = false
            },
        )
    }
    if (showAliasDialog) {
        TextInputDialog(
            title = "修改本机名称",
            initial = state.alias,
            placeholder = "显示在附近设备列表中的名称",
            confirmLabel = "保存",
            singleLine = true,
            onDismiss = { showAliasDialog = false },
            onConfirm = {
                onSetAlias(it)
                showAliasDialog = false
            },
        )
    }
    if (showClearHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showClearHistoryDialog = false },
            containerColor = PmColors.Surface2,
            title = { Text("清空历史记录", color = PmColors.Text, fontWeight = FontWeight.Bold) },
            text = { Text("确定要清空全部发送与接收记录吗？此操作不会删除已保存的文件。", color = PmColors.TextBody, fontSize = 14.sp) },
            dismissButton = {
                TextButton(onClick = { showClearHistoryDialog = false }) { Text("取消", color = PmColors.TextMuted) }
            },
            confirmButton = {
                TextButton(onClick = {
                    onClearHistory()
                    showClearHistoryDialog = false
                }) { Text("清空", color = PmColors.Danger, fontWeight = FontWeight.SemiBold) }
            },
        )
    }
}

@Composable
private fun HeaderBar(
    state: TransferUiState,
    onBack: (() -> Unit)?,
    onRefresh: () -> Unit,
    onAddPeer: () -> Unit,
    onEditAlias: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (onBack != null) {
            RoundIconButton(PmIcons.Back, "返回", onBack, size = 40.dp, container = PmColors.Surface2, content = PmColors.Text)
        }
        IconTile(PmIcons.Transfer, size = 42.dp, tint = PmColors.Accent, background = PmColors.AccentBg)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("文件互传", color = PmColors.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold, fontFamily = PmDisplay)
                StatusChip(
                    text = if (state.serverRunning) "LocalSend v2" else "未监听",
                    color = if (state.serverRunning) PmColors.Accent else PmColors.Warn,
                )
            }
            val addrText = state.lanAddresses.firstOrNull()?.let { "$it:${state.listenPort}" } ?: "等待局域网地址"
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onEditAlias),
            ) {
                Text(
                    state.alias.ifBlank { "随心控设备" },
                    color = PmColors.TextBody,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text("· $addrText", color = PmColors.TextMuted, fontSize = 12.sp, fontFamily = PmMono, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        RoundIconButton(PmIcons.Plus, "手动添加 IP", onAddPeer, size = 38.dp, container = PmColors.Surface2, content = PmColors.Text)
        RoundIconButton(PmIcons.Rotate, "刷新设备", onRefresh, size = 38.dp, container = PmColors.Surface2, content = if (state.scanning) PmColors.Accent else PmColors.Text)
    }
}

@Composable
private fun NearbyDevicesCard(
    peers: List<PeerEntry>,
    scanning: Boolean,
    queueCount: Int,
    onRefresh: () -> Unit,
    onAddPeer: () -> Unit,
    onSendTo: (PeerEntry) -> Unit,
) {
    PmCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PulseDot(if (scanning) PmColors.Accent else if (peers.any { it.online }) PmColors.Accent else PmColors.TextFaint, pulsing = scanning)
            SectionLabel("附近设备（${peers.count { it.online }} 在线）", Modifier.weight(1f))
            Text(
                if (scanning) "正在扫描…" else "刷新",
                color = PmColors.Accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onRefresh).padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (peers.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(PmRadius.Control))
                    .background(PmColors.Surface2).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (scanning) "正在通过组播与局域网探测查找设备…" else "暂未发现附近设备",
                    color = PmColors.TextBody,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    "请确保电脑端与手机端处于同一局域网，并保持随心控「文件互传」或官方 LocalSend 已打开。",
                    color = PmColors.TextMuted,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlineButton("重新刷新", onClick = onRefresh, icon = PmIcons.Rotate, height = 36.dp, horizontalPadding = 12.dp)
                    OutlineButton("输入 IP 添加", onClick = onAddPeer, icon = PmIcons.Plus, height = 36.dp, horizontalPadding = 12.dp)
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                peers.forEach { peer ->
                    PeerRow(peer, queueCount = queueCount, onClick = { onSendTo(peer) })
                }
            }
            if (queueCount > 0) {
                Text("点击任意设备即可发送队列中的 $queueCount 项内容", color = PmColors.AccentSoft, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun PeerRow(peer: PeerEntry, queueCount: Int, onClick: () -> Unit) {
    val typeIcon = when (peer.deviceType.lowercase()) {
        "mobile" -> PmIcons.Phone
        "desktop" -> PmIcons.Monitor
        "web" -> PmIcons.Globe
        "server", "headless" -> PmIcons.Server
        else -> PmIcons.Link
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(PmRadius.Control))
            .background(PmColors.Surface2)
            .border(1.dp, if (peer.online && queueCount > 0) PmColors.AccentLine else PmColors.Border, RoundedCornerShape(PmRadius.Control))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconTile(
            typeIcon,
            size = 40.dp,
            tint = if (peer.online) PmColors.Accent else PmColors.TextMuted,
            background = if (peer.online) PmColors.AccentBg else PmColors.Surface3,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(peer.alias, color = PmColors.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                StatusChip(deviceTypeLabel(peer.deviceType), PmColors.Iris)
                if (peer.protocol.equals("https", true)) StatusChip("HTTPS", PmColors.TextMuted)
            }
            val modelSuffix = peer.deviceModel.takeIf { it.isNotBlank() && !it.equals(peer.alias, true) }?.let { " · $it" }.orEmpty()
            Text(
                "${peer.address}:${peer.port}$modelSuffix",
                color = PmColors.TextMuted,
                fontSize = 12.sp,
                fontFamily = PmMono,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(if (peer.online) PmColors.Accent else PmColors.TextFaint))
                Text(if (peer.online) "在线" else "离线", color = if (peer.online) PmColors.Accent else PmColors.TextFaint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
            if (queueCount > 0) {
                Text("发送", color = PmColors.OnAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(CircleShape).background(PmColors.Accent).padding(horizontal = 10.dp, vertical = 3.dp))
            }
        }
    }
}

@Composable
private fun SendQueueCard(
    queue: List<QueuedItem>,
    totalSize: Long,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onOpenText: () -> Unit,
    onRemoveItem: (String) -> Unit,
    onClearQueue: () -> Unit,
) {
    PmCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(
                if (queue.isEmpty()) "发送内容" else "待发送队列（${queue.size} 项 · ${formatBytes(totalSize)}）",
                Modifier.weight(1f),
            )
            if (queue.isNotEmpty()) {
                Text(
                    "清空",
                    color = PmColors.TextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClearQueue).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionPill("选文件", PmIcons.FileDoc, onPickFiles, Modifier.weight(1f))
            ActionPill("选文件夹", PmIcons.Folder, onPickFolder, Modifier.weight(1f))
            ActionPill("发文本", PmIcons.Message, onOpenText, Modifier.weight(1f))
        }
        if (queue.isEmpty()) {
            Text(
                "支持多选文件、整文件夹（保留目录结构）与文本消息。添加后点击左侧/下方任意设备即可发送。",
                color = PmColors.TextMuted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                queue.forEach { item ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(PmRadius.Key))
                            .background(PmColors.Surface2).padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            if (item.isText) PmIcons.Message else PmIcons.FileDoc,
                            contentDescription = null,
                            tint = if (item.isText) PmColors.Iris else PmColors.Accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                if (item.isText) item.displayName else item.relativePath,
                                color = PmColors.Text,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (item.isText) "文本消息 · ${formatBytes(item.size)}" else formatBytes(item.size),
                                color = PmColors.TextMuted,
                                fontSize = 11.sp,
                                fontFamily = PmMono,
                            )
                        }
                        RoundIconButton(PmIcons.Close, "移除", { onRemoveItem(item.id) }, size = 28.dp, container = Color.Transparent, content = PmColors.TextMuted, iconSize = 14.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionPill(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.height(44.dp).clip(RoundedCornerShape(PmRadius.Control))
            .background(PmColors.Surface2).border(1.dp, PmColors.BorderStrong, RoundedCornerShape(PmRadius.Control))
            .clickable(onClick = onClick).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, contentDescription = null, tint = PmColors.Accent, modifier = Modifier.size(18.dp))
        Text(label, color = PmColors.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun TransferProgressCard(
    tasks: List<TransferTaskState>,
    onCancelSession: (String) -> Unit,
    onDismissFinished: () -> Unit,
    onCopyText: (String) -> Unit,
    onRevealFile: ((String) -> Unit)?,
) {
    val hasFinished = tasks.any { it.finished }
    PmCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("传输进度（${tasks.count { !it.finished }} 进行中）", Modifier.weight(1f))
            if (hasFinished) {
                Text(
                    "清除已结束",
                    color = PmColors.TextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismissFinished).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            tasks.forEach { task ->
                val accent = when (task.status) {
                    TransferStatus.Completed -> PmColors.Accent
                    TransferStatus.Cancelled, TransferStatus.Rejected -> PmColors.Warn
                    TransferStatus.Failed -> PmColors.Danger
                    else -> PmColors.Iris
                }
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(PmRadius.Key))
                        .background(PmColors.Surface2).border(1.dp, PmColors.Border, RoundedCornerShape(PmRadius.Key))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            if (task.direction == TransferDirection.Send) PmIcons.Upload else PmIcons.Download,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(task.fileName, color = PmColors.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        StatusChip(task.status.label, accent)
                        if (!task.finished) {
                            RoundIconButton(PmIcons.Close, "取消传输", { onCancelSession(task.sessionId) }, size = 26.dp, container = PmColors.Surface3, content = PmColors.Danger, iconSize = 13.dp)
                        }
                    }
                    LinearProgressIndicator(
                        progress = { task.progress },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                        color = accent,
                        trackColor = PmColors.Border,
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        val sizePart = "${formatBytes(task.transferred)} / ${formatBytes(task.size)}（${(task.progress * 100).toInt()}%）"
                        Text(sizePart, color = PmColors.TextMuted, fontSize = 11.sp, fontFamily = PmMono)
                        val rightText = when (task.status) {
                            TransferStatus.Active -> "${formatSpeed(task.speedBps)} · 剩余 ${formatEta(task.etaSeconds)}"
                            TransferStatus.Waiting -> "等待 ${task.peerAlias}"
                            TransferStatus.Completed -> task.peerAlias
                            else -> task.error ?: task.peerAlias
                        }
                        Text(rightText, color = if (task.status == TransferStatus.Failed) PmColors.Danger else PmColors.TextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (task.status == TransferStatus.Completed) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (task.isText && !task.textContent.isNullOrEmpty()) {
                                Text(
                                    "复制文本",
                                    color = PmColors.Accent,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { onCopyText(task.textContent) }.padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            } else if (task.savedLocation != null) {
                                Text(task.savedLocation, color = PmColors.TextFaint, fontSize = 11.sp, fontFamily = PmMono, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                if (onRevealFile != null) {
                                    Text(
                                        "打开位置",
                                        color = PmColors.Accent,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { onRevealFile(task.savedLocation) }.padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    state: TransferUiState,
    canOpenFolder: Boolean,
    onSetAutoAccept: (Boolean) -> Unit,
    onChangeSavePath: () -> Unit,
    onOpenSaveFolder: () -> Unit,
    onEditAlias: () -> Unit,
) {
    PmCard {
        SectionLabel("接收与本机设置")
        SwitchRow(
            title = "自动接收文件",
            subtitle = "开启后收到文件直接保存，不再弹窗确认",
            checked = state.autoAccept,
            onCheckedChange = onSetAutoAccept,
            padding = PaddingValues(vertical = 8.dp),
        )
        RowDivider(0.dp)
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("接收保存路径", color = PmColors.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(
                state.savePathDisplay.ifBlank { "默认下载目录" },
                color = PmColors.TextMuted,
                fontSize = 12.sp,
                fontFamily = PmMono,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlineButton("更改路径", onClick = onChangeSavePath, icon = PmIcons.Folder, height = 36.dp, horizontalPadding = 12.dp)
                if (canOpenFolder) {
                    OutlineButton("打开目录", onClick = onOpenSaveFolder, height = 36.dp, horizontalPadding = 12.dp)
                }
            }
        }
        RowDivider(0.dp)
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onEditAlias).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("本机显示名称", color = PmColors.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(state.alias.ifBlank { "随心控设备" }, color = PmColors.TextMuted, fontSize = 12.sp)
            }
            Text("修改", color = PmColors.Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun HistoryCard(
    history: List<TransferHistoryItem>,
    onCopyText: (String) -> Unit,
    onRevealFile: ((String) -> Unit)?,
    onClearClick: () -> Unit,
) {
    PmCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(PmIcons.History, contentDescription = null, tint = PmColors.TextMuted, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            SectionLabel("历史记录（${history.size}）", Modifier.weight(1f))
            if (history.isNotEmpty()) {
                Text(
                    "清空",
                    color = PmColors.Danger,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClearClick).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (history.isEmpty()) {
            Text("暂无传输记录", color = PmColors.TextMuted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp))
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                history.take(50).forEach { item ->
                    val statusColor = when (item.status) {
                        TransferStatus.Completed -> PmColors.Accent
                        TransferStatus.Cancelled, TransferStatus.Rejected -> PmColors.Warn
                        else -> PmColors.Danger
                    }
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(PmRadius.Key))
                            .background(PmColors.Surface2).padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            if (item.direction == TransferDirection.Send) PmIcons.Upload else PmIcons.Download,
                            contentDescription = item.direction.label,
                            tint = if (item.direction == TransferDirection.Send) PmColors.Iris else PmColors.Accent,
                            modifier = Modifier.size(16.dp),
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(item.fileName, color = PmColors.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                StatusChip(item.status.label, statusColor)
                            }
                            val metaLine = buildString {
                                append(if (item.direction == TransferDirection.Send) "发送至 " else "来自 ")
                                append(item.peerAlias.ifBlank { "未知设备" })
                                append(" · ").append(formatBytes(item.size))
                                append(" · ").append(formatTimestamp(item.timestampMs))
                                if (!item.error.isNullOrBlank() && item.status != TransferStatus.Completed) {
                                    append(" · ").append(item.error)
                                }
                            }
                            Text(metaLine, color = PmColors.TextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (item.isText && !item.textContent.isNullOrEmpty()) {
                            RoundIconButton(PmIcons.Copy, "复制文本", { onCopyText(item.textContent) }, size = 28.dp, container = PmColors.Surface3, content = PmColors.Accent, iconSize = 14.dp)
                        } else if (onRevealFile != null && item.direction == TransferDirection.Receive && item.status == TransferStatus.Completed && !item.savedLocation.isNullOrBlank()) {
                            RoundIconButton(PmIcons.Folder, "打开位置", { onRevealFile(item.savedLocation) }, size = 28.dp, container = PmColors.Surface3, content = PmColors.Accent, iconSize = 14.dp)
                        }
                    }
                }
                if (history.size > 50) {
                    Text("仅显示最近 50 条（共 ${history.size} 条）", color = PmColors.TextFaint, fontSize = 11.sp)
                }
            }
        }
    }
}

/**
 * 全局接收确认弹窗（挂在电脑端与手机端根容器上，切到任何页面都会弹出）。
 */
@Composable
internal fun IncomingTransferDialog(
    offer: IncomingOffer,
    onAccept: () -> Unit,
    onReject: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onReject,
        containerColor = PmColors.Surface2,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                IconTile(PmIcons.Download, size = 36.dp, tint = PmColors.Accent, background = PmColors.AccentBg)
                Column {
                    Text(if (offer.isTextOnly) "收到文本消息" else "收到文件传输请求", color = PmColors.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "来自 ${offer.sender.alias}（${deviceTypeLabel(offer.sender.deviceType)} · ${offer.senderAddress}）",
                        color = PmColors.TextMuted,
                        fontSize = 12.sp,
                    )
                }
            }
        },
        text = {
            Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val preview = offer.firstTextPreview
                if (offer.isTextOnly && !preview.isNullOrEmpty()) {
                    SelectionContainer {
                        Text(
                            preview,
                            color = PmColors.Text,
                            fontSize = 14.sp,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(PmRadius.Key))
                                .background(PmColors.Surface).padding(12.dp),
                        )
                    }
                } else {
                    Text(
                        "共 ${offer.files.size} 项 · 总大小 ${formatBytes(offer.totalSize)}",
                        color = PmColors.TextBody,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    offer.files.forEach { file ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(PmColors.Surface).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(if (file.isTextMessage) PmIcons.Message else PmIcons.FileDoc, null, tint = PmColors.Accent, modifier = Modifier.size(16.dp))
                            Text(file.fileName, color = PmColors.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(formatBytes(file.size), color = PmColors.TextMuted, fontSize = 11.sp, fontFamily = PmMono)
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onReject) {
                Text("拒绝", color = PmColors.Danger, fontWeight = FontWeight.SemiBold)
            }
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                colors = ButtonDefaults.buttonColors(containerColor = PmColors.Accent, contentColor = PmColors.OnAccent),
                shape = RoundedCornerShape(PmRadius.Control),
                border = BorderStroke(0.dp, Color.Transparent),
            ) {
                Text("接收", fontWeight = FontWeight.Bold)
            }
        },
    )
}

@Composable
private fun TextInputDialog(
    title: String,
    placeholder: String,
    confirmLabel: String,
    initial: String = "",
    singleLine: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PmColors.Surface2,
        title = { Text(title, color = PmColors.Text, fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                placeholder = { Text(placeholder, color = PmColors.TextFaint) },
                singleLine = singleLine,
                minLines = if (singleLine) 1 else 4,
                maxLines = if (singleLine) 1 else 8,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = PmColors.Text,
                    unfocusedTextColor = PmColors.Text,
                    focusedBorderColor = PmColors.Accent,
                    unfocusedBorderColor = PmColors.BorderStrong,
                    cursorColor = PmColors.Accent,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = PmColors.TextMuted) }
        },
        confirmButton = {
            TextButton(
                enabled = value.isNotBlank(),
                onClick = { onConfirm(value) },
            ) {
                Text(confirmLabel, color = if (value.isNotBlank()) PmColors.Accent else PmColors.TextFaint, fontWeight = FontWeight.Bold)
            }
        },
    )
}
