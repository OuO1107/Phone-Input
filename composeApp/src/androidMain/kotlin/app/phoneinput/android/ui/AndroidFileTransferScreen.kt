package app.phoneinput.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import app.phoneinput.android.transfer.AndroidTransferHost
import app.phoneinput.transfer.ui.FileTransferPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 手机端「文件互传」封装：绑定系统多选文件、选择发送文件夹及选择接收保存目录（SAF）。
 */
@Composable
internal fun AndroidFileTransferScreen(
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val service = AndroidTransferHost.service ?: return
    val platform = AndroidTransferHost.platform ?: return
    val state by service.state.collectAsState()
    val scope = rememberCoroutineScope()

    val pickFilesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val items = withContext(Dispatchers.IO) { platform.itemsFromDocumentUris(uris) }
            service.addItems(items)
        }
    }

    val pickFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val items = withContext(Dispatchers.IO) { platform.itemsFromTreeUri(uri) }
            service.addItems(items)
        }
    }

    val pickSaveDirLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        platform.setSaveTreeUri(uri)
    }

    FileTransferPage(
        state = state,
        canOpenFolder = platform.canOpenFolder,
        canRevealFile = platform.canRevealFile,
        onBack = onBack,
        onRefresh = service::refreshPeers,
        onAddManualPeer = service::addManualPeer,
        onPickFiles = { pickFilesLauncher.launch(arrayOf("*/*")) },
        onPickFolder = { pickFolderLauncher.launch(null) },
        onAddText = service::addText,
        onRemoveQueueItem = service::removeQueueItem,
        onClearQueue = service::clearQueue,
        onSendQueueTo = service::sendQueueTo,
        onCancelSession = service::cancelSession,
        onDismissFinishedTasks = service::dismissFinishedTasks,
        onSetAutoAccept = service::setAutoAccept,
        onSetAlias = service::setAlias,
        onChangeSavePath = { pickSaveDirLauncher.launch(null) },
        onOpenSaveFolder = service::openSaveFolder,
        onRevealFile = service::revealFile,
        onCopyText = service::copyText,
        onClearHistory = service::clearHistory,
        onClearNotice = service::clearNotice,
        modifier = modifier,
    )
}
