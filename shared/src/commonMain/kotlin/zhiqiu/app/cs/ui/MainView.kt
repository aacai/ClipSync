package zhiqiu.app.cs.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import zhiqiu.app.cs.core.ClipProtocol
import zhiqiu.app.cs.core.ClipSyncEngine
import zhiqiu.app.cs.core.formatResidentMemory
import zhiqiu.app.cs.core.platformResidentMemory
import zhiqiu.app.cs.files.ClipItem
import zhiqiu.app.cs.files.ClipRepository
import zhiqiu.app.cs.resources.*

@Composable
internal fun MainView(
        model: AppModel,
        roomCode: String?,
        onLeave: () -> Unit,
        onOpenSettings: () -> Unit,
) {
    val status by model.status.collectAsState()
    val devices by model.devices.collectAsState()
    val lanPeers by model.lanPeers.collectAsState()
    val nickname by model.deviceName.collectAsState()
    val items by model.items.collectAsState()
    val query by model.query.collectAsState()
    val regex by model.regex.collectAsState()
    val caseSensitive by model.caseSensitive.collectAsState()
    val invalidQuery by model.invalidQuery.collectAsState()
    val failure by model.failure.collectAsState()
    val info by model.info.collectAsState()
    val transfer by model.transfer.collectAsState()
    val connecting by model.connecting.collectAsState()
    val undoDepth by model.undoDepth.collectAsState()
    val moveInfos by model.moveInfos.collectAsState()
    val unknownKeys by model.keyMismatch.collectAsState()
    val online = status is ClipSyncEngine.Status.Online
    val canSend = online || lanPeers.isNotEmpty()
    val lanIds = lanPeers.map { it.id }.toSet()
    val mqttIds = devices.map { it.id }.toSet()
    val lanOnly = lanPeers.filter { it.id !in mqttIds }
    fun browseUrl(peerId: String): String? {
        val peer = lanPeers.firstOrNull { it.id == peerId } ?: return null
        val base = peer.base() ?: return null
        if (peer.nonce.isBlank()) return null
        return base + ClipProtocol.fsPath() + "?token=" + peer.nonce
    }
    val deviceRows =
            buildList {
                if (online) add(DeviceListItem(label = deviceLabel(nickname, model.deviceOs), isSelf = true))
                devices.forEach { device ->
                    add(
                            DeviceListItem(
                                    label = deviceLabel(device.name, device.os) + if (device.id in lanIds) " · LAN" else "",
                                    browseUrl = browseUrl(device.id),
                            )
                    )
                }
                lanOnly.forEach { peer ->
                    add(
                            DeviceListItem(
                                    label = deviceLabel(peer.name, peer.os) + " · LAN",
                                    browseUrl = browseUrl(peer.id),
                            )
                    )
                }
            }
    val inRoom = deviceRows.map { it.label }

    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val rootFocus = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    var searchFocused by remember { mutableStateOf(false) }
    var barHeight by remember { mutableStateOf(0.dp) }
    var selected by rememberSaveable { mutableStateOf(-1) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var picked by remember { mutableStateOf(setOf<String>()) }
    var now by remember { mutableStateOf(nowMs()) }

    var composingNew by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ClipItem?>(null) }
    var noting by remember { mutableStateOf<ClipItem?>(null) }
    var transforming by remember { mutableStateOf<ClipItem?>(null) }
    var translating by remember { mutableStateOf<ClipItem?>(null) }
    var inspecting by remember { mutableStateOf<ClipItem?>(null) }
    var qrItem by remember { mutableStateOf<ClipItem?>(null) }
    var zooming by remember { mutableStateOf<ClipItem?>(null) }
    var moving by remember { mutableStateOf<ClipItem?>(null) }
    var safetyNumber by remember { mutableStateOf<String?>(null) }
    var devicesOpen by remember { mutableStateOf(false) }
    var shareOpen by remember { mutableStateOf(false) }
    var sendFileOpen by remember { mutableStateOf(false) }
    var sharePrompted by rememberSaveable { mutableStateOf(false) }
    var dropHovering by remember { mutableStateOf(false) }
    val recording by model.recording.collectAsState()
    val recordElapsed by model.recordElapsed.collectAsState()
    val recordSaving by model.recordSaving.collectAsState()
    val recordPreview by model.recordPreview.collectAsState()
    // 对话框/遮罩打开时不接拖入，避免松手进了看不见的底层。
    val dropEnabled =
            !composingNew &&
                    !confirmClear &&
                    editing == null &&
                    noting == null &&
                    transforming == null &&
                    translating == null &&
                    inspecting == null &&
                    zooming == null &&
                    moving == null &&
                    safetyNumber == null &&
                    !devicesOpen &&
                    !shareOpen &&
                    !sendFileOpen

    LaunchedEffect(Unit) {
        if (!sharePrompted) {
            sharePrompted = true
            if (!model.supportsClipboardAutoSync && !model.hasSavedRoom && roomCode == null) shareOpen = true
        }
    }
    LaunchedEffect(roomCode) { if (roomCode != null) shareOpen = false }

    val cursorItem = items.getOrNull(selected)
    val targets = if (picking && picked.isNotEmpty()) items.filter { it.id in picked } else listOfNotNull(cursorItem)
    val barLift by animateDpAsState(if (picking) 78.dp else 0.dp, tween(M3.MEDIUM_2, easing = M3.STANDARD), label = "barLift")

    LaunchedEffect(Unit) { rootFocus.requestFocus() }
    // 删除/撤销会让带焦点的那一行从树上消失，焦点一丢，挂在根节点上的快捷键全部失效
    // （macOS 上就是「删完条目按 Cmd+Z 没反应」）。undoDepth 一变就把焦点还给根节点。
    LaunchedEffect(undoDepth) {
        if (undoDepth > 0) runCatching { rootFocus.requestFocus() }
    }
    LaunchedEffect(items.size) { if (selected >= items.size) selected = items.size - 1 }
    LaunchedEffect(selected) { if (selected >= 0) listState.animateScrollToItem(selected) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = nowMs()
        }
    }

    fun endPicking() {
        picking = false
        picked = emptySet()
    }

    fun togglePick(item: ClipItem) {
        picked = if (item.id in picked) picked - item.id else picked + item.id
        if (picked.isEmpty()) picking = false
    }

    fun selectAllVisible() {
        if (picking && picked.isNotEmpty()) endPicking() else {
            picked = items.map { it.id }.toSet()
            picking = picked.isNotEmpty()
        }
    }

    fun moveCursor(delta: Int, extend: Boolean): Boolean {
        if (items.isEmpty()) return false
        val from = selected
        selected =
                if (from < 0) {
                    if (delta > 0) 0 else items.lastIndex
                } else {
                    (from + delta).coerceIn(0, items.lastIndex)
                }
        if (extend && picking && from in items.indices) {
            val lo = minOf(from, selected)
            val hi = maxOf(from, selected)
            picked = picked + items.subList(lo, hi + 1).map { it.id }
        }
        return true
    }

    fun moveCursorItem(delta: Int): Boolean {
        val item = cursorItem ?: return false
        val to = selected + delta
        if (to < 0 || to >= items.size) return false
        model.move(item, delta)
        selected = to
        return true
    }

    fun deleteTargets(): Boolean {
        if (searchFocused || targets.isEmpty()) return false
        model.remove(targets)
        endPicking()
        return true
    }

    fun handleChord(key: Key, modifier: Boolean, shifting: Boolean): Boolean {
        return when (key) {
            Key.F -> modifier && !searchFocused && run {
                searchFocus.requestFocus()
                true
            }
            Key.Escape ->
                    when {
                        picking -> {
                            endPicking()
                            true
                        }
                        query.isNotEmpty() -> {
                            model.updateQuery("")
                            true
                        }
                        failure != null || info != null -> {
                            model.dismissFailure()
                            model.dismissInfo()
                            true
                        }
                        else -> {
                            selected = -1
                            true
                        }
                    }
            Key.DirectionDown ->
                    !searchFocused &&
                            if (modifier && shifting) moveCursorItem(1) else moveCursor(1, extend = shifting)
            Key.DirectionUp ->
                    !searchFocused &&
                            if (modifier && shifting) moveCursorItem(-1) else moveCursor(-1, extend = shifting)
            Key.Enter ->
                    if (searchFocused && selected < 0) {
                        false
                    } else if (cursorItem != null) {
                            if (picking) togglePick(cursorItem) else model.activate(cursorItem)
                            true
                        } else {
                            false
                        }
            // 列表聚焦时退格/Delete 都按「删除条目」处理（Finder 的直觉，macOS 的退格键就是 Delete）。
            // 搜索框有自己的退格行为，searchFocused 时不让它渗透到列表；对话框是独立窗口，按键根本到不了这。
            Key.Delete, Key.Backspace -> !searchFocused && deleteTargets()
            Key.F2 -> {
                val item = cursorItem
                if (!searchFocused && item != null && item.isText) {
                    editing = item
                    true
                } else {
                    false
                }
            }
            Key.C -> if (!searchFocused && modifier && cursorItem != null) {
                model.copy(cursorItem)
                true
            } else {
                false
            }
            // 输入框里的 Cmd+Z 是撤销打字，必须留给它；只有列表焦点在我们手上时才接管。
            Key.Z -> if (modifier && !searchFocused && !composingNew && undoDepth > 0) {
                model.undoDelete()
                true
            } else {
                false
            }
            Key.D -> if (modifier && !searchFocused && cursorItem != null) {
                model.duplicate(cursorItem)
                true
            } else {
                false
            }
            Key.N -> if (modifier && !searchFocused) {
                composingNew = true
                true
            } else {
                false
            }
            Key.A -> if (modifier && !searchFocused) {
                selectAllVisible()
                true
            } else {
                false
            }
            Key.MoveHome -> if (!searchFocused && items.isNotEmpty()) {
                selected = 0
                true
            } else {
                false
            }
            Key.MoveEnd -> if (!searchFocused && items.isNotEmpty()) {
                selected = items.lastIndex
                true
            } else {
                false
            }
            else -> false
        }
    }

    fun handleKey(event: androidx.compose.ui.input.key.KeyEvent): Boolean =
            event.type == KeyEventType.KeyDown &&
                    handleChord(event.key, event.isCtrlPressed || event.isMetaPressed, event.isShiftPressed)

    fun hasOverlay() =
            composingNew || confirmClear || safetyNumber != null || devicesOpen || shareOpen ||
                    sendFileOpen ||
                    editing != null || noting != null || transforming != null || translating != null ||
                    inspecting != null || zooming != null || moving != null

    fun closeOverlay() {
        when {
            devicesOpen -> devicesOpen = false
            safetyNumber != null -> safetyNumber = null
            shareOpen -> shareOpen = false
            sendFileOpen -> sendFileOpen = false
            confirmClear -> confirmClear = false
            zooming != null -> zooming = null
            editing != null -> editing = null
            noting != null -> noting = null
            transforming != null -> transforming = null
            translating != null -> translating = null
            inspecting != null -> inspecting = null
            moving != null -> moving = null
            composingNew -> composingNew = false
        }
    }

    // 遮罩（对话框/面板）关闭后把焦点还给列表：不恢复的话焦点随弹层一起消失，后续快捷键全部失灵。
    LaunchedEffect(hasOverlay()) {
        if (!hasOverlay()) runCatching { rootFocus.requestFocus() }
    }

    DisposableEffect(Unit) {
        val removeChords =
                installKeyChords { name, mod, shift ->
                        if (hasOverlay()) {
                            if (name == "Escape") {
                                closeOverlay()
                                true
                            } else {
                                false
                            }
                        } else {
                            chordKey(name)?.let { handleChord(it, mod, shift) } == true
                        }
                    }
        onDispose(removeChords)
    }

    CompositionLocalProvider(LocalWindowSize provides rememberWindowSize()) {
        val chromePad = Modifier.fillMaxSize().padding(start = 6.dp, end = 6.dp, top = MacChromeInset.top)
        AppBackground(
                model = model,
                modifier =
                        Modifier.fillMaxSize()
                                .focusRequester(rootFocus)
                                .focusable()
                                .onPreviewKeyEvent { handleKey(it) }
                                .fileDropTarget(
                                        enabled = dropEnabled,
                                        onHovering = { dropHovering = it },
                                        onPaths = model::ingestDroppedPaths,
                                ),
                overlay = {
                    Box(
                            modifier =
                                    Modifier.align(Alignment.TopCenter)
                                            .fillMaxWidth()
                                            .widthIn(max = 940.dp)
                                            .then(chromePad),
                    ) {
                        GlassCard(
                                modifier =
                                        Modifier.align(Alignment.TopStart)
                                                .fillMaxWidth()
                                                .onSizeChanged {
                                                    barHeight = with(density) { it.height.toDp() }
                                                },
                                shape = RoundedCornerShape(20.dp),
                                forBar = true,
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Header(
                                        status,
                                        roomCode,
                                        inRoom,
                                        lanActive = lanPeers.isNotEmpty(),
                                        onLeave,
                                        onShare = { shareOpen = true },
                                        onSettings = onOpenSettings,
                                        onSafety = { safetyNumber = it },
                                        onDevices = { devicesOpen = true },
                                        onCopyRoom = { roomCode?.let(model::copyToClipboard) },
                                )
                                Toolbar(
                                        model = model,
                                        query = query,
                                        regex = regex,
                                        caseSensitive = caseSensitive,
                                        online = canSend,
                                        total = items.size,
                                        canClear = items.isNotEmpty(),
                                        undoDepth = undoDepth,
                                        picking = picking,
                                        searchFocus = searchFocus,
                                        onSearchFocused = { searchFocused = it },
                                        onToggleSelect = {
                                            if (picking) endPicking() else picking = true
                                        },
                                        onNew = { composingNew = true },
                                        onClear = { confirmClear = true },
                                        onSendFile = { sendFileOpen = true },
                                )
                            }
                        }

                        AnimatedVisibility(
                                visible = picking,
                                enter =
                                        fadeIn(tween(M3.SHORT_4, easing = M3.EMPHASIZED_IN)) +
                                                slideInVertically(
                                                        tween(M3.MEDIUM_2, easing = M3.EMPHASIZED_IN)
                                                ) { it },
                                exit =
                                        fadeOut(tween(M3.SHORT_3, easing = M3.EMPHASIZED_OUT)) +
                                                slideOutVertically(
                                                        tween(M3.SHORT_3, easing = M3.EMPHASIZED_OUT)
                                                ) { it },
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
                                label = "selectionBar",
                        ) {
                            val allPinned = targets.isNotEmpty() && targets.all { it.pinned }
                            SelectionBar(
                                    count = picked.size,
                                    allPinned = allPinned,
                                    modifier = Modifier,
                                    onCopy = { model.copySelection(targets) },
                                    onTogglePin = { model.setPinned(targets, !allPinned) },
                                    onExport = { model.exportJson(targets) },
                                    onDelete = {
                                        model.remove(targets)
                                        endPicking()
                                    },
                                    onClose = { endPicking() },
                            )
                        }

                        ToastHost(
                                model,
                                bottom = 22.dp + barLift,
                                modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                },
        ) {
            Box(
                    modifier =
                            Modifier.align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .widthIn(max = 940.dp)
                                    .then(chromePad),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    AnimatedContent(
                            targetState = items.isEmpty(),
                            transitionSpec = {
                                fadeIn(tween(M3.MEDIUM_2, easing = M3.EMPHASIZED_IN)) togetherWith
                                        fadeOut(tween(M3.SHORT_4, easing = M3.EMPHASIZED_OUT)) +
                                        scaleOut(
                                                tween(M3.MEDIUM_2, easing = M3.EMPHASIZED_OUT),
                                                targetScale = 0.97f,
                                        )
                            },
                            modifier = Modifier.fillMaxSize(),
                            label = "body",
                    ) { empty ->
                        if (empty) {
                            EmptyState(
                                    query = query,
                                    contentTop = barHeight,
                                    online = canSend,
                                    onNew = { composingNew = true },
                            ) {
                                Banners(
                                        model,
                                        status,
                                        roomCode,
                                        transfer,
                                        connecting,
                                        online,
                                        invalidQuery,
                                        onShare = { shareOpen = true },
                                )
                            }
                        } else {
                            LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding =
                                            PaddingValues(
                                                    top = barHeight + 8.dp,
                                                    bottom = 28.dp + barLift,
                                            ),
                            ) {
                                item(key = "banners") {
                                    Banners(
                                            model,
                                            status,
                                            roomCode,
                                            transfer,
                                            connecting,
                                            online,
                                            invalidQuery,
                                            onShare = { shareOpen = true },
                                    )
                                }
                                itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                                    ClipRow(
                                            model = model,
                                            item = item,
                                            now = now,
                                            position = index + 1,
                                            cursor = index == selected,
                                            picked = item.id in picked,
                                            selectionActive = picking,
                                            moveInfo = moveInfos[item.id],
                                            online = canSend,
                                            onActivate = {
                                                selected = index
                                                if (picking) togglePick(item) else model.activate(item)
                                            },
                                            onTogglePick = { togglePick(item) },
                                            onEdit = { editing = item },
                                            onNote = { noting = item },
                                            onDetail = { inspecting = item },
                                            onQr = { qrItem = item },
                                            onZoom = { zooming = item },
                                            onTransform = { transforming = item },
                                            onTranslate = { translating = item },
                                            onMoveTop = { model.moveToTop(item) },
                                            onMoveBottom = { model.moveToBottom(item) },
                                            onMoveTo = { moving = item },
                                            modifier =
                                                    Modifier.animateItem(
                                                            placementSpec =
                                                                    tween(
                                                                            M3.MEDIUM_3,
                                                                            easing = M3.EMPHASIZED,
                                                                    ),
                                                            fadeInSpec =
                                                                    tween(
                                                                            M3.MEDIUM_2,
                                                                            easing = M3.EMPHASIZED_IN,
                                                                    ),
                                                            fadeOutSpec = null,
                                                    ),
                                    )
                                }
                            }
                        }
                    }
                }
                if (dropHovering) {
                    FileDropOverlay()
                }
                if (sendFileOpen) {
                    SendFileDialog(
                            onDismiss = { sendFileOpen = false },
                            onBrowse = {
                                sendFileOpen = false
                                model.pickFiles()
                            },
                            onPaths = { paths ->
                                sendFileOpen = false
                                model.ingestDroppedPaths(paths)
                            },
                    )
                }
            }
        }
    }

    LaunchedEffect(dropEnabled) {
        if (!dropEnabled) dropHovering = false
    }

    RecordStopHost(
            recording = recording,
            saving = recordSaving,
            elapsedSec = recordElapsed,
            limitSec = AppModel.RECORD_LIMIT_SEC,
            onStop = model::stopRecording,
    )

    RecordPreviewHost(
            preview = recordPreview,
            onClose = model::dismissRecordPreview,
            onShare = model::shareRecordPreview,
            onDownload = model::downloadRecordPreview,
            onDelete = model::deleteRecordPreview,
    )

    if (composingNew) {
        NewEntryDialog(
                onDismiss = { composingNew = false },
                onSubmit = { text ->
                    composingNew = false
                    model.sendText(text)
                },
        )
    }
    if (confirmClear) {
        DeleteHistoryDialog(
                counts =
                        listOf(
                                model.countRecent(3_600_000L),
                                model.countRecent(86_400_000L),
                                model.countRecent(604_800_000L),
                                model.localCount.value,
                        ),
                onDismiss = { confirmClear = false },
                onPick = { window ->
                    confirmClear = false
                    if (window == null) model.clearAll() else model.deleteRecent(window)
                },
        )
    }
    editing?.let { item ->
        EditDialog(
                item = item,
                onDismiss = { editing = null },
                onSave = {
                    model.editItem(item, it)
                    editing = null
                },
        )
    }
    noting?.let { item ->
        NoteDialog(
                item = item,
                onDismiss = { noting = null },
                onSave = {
                    model.setNote(item, it)
                    noting = null
                },
        )
    }
    transforming?.let { item ->
        TransformDialog(
                text = item.text,
                onDismiss = { transforming = null },
                onApply = { op -> model.transform(item, op) },
        )
    }
    translating?.let { item ->
        TranslateDialog(item = item, model = model, onDismiss = { translating = null })
    }
    inspecting?.let { item ->
        DetailDialog(
                item = item,
                model = model,
                onDismiss = { inspecting = null },
                onCopy = { model.copy(item) },
                onZoom = { zooming = item },
        )
    }
    qrItem?.let { item ->
        val result = remember(item) { qrPayloadFor(item) }
        val payload = result.getOrNull()
        QrCodeDialog(
                payload = payload,
                errorKey = result.exceptionOrNull()?.message,
                onCopy =
                        payload?.let { text ->
                            {
                                model.copyToClipboard(text)
                            }
                        },
                onDismiss = { qrItem = null },
        )
    }
    zooming?.let { item ->
        ImageViewDialog(item = item, model = model, onDismiss = { zooming = null })
    }
    moving?.let { item ->
        val info = moveInfos[item.id]
        LaunchedEffect(item, info) { if (info == null) moving = null }
        if (info != null) {
            MoveToPositionDialog(
                    info = info,
                    onDismiss = { moving = null },
                    onSubmit = { target ->
                        model.moveTo(item, target)
                        moving = null
                    },
            )
        }
    }
    if (shareOpen) {
        ShareDialog(model, onDismiss = { shareOpen = false })
    }
    if (devicesOpen) {
        DevicesDialog(
                items = deviceRows,
                onBrowse = model::openUrl,
                onDismiss = { devicesOpen = false },
        )
    }
    safetyNumber?.let { number ->
        SafetyDialog(
                safety = number,
                peers = devices,
                mismatch = unknownKeys,
                onDismiss = { safetyNumber = null },
                onCopy = { model.copyToClipboard(number) },
        )
    }
}

@Composable
private fun Banners(
        model: AppModel,
        status: ClipSyncEngine.Status,
        roomCode: String?,
        transfer: ClipSyncEngine.TransferProgress?,
        connecting: Boolean,
        online: Boolean,
        invalidQuery: Boolean,
        onShare: () -> Unit,
) {
    Column(
            modifier =
                    Modifier.fillMaxWidth()
                            .padding(horizontal = ROW_HORIZONTAL_PADDING)
                            .padding(top = 18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val progress = transfer
        if (progress != null) {
            val kind =
                    if (progress.direction == ClipSyncEngine.TransferProgress.Direction.Upload) {
                        stringResource(Res.string.progress_upload)
                    } else {
                        stringResource(Res.string.progress_download)
                    }
            GlassCard(shape = RoundedCornerShape(14.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp)) {
                    Text(
                            stringResource(
                                    Res.string.progress_line,
                                    kind,
                                    progress.name,
                                    "${(progress.fraction * 100).toInt()}%",
                            ),
                            style = MaterialTheme.typography.labelSmall,
                    )
                    LinearProgressIndicator(
                            progress = { progress.fraction },
                            modifier = Modifier.fillMaxWidth().padding(top = 5.dp),
                    )
                }
            }
        }

        if (!online && !connecting) {
            if (roomCode == null) {
                InlineMessage(
                        AppIcons.Key,
                        stringResource(
                                if (model.supportsClipboardAutoSync) Res.string.banner_local_only
                                else Res.string.hint_manual_send,
                        ),
                        isError = false,
                        action = onShare,
                        actionLabel = stringResource(Res.string.share_action),
                        actionIcon = AppIcons.Key,
                )
            } else {
                InlineMessage(
                        AppIcons.Warning,
                        stringResource(Res.string.banner_disconnected, roomCode),
                        isError = true,
                        action = { model.connect() },
                        actionLabel = stringResource(Res.string.reconnect),
                )
            }
        }

        val mismatch by model.keyMismatch.collectAsState()
        if (online && mismatch.isNotEmpty()) {
            InlineMessage(
                    AppIcons.Shield,
                    stringResource(Res.string.banner_key_mismatch, mismatch.joinToString(" · ")),
                    isError = true,
            )
        }

        if (invalidQuery) {
            InlineMessage(AppIcons.Warning, stringResource(Res.string.fb_invalid_regex), isError = true)
        }
    }
}

@Composable
private fun Header(
        status: ClipSyncEngine.Status,
        roomCode: String?,
        deviceNames: List<String>,
        lanActive: Boolean,
        onLeave: () -> Unit,
        onShare: () -> Unit,
        onSettings: () -> Unit,
        onSafety: (String) -> Unit,
        onDevices: () -> Unit,
        onCopyRoom: () -> Unit,
) {
    val dark = isAppDarkTheme()
    val online = status is ClipSyncEngine.Status.Online
    val connecting = status is ClipSyncEngine.Status.Connecting
    var memory by remember { mutableStateOf(platformResidentMemory()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            memory = platformResidentMemory()
        }
    }
    val dotColor by
            animateColorAsState(
                    targetValue =
                            when {
                                online -> if (dark) SuccessGreenDark else SuccessGreen
                                connecting -> if (dark) PinAmberDark else PinAmber
                                roomCode == null -> MaterialTheme.colorScheme.outlineVariant
                                else -> MaterialTheme.colorScheme.error
                            },
                    animationSpec = tween(M3.MEDIUM_2, easing = M3.STANDARD),
                    label = "statusDot",
            )

    Row(
            modifier =
                    Modifier.fillMaxWidth()
                            .padding(start = 16.dp, end = 8.dp, top = 11.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(8.dp).background(dotColor, RoundedCornerShape(percent = 50)))
        Spacer(Modifier.width(9.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val code = roomCode
                if (code == null) {
                    Text(
                            stringResource(Res.string.local_history),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                    )
                } else {
                    Tip(stringResource(Res.string.cd_copy_room)) {
                        Row(
                                modifier =
                                        Modifier.clip(MaterialTheme.shapes.extraSmall)
                                                .background(
                                                        MaterialTheme.colorScheme.surfaceVariant,
                                                        MaterialTheme.shapes.extraSmall,
                                                )
                                                .border(
                                                        1.dp,
                                                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                                                        MaterialTheme.shapes.extraSmall,
                                                )
                                                .clickable(onClick = onCopyRoom)
                                                .padding(horizontal = 7.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                    AppIcons.Key,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(12.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                    code,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
                Spacer(Modifier.width(9.dp))
                val statusText =
                        when {
                            online -> stringResource(Res.string.status_connected)
                            connecting -> stringResource(Res.string.connecting)
                            roomCode == null -> stringResource(Res.string.status_idle)
                            else -> stringResource(Res.string.status_disconnected)
                        }
                val bytes = memory
                val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                if (bytes == null) {
                    Text(
                            statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = labelColor,
                    )
                } else {
                    Tip(stringResource(Res.string.cd_resident_memory)) {
                        Text(
                                stringResource(
                                        Res.string.resident_memory,
                                        statusText,
                                        formatResidentMemory(bytes),
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = labelColor,
                        )
                    }
                }
                if (lanActive) {
                    Spacer(Modifier.width(7.dp))
                    zhiqiu.applewidgets.kmp.oink.basic.OinkBadge(
                            text = stringResource(Res.string.lan_chip),
                            dot = true,
                            variant = zhiqiu.applewidgets.kmp.oink.basic.OinkBadgeVariant.Success,
                    )
                }
            }
            val safety = (status as? ClipSyncEngine.Status.Online)?.safetyNumber
            // 设备名单改由右侧设备图标点开；这里只留安全码入口
            if (safety != null) {
                Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier =
                                Modifier.clickable { onSafety(safety) }
                                        .padding(top = 3.dp, bottom = 3.dp, end = 8.dp),
                ) {
                    Icon(
                            AppIcons.Shield,
                            contentDescription = stringResource(Res.string.cd_safety_detail),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                            stringResource(Res.string.safety_number, safety),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                    )
                }
            }
        }
        if (online) {
            Tip(stringResource(Res.string.cd_devices)) {
                Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier =
                                Modifier.clickable(onClick = onDevices)
                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Icon(
                            AppIcons.Devices,
                            contentDescription = stringResource(Res.string.cd_devices),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("${deviceNames.size}", style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(Modifier.width(6.dp))
        }
        if (roomCode == null) {
            RowAction(AppIcons.Key, stringResource(Res.string.cd_share), onClick = onShare)
        }
        RowAction(AppIcons.Settings, stringResource(Res.string.cd_settings), onClick = onSettings)
        if (roomCode != null) {
            RowAction(AppIcons.Logout, stringResource(Res.string.cd_leave), onClick = onLeave)
        }
    }
}

/** 点「发送文件」后的框：只有拖进这块区域才上传，旁边仍可打开系统选择器。 */
@Composable
private fun SendFileDialog(
        onDismiss: () -> Unit,
        onBrowse: () -> Unit,
        onPaths: (List<String>) -> Unit,
) {
    var hovering by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val zone = RoundedCornerShape(14.dp)
    Box(
            modifier =
                    Modifier.fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.28f))
                            .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = onDismiss,
                            ),
            contentAlignment = Alignment.Center,
    ) {
        GlassCard(
                modifier =
                        Modifier.widthIn(min = 280.dp, max = 420.dp)
                                .padding(horizontal = 24.dp)
                                .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = {},
                                ),
                shape = GlassDialogShape,
                surface = scheme.surface.copy(alpha = 0.92f),
                blurRadius = 28.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp)) {
                Text(stringResource(Res.string.send_file), fontSize = 17.sp)
                Spacer(Modifier.height(12.dp))
                Box(
                        modifier =
                                Modifier.fillMaxWidth()
                                        .height(112.dp)
                                        .fileDropTarget(
                                                enabled = true,
                                                onHovering = { hovering = it },
                                                onPaths = onPaths,
                                        )
                                        .border(
                                                width = if (hovering) 2.dp else 1.5.dp,
                                                color = scheme.primary.copy(alpha = if (hovering) 0.9f else 0.45f),
                                                shape = zone,
                                        )
                                        .background(
                                                scheme.primary.copy(alpha = if (hovering) 0.12f else 0.05f),
                                                zone,
                                        )
                                        .padding(16.dp),
                        contentAlignment = Alignment.Center,
                ) {
                    Text(
                            stringResource(Res.string.send_file_drop_hint),
                            color = scheme.onSurface,
                            fontSize = 14.sp,
                    )
                }
                Spacer(Modifier.height(16.dp))
                Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
                    Button(onClick = onBrowse) { Text(stringResource(Res.string.send_file_browse)) }
                }
            }
        }
    }
}

@Composable
private fun Toolbar(
        model: AppModel,
        query: String,
        regex: Boolean,
        caseSensitive: Boolean,
        online: Boolean,
        total: Int,
        canClear: Boolean,
        undoDepth: Int,
        picking: Boolean,
        searchFocus: FocusRequester,
        onSearchFocused: (Boolean) -> Unit,
        onToggleSelect: () -> Unit,
        onNew: () -> Unit,
        onClear: () -> Unit,
        onSendFile: () -> Unit,
) {
    var toolsOpen by remember { mutableStateOf(false) }
    val recording by model.recording.collectAsState()
    OutlinedTextField(
            value = query,
            onValueChange = model::updateQuery,
            placeholder = { Text(stringResource(Res.string.search_hint)) },
            singleLine = true,
            leadingIcon = { FieldIcon(AppIcons.Search) },
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ToggleChip(Res.string.cd_case, label = "Aa", active = caseSensitive) {
                        model.toggleCaseSensitive()
                    }
                    Spacer(Modifier.width(2.dp))
                    ToggleChip(Res.string.cd_regex, label = ".*", active = regex) { model.toggleRegex() }
                    if (query.isNotEmpty()) {
                        Spacer(Modifier.width(2.dp))
                        RowAction(AppIcons.Close, stringResource(Res.string.cd_clear_search)) {
                            model.updateQuery("")
                        }
                    }
                }
            },
            shape = MaterialTheme.shapes.small,
            modifier =
                    Modifier.fillMaxWidth()
                            .padding(horizontal = 14.dp)
                            .focusRequester(searchFocus)
                            .onFocusEvent { onSearchFocused(it.isFocused) },
    )

    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 2.dp)) {
        val showCaptureInline = maxWidth >= 390.dp
        val recordLabel =
                stringResource(if (recording) Res.string.tools_stop_record else Res.string.tools_record)
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowAction(AppIcons.Send, stringResource(Res.string.send_clipboard), enabled = online) {
                model.sendClipboard()
            }
            RowAction(AppIcons.Add, stringResource(Res.string.new_entry), enabled = online, onClick = onNew)
            RowAction(
                    AppIcons.Attach,
                    stringResource(Res.string.send_file),
                    enabled = online && model.supportsFilePicker,
            ) { onSendFile() }
            RowAction(AppIcons.SelectAll, stringResource(Res.string.cd_select), active = picking, onClick = onToggleSelect)
            RowAction(AppIcons.Undo, stringResource(Res.string.cd_undo), enabled = undoDepth > 0) {
                model.undoDelete()
            }
            Spacer(Modifier.width(4.dp))
            RowAction(
                    AppIcons.Delete,
                    stringResource(Res.string.cd_clear_history),
                    enabled = canClear,
                    tinted = MaterialTheme.colorScheme.error,
                    onClick = onClear,
            )
            if (showCaptureInline) {
                RowAction(
                        AppIcons.Crop,
                        stringResource(Res.string.tools_screenshot),
                        enabled = model.supportsScreenshot,
                ) { model.takeScreenshot() }
                RowAction(
                        if (recording) AppIcons.Stop else AppIcons.Videocam,
                        recordLabel,
                        active = recording,
                        enabled = model.supportsRecording,
                ) { model.onRecordHotkey() }
            } else {
                Box {
                    RowAction(AppIcons.More, stringResource(Res.string.tools)) { toolsOpen = true }
                    DropdownMenu(expanded = toolsOpen, onDismissRequest = { toolsOpen = false }) {
                        DropdownMenuItem(
                                text = { Text(stringResource(Res.string.tools_screenshot)) },
                                enabled = model.supportsScreenshot,
                                onClick = {
                                    toolsOpen = false
                                    model.takeScreenshot()
                                },
                        )
                        DropdownMenuItem(
                                text = { Text(recordLabel) },
                                enabled = model.supportsRecording,
                                onClick = {
                                    toolsOpen = false
                                    model.onRecordHotkey()
                                },
                        )
                    }
                }
            }
            if (total > 0) {
                Spacer(Modifier.weight(1f))
                Text(
                        text = stringResource(Res.string.list_total, total),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(end = 8.dp),
                )
            }
        }
    }
}

private fun chordKey(name: String): Key? =
        when (name.lowercase()) {
            "a" -> Key.A
            "c" -> Key.C
            "d" -> Key.D
            "f" -> Key.F
            "n" -> Key.N
            "z" -> Key.Z
            "f2" -> Key.F2
            "escape" -> Key.Escape
            "enter" -> Key.Enter
            "delete", "backspace" -> Key.Delete
            "arrowup" -> Key.DirectionUp
            "arrowdown" -> Key.DirectionDown
            "home" -> Key.MoveHome
            "end" -> Key.MoveEnd
            else -> null
        }

@Composable
private fun ToggleChip(description: StringResource, label: String, active: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val spec = tween<Color>(M3.SHORT_4, easing = M3.STANDARD)
    val fill by animateColorAsState(
            if (active) scheme.primary.copy(alpha = 0.18f) else Color.Transparent,
            spec,
            label = "chipFill",
    )
    val edge by animateColorAsState(
            if (active) scheme.primary.copy(alpha = 0.6f) else scheme.outlineVariant.copy(alpha = 0.6f),
            spec,
            label = "chipEdge",
    )
    val ink by animateColorAsState(if (active) scheme.primary else scheme.onSurfaceVariant, spec, label = "chipInk")
    val cd = stringResource(description)
    Tip(cd) {
        Box(
                modifier =
                        Modifier.size(width = 30.dp, height = 26.dp)
                                .background(fill, MaterialTheme.shapes.extraSmall)
                                .border(1.dp, edge, MaterialTheme.shapes.extraSmall)
                                .semantics { contentDescription = cd }
                                .clickable(onClick = onClick),
                contentAlignment = Alignment.Center,
        ) {
            Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = ink)
        }
    }
}

@Composable
private fun SelectionBar(
        count: Int,
        allPinned: Boolean,
        modifier: Modifier,
        onCopy: () -> Unit,
        onTogglePin: () -> Unit,
        onExport: () -> Unit,
        onDelete: () -> Unit,
        onClose: () -> Unit,
) {
    GlassCard(modifier = modifier, shape = RoundedCornerShape(22.dp), forBar = true) {
        Row(
                modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                    stringResource(Res.string.selection_count, count),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 6.dp),
            )
            RowAction(AppIcons.Copy, stringResource(Res.string.cd_copy_text), enabled = count > 0, onClick = onCopy)
            RowAction(
                    AppIcons.Pin,
                    stringResource(if (allPinned) Res.string.cd_unpin else Res.string.cd_pin),
                    active = allPinned,
                    enabled = count > 0,
                    onClick = onTogglePin,
            )
            RowAction(AppIcons.Export, stringResource(Res.string.cd_export_json), enabled = count > 0, onClick = onExport)
            RowAction(
                    AppIcons.Delete,
                    stringResource(Res.string.act_delete),
                    enabled = count > 0,
                    tinted = MaterialTheme.colorScheme.error,
                    onClick = onDelete,
            )
            RowAction(AppIcons.Close, stringResource(Res.string.cd_exit_select), onClick = onClose)
        }
    }
}

@Composable
private fun EmptyState(
        query: String,
        contentTop: Dp,
        online: Boolean,
        onNew: () -> Unit,
        banners: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(top = contentTop + 8.dp)) {
        banners()
        Box(
                modifier = Modifier.fillMaxWidth().fillMaxHeight().padding(24.dp),
                contentAlignment = Alignment.Center,
        ) {
            Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.widthIn(max = 340.dp),
            ) {
                Box(
                        modifier =
                                Modifier.size(62.dp)
                                        .background(
                                                Brush.linearGradient(
                                                        listOf(
                                                                MaterialTheme.colorScheme.primary.copy(
                                                                        alpha = 0.18f
                                                                ),
                                                                MaterialTheme.colorScheme.secondary.copy(
                                                                        alpha = 0.10f
                                                                ),
                                                        )
                                                ),
                                                MaterialTheme.shapes.extraLarge,
                                        )
                                        .border(1.dp, glassBorder(), MaterialTheme.shapes.extraLarge),
                        contentAlignment = Alignment.Center,
                ) {
                    Icon(
                            if (query.isBlank()) AppIcons.Clipboard else AppIcons.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp),
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                        if (query.isBlank()) {
                            stringResource(Res.string.empty_state_title)
                        } else {
                            stringResource(Res.string.empty_no_match, query)
                        },
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                        if (query.isBlank()) {
                            stringResource(Res.string.empty_state_hint)
                        } else {
                            stringResource(Res.string.empty_no_match_hint)
                        },
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (online && query.isBlank()) {
                    Spacer(Modifier.height(20.dp))
                    Button(
                            onClick = onNew,
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 11.dp),
                    ) {
                        Icon(AppIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(7.dp))
                        Text(stringResource(Res.string.new_entry), fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}
