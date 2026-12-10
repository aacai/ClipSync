package zhiqiu.app.cs.ui

import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import zhiqiu.app.cs.core.APP_VERSION
import zhiqiu.app.cs.core.AppSettings
import zhiqiu.app.cs.core.ClipSyncEngine
import zhiqiu.app.cs.core.hasCause
import zhiqiu.app.cs.core.userFacingDetail
import zhiqiu.app.cs.core.DefaultMqttLinks
import zhiqiu.app.cs.core.DefaultReleaseSource
import zhiqiu.app.cs.core.DevicePresence
import zhiqiu.app.cs.core.FileIssue
import zhiqiu.app.cs.core.GithubReleases
import zhiqiu.app.cs.core.LanPeer
import zhiqiu.app.cs.core.SharedRoot
import zhiqiu.app.cs.core.cleanupTempFiles
import zhiqiu.app.cs.core.MqttLinkFactory
import zhiqiu.app.cs.core.ReleaseSource
import zhiqiu.app.cs.core.RecordMode
import zhiqiu.app.cs.core.ScreenshotHotkey
import zhiqiu.app.cs.core.UpdateState
import zhiqiu.app.cs.core.assetFor
import zhiqiu.app.cs.core.browserDownloadUrl
import zhiqiu.app.cs.core.isBehind
import zhiqiu.app.cs.core.platformArch
import zhiqiu.app.cs.core.platformSupportsResidentSync
import zhiqiu.app.cs.core.platformSupportsSelfUpdate
import zhiqiu.app.cs.core.sha256Hex
import zhiqiu.app.cs.files.ClipItem
import zhiqiu.app.cs.files.ClipRepository
import zhiqiu.app.cs.files.FileClip
import zhiqiu.app.cs.files.FileLimits
import zhiqiu.app.cs.files.FileRejectReason
import zhiqiu.app.cs.files.MoveInfo
import zhiqiu.app.cs.files.TextOp
import zhiqiu.app.cs.files.applyTextOp
import zhiqiu.app.cs.files.extForMime
import zhiqiu.app.cs.files.isImage
import zhiqiu.app.cs.files.sanitizeFileName
import zhiqiu.app.cs.translate.MAX_TRANSLATE_CHARS
import zhiqiu.app.cs.translate.TranslateClient
import zhiqiu.app.cs.translate.TranslateFailure
import zhiqiu.app.cs.translate.TranslateTarget
import zhiqiu.app.cs.translate.TranslationException
import zhiqiu.app.cs.translate.createTranslateClient
import kotlin.time.Clock

/** 一条刚录完、可以预览的录像。 */
class RecordPreview(
    val path: String,
    val name: String,
    /** 已经进了列表的那条记录的 id；没进列表就是 null。 */
    val clipId: String?,
)

private data class LanConfigInput(
    val share: Boolean,
    val roots: List<SharedRoot>,
    val only: Boolean,
    val port: Int,
)

class AppModel internal constructor(
    private val scope: CoroutineScope,
    private val platform: PlatformUi,
    private val settings: AppSettings,
    private val links: MqttLinkFactory,
    private val releases: ReleaseSource = DefaultReleaseSource,
) {
    constructor(scope: CoroutineScope, platform: PlatformUi, settings: AppSettings) :
            this(scope, platform, settings, DefaultMqttLinks)

    private val engine = ClipSyncEngine(scope, links, lanEnabled = true)
    private val repository = ClipRepository(platform.store)

    internal val status: StateFlow<ClipSyncEngine.Status> = engine.status
    val devices: StateFlow<List<DevicePresence>> = engine.devices
    val lanPeers: StateFlow<List<LanPeer>> = engine.lanPeers
    val keyMismatch: StateFlow<List<String>> = engine.keyMismatch
    internal val transfer: StateFlow<ClipSyncEngine.TransferProgress?> = engine.transfer
    val undoDepth: StateFlow<Int> = repository.undoDepth

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _regex = MutableStateFlow(false)
    val regex: StateFlow<Boolean> = _regex.asStateFlow()

    private val _caseSensitive = MutableStateFlow(false)
    val caseSensitive: StateFlow<Boolean> = _caseSensitive.asStateFlow()

    private val _invalidQuery = MutableStateFlow(false)
    val invalidQuery: StateFlow<Boolean> = _invalidQuery.asStateFlow()

    private val _roomCode = MutableStateFlow(settings.lastRoomCode() ?: randomRoomCode())
    val roomCode: StateFlow<String> = _roomCode.asStateFlow()

    private val _password = MutableStateFlow(settings.lastRoomPassword())
    val password: StateFlow<String> = _password.asStateFlow()

    private val _connecting = MutableStateFlow(false)
    val connecting: StateFlow<Boolean> = _connecting.asStateFlow()

    private val _joinedRoom = MutableStateFlow<String?>(null)
    val joinedRoom: StateFlow<String?> = _joinedRoom.asStateFlow()

    /** 想待的房间：第一次没连上不等于不想要它，引擎在后台续上后照样算进房。 */
    private var wantedRoom: String? = null

    private val _failure = MutableStateFlow<Feedback?>(null)
    val failure: StateFlow<Feedback?> = _failure.asStateFlow()

    private val _info = MutableStateFlow<Feedback?>(null)
    val info: StateFlow<Feedback?> = _info.asStateFlow()

    val supportsClipboardAutoSync: Boolean = platform.clipboard.supportsAutoSync
    val hasSavedRoom: Boolean = settings.hasRoomSession()
    val supportsFilePicker: Boolean get() = platform.picker.isAvailable
    val supportsLocalFiles: Boolean = platform.opener.isAvailable
    val supportsClipboardFiles: Boolean = platform.clipboard.canWriteFiles
    val supportsClipboardImage: Boolean = platform.clipboard.canWriteImage
    val supportsClipboardImageRead: Boolean = platform.clipboard.canReadImages
    val supportsClipboardFilesRead: Boolean = platform.clipboard.canReadFiles
    val supportsSaveToDownloads: Boolean = platform.downloads.isAvailable
    val supportsResidentSync: Boolean = platformSupportsResidentSync
    val supportsLaunchAtLogin: Boolean = platform.autostart.isAvailable
    val supportsDirectoryPicker: Boolean get() = platform.picker.supportsDirectoryPicker

    val lanShare: StateFlow<Boolean> = settings.lanShare
    val lanOnly: StateFlow<Boolean> = settings.lanOnly
    val lanRoots: StateFlow<List<SharedRoot>> = settings.lanRoots
    val localFileBrowseUrl: String? get() = engine.localFilesUrl

    /** 截屏要同时有整屏抓取和全局快捷键：少了后者就只能在自己窗口里点，那不是截屏功能。 */
    val supportsScreenshot: Boolean
        get() = platform.capture.isAvailable && platform.hotkeys.isAvailable

    val screenshotHotkey: StateFlow<String> = settings.screenshotHotkey

    val backgroundPath: StateFlow<String> = settings.backgroundPath
    val backgroundDim: StateFlow<Float> = settings.backgroundDim
    val glassFrost: StateFlow<Float> = settings.glassFrost
    val supportsBackground: Boolean get() = platform.picker.isAvailable

    /** 能截屏并且本机装了录屏组件时才露出录屏设置。 */
    val supportsRecording: Boolean
        get() = supportsScreenshot && recordingAvailable

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    /** 按下停止到录像真正写完之间还在收尾，这段时间界面得说「正在保存」。 */
    private val _recordSaving = MutableStateFlow(false)
    val recordSaving: StateFlow<Boolean> = _recordSaving.asStateFlow()

    private val _recordElapsed = MutableStateFlow(0)
    val recordElapsed: StateFlow<Int> = _recordElapsed.asStateFlow()

    /** 录完自动弹出的预览窗口；null 表示没开。 */
    private val _recordPreview = MutableStateFlow<RecordPreview?>(null)
    val recordPreview: StateFlow<RecordPreview?> = _recordPreview.asStateFlow()

    private var recordPhase = RecordPhase.Idle
    private var recordJob: Job? = null
    private var recordPath: String? = null

    /** 开录和收尾都要等原生组件回话，这期间再按快捷键不能当成「再来一次」。 */
    private enum class RecordPhase {
        Idle,
        Preparing,
        Recording,
        Stopping,
    }

    /** 有指针悬浮的平台上行内快捷操作默认收起（hover 才展开），触摸设备常驻显示。 */
    val hoverRevealsActions: Boolean = platform.hoverRevealsActions
    val deviceName: StateFlow<String> =
        settings.nickname.map { it.ifBlank { platform.deviceName } }
            .stateIn(scope, SharingStarted.Eagerly, platform.deviceName)

    private fun senderName(): String = settings.nickname.value.ifBlank { platform.deviceName }

    val deviceOs: String = platform.deviceOs

    /** 本机设备号，房间里每个条目都带着它；关于面板用来核对是哪台机器。 */
    val deviceId: String = platform.installId

    val appVersion: String = APP_VERSION
    val supportsUpdate: Boolean = platformSupportsSelfUpdate && platform.downloads.isAvailable

    private val _update = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val update: StateFlow<UpdateState> = _update.asStateFlow()

    /** 这条更新能不能丢给浏览器下：有包给直链，没包给发布页，其余状态没东西可跳。 */
    val updateBrowseUrl: String get() = browserDownloadUrl(_update.value, GithubReleases.RELEASES_PAGE)

    fun setNickname(name: String) {
        settings.setNickname(name)
        scope.launch { engine.renameDevice(senderName()) }
    }

    val residentSync: StateFlow<Boolean> = settings.residentSync

    val localCount: StateFlow<Int> = repository.items.map { it.size }.stateIn(scope, SharingStarted.Eagerly, 0)

    val items: StateFlow<List<ClipItem>> =
        combine(repository.items, combine(_query, _regex, _caseSensitive) { q, r, c -> Triple(q, r, c) }) { list, (q, r, c) ->
            repository.search(q, r, c, list)
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val moveInfos: StateFlow<Map<String, MoveInfo>> =
        repository.items.map { repository.moveInfos() }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private var monitorJob: Job? = null
    private val translator: TranslateClient by lazy { createTranslateClient() }
    private var connectJob: Job? = null
    private var receiveJob: Job? = null
    private var pendingReceived: Pair<String, String>? = null
    private val outbound = EchoLog()
    private var lastOwnWrite: String? = null
    private var lastCaptured: String? = null
    private var lastImageHash: String? = null
    private var lastFilesSignature: String? = null
    private var lastOwnImageWrite: String? = null

    init {
        // 包被挪了地方、登录项被人手删掉，下一次启动顺手补回来
        if (supportsLaunchAtLogin && settings.launchAtLogin.value) {
            scope.launch { applyAutostart(true) }
        }
        scope.launch {
            engine.status.collect { if (it is ClipSyncEngine.Status.Online) onRoomLanded() }
        }
        scope.launch {
            lanPeers.collect { if (it.isNotEmpty()) onRoomLanded() }
        }
        scope.launch {
            engine.fileIssues.collect { _failure.value = Feedback.FileProblem(it) }
        }
        scope.launch {
            repository.load()
            restoreSavedRoom()
            settings.deleteExpired
                    .combine(settings.retentionDays) { enabled, days -> enabled to days }
                    .collect { (enabled, days) -> if (enabled) pruneExpired(days) }
        }
        scope.launch {
            settings.watchClipboard.collect { watching ->
                if (watching) startClipboardWatch() else stopClipboardWatch()
            }
        }
        scope.launch {
            settings.lanFirst.collect { engine.lanFirst = it }
        }
        scope.launch {
            combine(
                        settings.lanShare,
                        settings.lanRoots,
                        settings.lanOnly,
                        settings.lanPort,
                    ) { share, roots, only, port ->
                        LanConfigInput(share, roots, only, port)
                    }
                    .collect { config ->
                        engine.updateLanConfig(
                                config.share,
                                config.roots,
                                engine.lanToken,
                                config.only,
                                config.port,
                        )
                    }
        }
        scope.launch {
            withContext(Dispatchers.Default) { cleanupTempFiles(24 * 60 * 60 * 1000L) }
        }
        // 截屏快捷键得排在别的 app 前面，只能装成全局热键；装不上的平台整组设置都是空的
        if (supportsScreenshot) {
            platform.hotkeys.start(::takeScreenshot)
            if (!registerHotkey(settings.screenshotHotkey.value)) {
                _failure.value = Feedback.HotkeyFailed(settings.screenshotHotkey.value)
            }
            if (supportsRecording) {
                platform.hotkeys.startRecording(::onRecordHotkey)
                if (!registerRecordHotkey(settings.recordHotkey.value)) {
                    _failure.value = Feedback.HotkeyFailed(settings.recordHotkey.value)
                }
            }
        }
        platform.aboutMenu.observe(::requestAbout)
    }

    /** 剪贴板监听跟着 App 走，不跟着房间走：没共享也要留下记录，桌面端打开就是记录器。
     *  启动瞬间的内容只当基线，不记成新条目。有事件源的平台不轮询。 */
    private fun startClipboardWatch() {
        if (!platform.clipboard.supportsAutoSync || monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            lastCaptured = runCatching { platform.clipboard.read() }.getOrNull()
            lastImageHash = runCatching { platform.clipboard.readImage()?.bytes?.let { sha256Hex(it) } }.getOrNull()
            if (platform.clipboard.canReadFiles) {
                lastFilesSignature =
                        runCatching { fileSignature(platform.clipboard.readFiles()) }.getOrNull()
            }
            val events = platform.clipboard.changeEvents
            // 单次采集抛出来的东西必须吃掉：这里没人会重启监听，逃出去只会顺着 UI 线程变成系统级报错弹窗。
            if (events != null) {
                events.collect { runCatching { onClipboardChanged() } }
            } else {
                while (isActive) {
                    delay(platform.clipboard.pollIntervalMs())
                    runCatching { onClipboardChanged() }
                }
            }
        }
    }

    /** 关掉开关就连监听都不留：轮询是常驻进程唯一的定期唤醒，留着它等于没关。 */
    private fun stopClipboardWatch() {
        monitorJob?.cancel()
        monitorJob = null
    }

    private fun canSyncClip(): Boolean =
            status.value is ClipSyncEngine.Status.Online ||
                    (_joinedRoom.value != null && lanPeers.value.isNotEmpty())

    private suspend fun onClipboardChanged() {
        if (captureFiles()) return
        val text = runCatching { platform.clipboard.read() }.getOrNull()
        if (text == null) {
            captureImage()
            return
        }
        if (text.isBlank()) return
        if (isEcho(text) || text == lastCaptured) return
        lastCaptured = text
        if (canSyncClip()) {
            runCatching { engine.publishText(text) }
                .onSuccess { outbound.remember(text) }
                .onFailure { _failure.value = Feedback.SendFailed(it.userFacingDetail().orEmpty()) }
        } else {
            recordLocal(text)
        }
    }

    /** 这份内容是这台设备刚发出去的，或者刚替它写进剪贴板的：再写一次只会盖掉用户新的复制。 */
    private fun isEcho(text: String): Boolean = outbound.isEcho(text) || text == lastOwnWrite

    /** 复制的文件：一份内容算一批，每个文件留一条。返回 true 表示这批剪贴板归文件管，别再当图片抓。 */
    private suspend fun captureFiles(): Boolean {
        if (!platform.clipboard.canReadFiles) return false
        val sources = runCatching { platform.clipboard.readFiles() }.getOrDefault(emptyList())
        if (sources.isEmpty()) return false
        if (!settings.watchFiles.value) return false
        val signature = fileSignature(sources)
        if (signature == lastFilesSignature) return true
        lastFilesSignature = signature
        val online = canSyncClip()
        sources.forEach { source ->
            if (source.sizeHint <= 0L || source.sizeHint > FileLimits.MAX_FILE_BYTES) return@forEach
            val bytes = runCatching { source.open() }.getOrNull() ?: return@forEach
            if (bytes.isEmpty() || bytes.size.toLong() > FileLimits.MAX_FILE_BYTES) return@forEach
            val name = sanitizeFileName(source.name)
            if (online) {
                val item = runCatching { engine.publishFile(name, source.mime, bytes) }.getOrNull()
                if (item != null) cacheLocally(item.id, name, bytes)
            } else {
                recordLocalFile(name, source.mime, bytes, runCatching { sha256Hex(bytes) }.getOrDefault(""))
            }
        }
        return true
    }

    private fun fileSignature(sources: List<PickedSource>): String =
            sources.joinToString("|") { "${it.name}:${it.sizeHint}" }

    /** 截图、复制的图片：内容换了才算新条目，同一张图被轮询读多少次都只记一条。 */
    private suspend fun captureImage() {
        if (!platform.clipboard.canReadImages || !settings.watchImages.value) return
        val image = runCatching { platform.clipboard.readImage() }.getOrNull() ?: return
        if (image.bytes.isEmpty() || image.bytes.size.toLong() > FileLimits.MAX_FILE_BYTES) return
        val hash = sha256Hex(image.bytes)
        if (hash == lastImageHash || hash == lastOwnImageWrite) return
        lastImageHash = hash
        val name = sanitizeFileName(image.name.ifBlank { "image-${hash.take(8)}.${extForMime(image.mime)}" })
        if (canSyncClip()) {
            val item = runCatching { engine.publishFile(name, image.mime, image.bytes) }.getOrNull()
            if (item != null) cacheLocally(item.id, name, image.bytes)
        } else {
            recordLocalFile(name, image.mime, image.bytes, hash)
        }
    }

    /** 快捷键按下去那一整条链路：框选 → 进剪贴板 → 记一条并发给同屋。 */
    fun takeScreenshot() {
        scope.launch {
            // 有遮罩层的平台先让用户圈一块；没有的平台（手机、浏览器）才整屏直存。
            val captured = runCatching {
                if (platform.overlay.isAvailable) platform.overlay.crop() else platform.capture.capture()
            }
            if (captured.isFailure) {
                val cause = captured.exceptionOrNull()
                _failure.value =
                    when {
                        cause != null && cause.hasCause<ScreenCapturePermissionMissing>() -> {
                            platform.capture.openSettings()
                            Feedback.ScreenshotPermission
                        }
                        else -> Feedback.ScreenshotFailed(cause?.userFacingDetail().orEmpty())
                    }
                return@launch
            }
            // 用户在遮罩层上按了取消：这不是失败，什么都不记、什么都不提示。
            val png = captured.getOrNull() ?: return@launch
            if (png.isEmpty()) {
                _failure.value = Feedback.ScreenshotEmpty
                return@launch
            }
            if (png.size.toLong() > FileLimits.MAX_FILE_BYTES) {
                _failure.value = Feedback.ScreenshotTooLarge(FileLimits.maxMb)
                return@launch
            }
            val hash = sha256Hex(png)
            // 自己写进剪贴板的这张必须先登记，否则监听器下一轮会把它当新复制的再记一遍
            lastOwnImageWrite = hash
            val written = runCatching { platform.clipboard.writeImage(png, SCREENSHOT_MIME) }
            val writeError = written.exceptionOrNull()
            if (writeError != null) {
                lastOwnImageWrite = null
                _failure.value = writeBlocked(writeError)
                return@launch
            }
            recordScreenshot(png, hash)
            _info.value = Feedback.ScreenshotTaken
        }
    }

    private suspend fun recordScreenshot(png: ByteArray, hash: String) {
        val name = "screenshot-${hash.take(8)}.${extForMime(SCREENSHOT_MIME)}"
        if (canSyncClip()) {
            val item = runCatching { engine.publishFile(name, SCREENSHOT_MIME, png) }.getOrNull()
            if (item != null) cacheLocally(item.id, name, png)
        } else {
            recordLocalFile(name, SCREENSHOT_MIME, png, hash)
        }
    }

    private fun registerHotkey(spec: String): Boolean {
        val hotkey = ScreenshotHotkey.parse(spec) ?: return false
        return platform.hotkeys.update(hotkey)
    }

    /** 换键：注册成功才写盘，否则旧键继续有效，界面按返回值如实报错。 */
    fun setScreenshotHotkey(spec: String): Boolean {
        if (!registerHotkey(spec)) return false
        settings.setScreenshotHotkey(spec)
        _info.value = Feedback.HotkeySaved(spec)
        return true
    }

    fun setRecordHotkey(spec: String): Boolean {
        if (!registerRecordHotkey(spec)) return false
        settings.setRecordHotkey(spec)
        _info.value = Feedback.RecordHotkeySaved(spec)
        return true
    }

    private fun registerRecordHotkey(spec: String): Boolean {
        val hotkey = ScreenshotHotkey.parse(spec) ?: return false
        return platform.hotkeys.updateRecording(hotkey)
    }

    fun onRecordHotkey() {
        when (recordPhase) {
            RecordPhase.Idle -> scope.launch { beginRecording() }
            RecordPhase.Recording -> scope.launch { finishRecording() }
            RecordPhase.Preparing,
            RecordPhase.Stopping,
            -> _info.value = Feedback.RecordingBusy
        }
    }

    /** 停止条上的按钮：收尾没跑完之前重复点无效。 */
    fun stopRecording() {
        if (recordPhase != RecordPhase.Recording) return
        scope.launch { finishRecording() }
    }

    private suspend fun beginRecording() {
        if (recordPhase != RecordPhase.Idle || recordingActive()) return
        val pick =
                if (settings.recordMode.value == RecordMode.Region) {
                    if (!platform.overlay.isAvailable) return
                    // 框选遮罩自己会先把主窗口藏起来；确认后一直藏着，录完再还回去。
                    try {
                        platform.overlay.selectRegion() ?: return
                    } catch (e: ScreenCapturePermissionMissing) {
                        platform.capture.openSettings()
                        _failure.value = Feedback.ScreenshotPermission
                        return
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        _failure.value = Feedback.ScreenshotFailed(e.userFacingDetail().orEmpty())
                        return
                    }
                } else {
                    // 整屏录制没有遮罩层，开录前先把主窗口收起来，别把 ClipSync 录进第一帧。
                    platform.window.hideForRecording()
                    null
                }
        // 工具条上选的这一次优先；整屏录制没有工具条，就用设置页里的值。
        val fps = pick?.quality?.fps ?: settings.recordFps.value
        val longEdge = pick?.quality?.longEdge ?: settings.recordLongEdge.value
        val mic = recordingAudioAvailable && (pick?.mic ?: settings.recordMic.value)
        val systemAudio = recordingAudioAvailable && (pick?.systemAudio ?: settings.recordSystemAudio.value)
        val micDevice = pick?.micDevice ?: settings.recordMicDevice.value
        if (pick != null) {
            // 工具条选过的值回写设置，下次打开还是这一套。
            settings.setRecordLongEdge(pick.quality.longEdge)
            settings.setRecordFps(pick.quality.fps)
            settings.setRecordMic(pick.mic)
            settings.setRecordSystemAudio(pick.systemAudio)
            settings.setRecordMicDevice(pick.micDevice)
        }
        val path = recordingFile(newId())
        if (path.isEmpty()) {
            platform.window.restoreAfterRecording()
            return
        }
        recordPhase = RecordPhase.Preparing
        try {
            val error =
                    try {
                        withContext(Dispatchers.Default) {
                            recordingStart(
                                    pick?.region,
                                    mic,
                                    systemAudio,
                                    fps,
                                    longEdge,
                                    micDevice,
                                    path,
                            )
                        }
                    } catch (e: Throwable) {
                        platform.window.restoreAfterRecording()
                        throw e
                    }
            if (error != null) {
                platform.window.restoreAfterRecording()
                _failure.value = Feedback.RecordingFailed(error)
                return
            }
            recordPath = path
            recordPhase = RecordPhase.Recording
            _recording.value = true
            _recordElapsed.value = 0
            _info.value = Feedback.RecordStarted(settings.recordHotkey.value)
            val started = kotlin.time.TimeSource.Monotonic.markNow()
            recordJob?.cancel()
            recordJob =
                    scope.launch {
                        while (isActive && recordPhase == RecordPhase.Recording) {
                            delay(200)
                            val secs = started.elapsedNow().inWholeSeconds.toInt()
                            _recordElapsed.value = secs
                            if (secs >= RECORD_LIMIT_SEC) {
                                // 收尾不能跑在自己的 ticker 里：finishRecording 会 cancel 掉这条协程，
                                // 录像就永远停在「正在保存」之前。
                                recordJob = null
                                _info.value = Feedback.RecordingAutoStopped
                                scope.launch { finishRecording() }
                                break
                            }
                        }
                    }
        } finally {
            if (recordPhase == RecordPhase.Preparing) recordPhase = RecordPhase.Idle
        }
    }

    private suspend fun finishRecording() {
        if (recordPhase != RecordPhase.Recording) return
        recordPhase = RecordPhase.Stopping
        _recordSaving.value = true
        recordJob?.cancel()
        recordJob = null
        val path = recordPath
        recordPath = null
        // 停止要等原生回调写完 moov，读文件也在同一条线程：主线程一挡，「正在保存」就画不出来。
        val (error, bytes) =
                withContext(Dispatchers.Default) {
                    val stopError = recordingStop()
                    stopError to path?.let { readAllBytes(it) }
                }
        _recordSaving.value = false
        _recording.value = false
        recordPhase = RecordPhase.Idle
        // 录制已经停了，主窗口按开录前的样子还回去：原本在托盘里就继续藏着。
        platform.window.restoreAfterRecording()
        if (path == null || bytes == null || bytes.isEmpty()) {
            _failure.value =
                    when {
                        !error.isNullOrBlank() -> Feedback.RecordingFailed(error)
                        else -> Feedback.RecordingEmpty
                    }
            return
        }
        // 没收尾的 mp4 没有 moov，播放器打不开；宁可丢掉也不能当成功写进列表。
        if (!recordingFinished(bytes)) {
            _failure.value =
                    if (error.isNullOrBlank()) Feedback.RecordingTruncated
                    else Feedback.RecordingFailed(error)
            return
        }
        val name = path.substringAfterLast('/').ifBlank { "recording.mp4" }
        val previous = lastFilesSignature
        lastFilesSignature = "$name:${bytes.size}"
        runCatching { platform.clipboard.writeFiles(listOf(path)) }
            .onSuccess { rememberWrittenFiles() }
            .onFailure { lastFilesSignature = previous }
        val hash = sha256Hex(bytes)
        var clipId: String? = null
        if (bytes.size.toLong() > FileLimits.MAX_FILE_BYTES) {
            clipId = recordLocalFile(name, "video/mp4", bytes, hash)
            _info.value = Feedback.RecordingLocalOnly(FileLimits.maxMb)
        } else if (canSyncClip()) {
            val item = runCatching { engine.publishFile(name, "video/mp4", bytes) }.getOrNull()
            if (item != null) {
                cacheLocally(item.id, name, bytes)
                clipId = item.id
            } else {
                clipId = recordLocalFile(name, "video/mp4", bytes, hash)
            }
            _info.value = if (item != null) Feedback.RecordingSaved else Feedback.RecordingLocal
        } else {
            clipId = recordLocalFile(name, "video/mp4", bytes, hash)
            _info.value = Feedback.RecordingLocal
        }
        // 保存收尾之后才开预览：这时候文件已经有 moov，播放器打得开。
        _recordPreview.value = RecordPreview(path, name, clipId)
    }

    private suspend fun recordLocalFile(name: String, mime: String, bytes: ByteArray, hash: String): String {
        val now = Clock.System.now().toEpochMilliseconds()
        val id = newId()
        val path = platform.store.writeCache(id, name, bytes)
        repository.add(
                ClipItem(
                        id = id,
                        kind = ClipRepository.KIND_FILE,
                        ts = now,
                        senderId = platform.installId,
                        senderName = senderName(),
                        text = name,
                        file =
                                FileClip(
                                        id = id,
                                        name = name,
                                        mime = mime,
                                        size = bytes.size.toLong(),
                                        sha256 = hash,
                                        link = "",
                                        expiresAt = 0L,
                                        ts = now,
                                        senderId = platform.installId,
                                        senderName = senderName(),
                                        cached = path != null,
                                        localPath = path,
                                ),
                ),
        )
        return id
    }

    /** 预览窗口右上角的叉：只关窗，文件还在。 */
    fun dismissRecordPreview() {
        _recordPreview.value = null
    }

    /** 预览窗口的「分享」：把录像文件重新放进剪贴板。 */
    fun shareRecordPreview() {
        val preview = _recordPreview.value ?: return
        scope.launch {
            val file = repository.items.value.firstOrNull { it.file?.localPath == preview.path }?.file
            val previous = lastFilesSignature
            if (file != null) lastFilesSignature = fileSignature(file)
            val copied = runCatching {
                platform.clipboard.writeFiles(listOf(preview.path))
                rememberWrittenFiles()
            }.isSuccess
            if (!copied) lastFilesSignature = previous
            _info.value = if (copied) Feedback.RecordingCopied else Feedback.RecordingCopyFailed
        }
    }

    /** 预览窗口的「下载」：另存到用户选的目录。 */
    fun downloadRecordPreview() {
        val preview = _recordPreview.value ?: return
        if (!platform.downloads.isAvailable) return
        scope.launch {
            val bytes = withContext(Dispatchers.Default) { readAllBytes(preview.path) } ?: return@launch
            val saved = runCatching { platform.downloads.save(preview.name, bytes) }.getOrNull()
            _info.value =
                if (saved != null) Feedback.RecordingDownloaded(saved)
                else Feedback.RecordingDownloadFailed
        }
    }

    /** 预览窗口的「删除」：删本地录像和这次列表记录，已经同步出去的副本不动。 */
    fun deleteRecordPreview() {
        val preview = _recordPreview.value ?: return
        _recordPreview.value = null
        scope.launch {
            withContext(Dispatchers.Default) { deleteRecording(preview.path) }
            preview.clipId?.let { repository.remove(it) }
        }
    }

    /** 发出去的那张图本机也留一份字节，回头点「作为图片复制」不用再从链接下载。 */
    private suspend fun cacheLocally(id: String, name: String, bytes: ByteArray) {
        val path = platform.store.writeCache(id, name, bytes) ?: return
        repository.markCached(id, path)
    }

    /** 手动清理临时文件：LAN 中转与拖出的残留，按保留天数删。 */
    fun cleanupTemp() {
        scope.launch {
            val count = withContext(Dispatchers.Default) {
                cleanupTempFiles(settings.retentionDays.value * MILLIS_PER_DAY)
            }
            if (count > 0) _info.value = Feedback.Pruned(count)
        }
    }

    /** 过期清理：置顶的条目是用户点名要留的，天数到了也不动。 */
    private suspend fun pruneExpired(days: Int) {
        val cutoff = Clock.System.now().toEpochMilliseconds() - days * MILLIS_PER_DAY
        val count = repository.removeExpired(cutoff)
        if (count > 0) _info.value = Feedback.Pruned(count)
    }

    private suspend fun recordLocal(text: String) {
        repository.add(
                ClipItem(
                        id = newId(),
                        kind = ClipRepository.KIND_TEXT,
                        ts = Clock.System.now().toEpochMilliseconds(),
                        senderId = platform.installId,
                        senderName = senderName(),
                        text = text,
                ),
        )
    }

    /** 重开就回到上次的房间：房间码 + 派生密钥都在，就不该让用户重新拼一遍。 */
    private fun restoreSavedRoom() {
        if (!settings.rememberRoom.value) return
        if (_joinedRoom.value != null || status.value is ClipSyncEngine.Status.Online) return
        val (code, key) = settings.roomSession() ?: return
        _roomCode.value = code
        connectWith(code, key)
    }

    fun updateQuery(value: String) {
        _query.value = value
        validateQuery()
    }

    fun updateRoomCode(value: String) {
        _roomCode.value = value.uppercase().filter { it.isLetterOrDigit() || it in "-_" }.take(MAX_ROOM_CODE)
    }

    fun updatePassword(value: String) {
        _password.value = value
    }

    fun regenerateRoomCode() {
        _roomCode.value = randomRoomCode()
    }

    fun connect() {
        val room = _roomCode.value.trim()
        if (room.isEmpty()) {
            _failure.value = Feedback.RoomCodeRequired
            return
        }
        if (_connecting.value) return
        if (status.value is ClipSyncEngine.Status.Online && wantedRoom == room) return
        connectWith(room, savedKeyFor(room))
    }

    /** 各端「刚回到前台」的入口：房间还想待着，就别让退避把这段时间耗完。 */
    fun retryNow() {
        engine.retryNow()
    }

    /** 密码留空但存过这间房的密钥就直接用回去：不然会静默换一把钥匙、进错房间还以为连上了。 */
    private fun savedKeyFor(room: String): ByteArray? =
        if (_password.value.isNotEmpty()) null
        else settings.roomSession()?.takeIf { it.first == room }?.second

    private fun connectWith(room: String, savedKey: ByteArray?) {
        connectJob?.cancel()
        // 换房间：旧那间的记账先清掉，engine.start() 自己会把旧链路停掉
        if (_joinedRoom.value != null && _joinedRoom.value != room) leaveRoom()
        wantedRoom = room
        connectJob =
                scope.launch {
                    _connecting.value = true
                    _failure.value = null
                    val error = tryConnect(room, savedKey)
                    _connecting.value = false
                    // 连上了由状态收集器记账：引擎后台续上同一条路径，界面不该分两种说法
                    if (error != null) {
                        // 这一次没连上不代表完：引擎在后台按退避继续试，界面只如实报离线
                        _failure.value = Feedback.ConnectFailed(error)
                    }
                }
    }

    /** 人在房间里了——不管是自己连上的还是退避后引擎续上的，都记一次房、把收来的内容接回剪贴板。 */
    private fun onRoomLanded() {
        val room = wantedRoom ?: return
        if (_joinedRoom.value == room) return
        _joinedRoom.value = room
        if (_failure.value is Feedback.ConnectFailed) _failure.value = null
        persistRoomSession()
        startSync()
    }

    private suspend fun tryConnect(room: String, savedKey: ByteArray?): String? {
        // 取消不算连接失败：换房 / 退出时会 cancel 掉上一次，别弹「出了点问题」。
        return try {
            engine.start(
                    ClipSyncEngine.Config(
                            roomId = room,
                            password = _password.value,
                            roomKey = savedKey,
                            deviceId = platform.installId,
                            deviceName = senderName(),
                            deviceOs = platform.deviceOs,
                            repository = repository,
                    ),
            )
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.userFacingDetail().orEmpty()
        }
    }

    private fun persistRoomSession() {
        val room = _joinedRoom.value ?: return
        settings.rememberLastRoomCode(room)
        val key = engine.roomKeyMaterial() ?: return
        settings.saveRoomSession(room, key, _password.value)
        key.fill(0)
    }

    private val _leavePrompt = MutableStateFlow(false)
    val leavePrompt: StateFlow<Boolean> = _leavePrompt.asStateFlow()

    private val _aboutPrompt = MutableStateFlow(false)
    val aboutPrompt: StateFlow<Boolean> = _aboutPrompt.asStateFlow()

    fun requestAbout() {
        _aboutPrompt.value = true
    }

    fun dismissAbout() {
        _aboutPrompt.value = false
    }

    /** 退房会清掉保存的会话，一次误点就回不去原来那间房了，所以先问一句。 */
    fun requestLeaveRoom() {
        if (_joinedRoom.value == null && status.value !is ClipSyncEngine.Status.Online) return
        _leavePrompt.value = true
    }

    fun cancelLeaveRoom() {
        _leavePrompt.value = false
    }

    fun confirmLeaveRoom() {
        _leavePrompt.value = false
        disconnect()
    }

    private fun disconnect() {
        connectJob?.cancel()
        leaveRoom()
        scope.launch { engine.stop() }
    }

    /** 离开房间只是本机记账：链路要停，存的钥匙和常驻同步也跟着清掉。 */
    private fun leaveRoom() {
        wantedRoom = null
        _joinedRoom.value = null
        settings.forgetRoomKey()
        if (settings.residentSync.value) settings.setResidentSync(false)
    }

    fun setResidentSync(enabled: Boolean) {
        if (!supportsResidentSync) return
        if (enabled && _joinedRoom.value == null) return
        settings.setResidentSync(enabled)
    }

    val launchAtLogin: StateFlow<Boolean> = settings.launchAtLogin

    /** 登录项归系统管，写失败就把开关退回原位，不让它说假话。 */
    fun setLaunchAtLogin(enabled: Boolean) {
        if (!supportsLaunchAtLogin) return
        settings.setLaunchAtLogin(enabled)
        scope.launch {
            applyAutostart(enabled).onFailure {
                settings.setLaunchAtLogin(!enabled)
                _failure.value = Feedback.AutostartFailed
            }
        }
    }

    private suspend fun applyAutostart(enabled: Boolean): Result<Unit> = runCatching {
        withContext(Dispatchers.Default) { platform.autostart.setEnabled(enabled) }
    }

    fun sendClipboard() {
        scope.launch {
            val text = runCatching { platform.clipboard.read() }.getOrElse { e ->
                _failure.value = readBlocked(e)
                return@launch
            }
            if (text.isNullOrBlank()) {
                _info.value = Feedback.ClipboardEmpty
                return@launch
            }
            publish(text)
        }
    }

    fun sendText(text: String) {
        if (text.isNotBlank()) publish(text)
    }

    fun pickFiles() {
        platform.picker.pick { sources ->
            if (sources.isEmpty()) return@pick
            ingestPickedSources(sources)
        }
    }

    fun pickShareDir(onDone: (String?) -> Unit = {}) {
        if (!supportsDirectoryPicker) {
            onDone(null)
            return
        }
        platform.picker.pickDirectory { path ->
            if (!path.isNullOrBlank()) {
                val name = path.substringAfterLast('/').substringAfterLast('\\').ifBlank { path }
                settings.setLanRoots(settings.lanRoots.value + SharedRoot(name, path))
            }
            onDone(path)
        }
    }

    fun removeLanRoot(root: SharedRoot) {
        settings.setLanRoots(settings.lanRoots.value - root)
    }

    fun openUrl(url: String) {
        if (url.isBlank()) return
        if (!platform.browser.open(url)) _failure.value = Feedback.BrowserMissing
    }

    fun openLocalFiles() {
        if (!settings.lanShare.value) {
            _failure.value = Feedback.LanShareOff
            return
        }
        if (settings.lanRoots.value.isEmpty()) {
            _failure.value = Feedback.LanRootEmpty
            return
        }
        val url = engine.localFilesUrl
        if (url == null) {
            _failure.value = Feedback.LanServiceNotReady
            return
        }
        openUrl(url)
    }

    fun setBackgroundDim(value: Float) = settings.setBackgroundDim(value)

    fun setGlassFrost(value: Float) = settings.setGlassFrost(value)

    fun pickBackground() {
        if (!platform.picker.isAvailable) return
        platform.picker.pick { sources ->
            val image = sources.firstOrNull { isImage(it.mime) } ?: return@pick
            scope.launch { saveBackground(image) }
        }
    }

    fun clearBackground() {
        val previous = settings.backgroundPath.value
        settings.setBackgroundPath("")
        if (previous.isNotBlank()) scope.launch { repository.removeCache(previous) }
    }

    private suspend fun saveBackground(source: PickedSource) {
        val bytes = runCatching { withContext(Dispatchers.Default) { source.open() } }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            _failure.value = Feedback.BackgroundRejected
            return
        }
        val path =
            runCatching { repository.writeCache(ClipRepository.BACKGROUND_ID, source.name, bytes) }
                .getOrNull()
        if (path.isNullOrBlank()) {
            _failure.value = Feedback.BackgroundRejected
            return
        }
        val previous = settings.backgroundPath.value
        settings.setBackgroundPath(path)
        if (previous.isNotBlank() && previous != path) repository.removeCache(previous)
        _info.value = Feedback.BackgroundSaved
    }

    suspend fun backgroundBytes(): ByteArray? {
        val path = settings.backgroundPath.value
        if (path.isBlank()) return null
        return runCatching { repository.readCache(path) }.getOrNull()
    }

    /**
     * 窗口拖入文件：与点「发送文件」同一条路上传。未进房明确报错，不偷偷只存本机。
     * [paths] 为本机绝对路径或 file URI；目录不递归，只提示跳过。
     */
    fun ingestDroppedPaths(paths: List<String>) {
        val dropped = resolveDroppedPaths(paths)
        for (name in dropped.directories) {
            _failure.value = Feedback.DropSkippedDirectory(name)
        }
        if (!canSyncClip()) {
            _failure.value = Feedback.DropNeedsRoom
            return
        }
        if (dropped.files.isNotEmpty()) ingestPickedSources(dropped.files)
    }

    /** 选择器与拖入共用：逐个校验、读盘、publishFile。 */
    private fun ingestPickedSources(sources: List<PickedSource>) {
        if (sources.isEmpty()) return
        scope.launch {
            for (src in sources) {
                if (src.sizeHint > FileLimits.MAX_FILE_BYTES) {
                    _failure.value =
                            Feedback.FileProblem(
                                    FileIssue.Rejected(FileRejectReason.TooLarge, src.name),
                            )
                    continue
                }
                val bytes =
                        runCatching { withContext(Dispatchers.Default) { src.open() } }.getOrElse { e ->
                            _failure.value =
                                    Feedback.LocalFileReadFailed(src.name, e.userFacingDetail().orEmpty())
                            continue
                        }
                runCatching { engine.publishFile(src.name, src.mime, bytes) }
                        .onSuccess { item -> if (item != null) _info.value = Feedback.FileSent(src.name) }
                        .onFailure { e ->
                            _failure.value = Feedback.SendFailed(e.userFacingDetail().orEmpty())
                        }
            }
        }
    }

    fun copyToClipboard(text: String) = writeSelection(text, Feedback.Copied(CopyTarget.Text))

    /** 条目“复制”：文本进剪贴板；图片按位图进；文件按 file URL / CF_HDROP 进，否则退回下载。 */
    fun copy(item: ClipItem) {
        val file = item.file
        when {
            item.kind == ClipRepository.KIND_TEXT -> copyToClipboard(item.text)
            file != null && file.localPath != null && platform.clipboard.canWriteFiles ->
                copyFiles(listOf(file.localPath), fileSignature(file))
            file != null && platform.clipboard.canWriteImage -> copyImage(file)
            else -> Unit
        }
    }

    fun activate(item: ClipItem) {
        val file = item.file
        when {
            item.kind == ClipRepository.KIND_TEXT -> copy(item)
            file != null && isImage(file.mime) && platform.clipboard.canWriteImage -> copy(item)
            file?.localPath != null && platform.opener.isAvailable -> open(item)
            else -> download(item)
        }
    }

    private fun copyFiles(paths: List<String>, signature: String) {
        scope.launch {
            val previous = lastFilesSignature
            lastFilesSignature = signature
            runCatching { platform.clipboard.writeFiles(paths) }
                .onSuccess {
                    rememberWrittenFiles()
                    _info.value = Feedback.Copied(CopyTarget.File)
                }
                .onFailure {
                    lastFilesSignature = previous
                    _failure.value = writeBlocked(it)
                }
        }
    }

    private suspend fun rememberWrittenFiles() {
        if (platform.clipboard.canReadFiles) {
            val sources = runCatching { platform.clipboard.readFiles() }.getOrDefault(emptyList())
            if (sources.isNotEmpty()) {
                lastFilesSignature = fileSignature(sources)
                return
            }
        }
        if (platform.clipboard.canReadImages) {
            val hash = runCatching { platform.clipboard.readImage()?.bytes?.let { sha256Hex(it) } }.getOrNull()
            if (hash != null) lastOwnImageWrite = hash
        }
    }

    private fun fileSignature(file: FileClip): String = "${file.name}:${file.size}"

    /** 屋里发来的文件下完就替用户放进剪贴板，回窗口 Cmd/Ctrl+V 直接粘走。 */
    internal fun onIncomingFile(file: FileClip) {
        val path = file.localPath
        if (path == null || !settings.autoCopyIncomingFile.value || !platform.clipboard.canWriteFiles) {
            _info.value = Feedback.Downloaded(file.name)
            return
        }
        copyFiles(listOf(path), fileSignature(file))
    }

    private fun copyImage(file: FileClip) {
        scope.launch {
            val bytes = runCatching { engine.fetchFile(file) }.getOrElse { e ->
                _failure.value = Feedback.DownloadFailed(e.userFacingDetail().orEmpty())
                return@launch
            }
            if (bytes == null) {
                _failure.value = Feedback.DownloadFailed("")
                return@launch
            }
            // 同样先记账：写入挂起期间轮询会读到这张图，不先占住就会再发一遍
            lastOwnImageWrite = runCatching { sha256Hex(bytes) }.getOrNull()
            runCatching { platform.clipboard.writeImage(bytes, file.mime) }
                .onSuccess { _info.value = Feedback.Copied(CopyTarget.Image) }
                .onFailure {
                    lastOwnImageWrite = null
                    _failure.value = writeBlocked(it)
                }
        }
    }

    fun togglePin(item: ClipItem) {
        scope.launch { repository.togglePin(item.id) }
    }

    fun setPinned(items: List<ClipItem>, pinned: Boolean) {
        scope.launch {
            repository.setPinned(items.map { it.id }, pinned)
            _info.value = Feedback.PinChanged(items.size, pinned)
        }
    }

    fun editItem(item: ClipItem, text: String) {
        scope.launch {
            repository.updateText(item.id, text)
            _info.value = Feedback.Edited(1)
        }
    }

    fun setNote(item: ClipItem, note: String) {
        scope.launch {
            repository.updateNote(item.id, note)
            _info.value = Feedback.Edited(1)
        }
    }

    fun transform(item: ClipItem, op: TextOp) {
        scope.launch {
            repository.updateText(item.id, applyTextOp(item.text, op))
            _info.value = Feedback.Edited(1)
        }
    }

    fun move(item: ClipItem, delta: Int) {
        scope.launch { repository.move(item.id, delta) }
    }

    fun moveTo(item: ClipItem, target: Int) {
        scope.launch {
            val to = repository.moveTo(item.id, target) ?: return@launch
            _info.value = Feedback.Moved(to)
        }
    }

    fun moveToTop(item: ClipItem) = moveTo(item, 1)

    fun moveToBottom(item: ClipItem) = moveTo(item, Int.MAX_VALUE)

    fun duplicate(item: ClipItem) {
        scope.launch {
            val now = Clock.System.now().toEpochMilliseconds()
            if (repository.duplicate(item.id, newId(), now)) _info.value = Feedback.Duplicated(1)
        }
    }

    /** 中英互译：只负责发请求并把译文交回弹窗，失败原样抛给调用方展示。 */
    suspend fun translateText(source: String, target: TranslateTarget): String {
        if (source.isBlank()) throw TranslationException(TranslateFailure.Empty)
        if (source.length > MAX_TRANSLATE_CHARS) {
            throw TranslationException(
                    TranslateFailure.Rejected,
                    "source too long: ${source.length} > $MAX_TRANSLATE_CHARS",
            )
        }
        return translator.translate(source, target)
    }

    /** 译文另存为一条本机历史：不广播给同屋，原文保留。 */
    fun addEntry(text: String) {
        if (text.isBlank()) return
        scope.launch {
            repository.add(
                    ClipItem(
                            id = newId(),
                            kind = ClipRepository.KIND_TEXT,
                            ts = Clock.System.now().toEpochMilliseconds(),
                            senderId = platform.installId,
                            senderName = senderName(),
                            text = text,
                    ),
            )
        }
    }

    fun remove(items: List<ClipItem>) {
        if (items.isEmpty()) return
        scope.launch {
            val count = repository.removeMany(items.map { it.id })
            if (count > 0) _info.value = Feedback.Deleted(count)
        }
    }

    fun copySelection(items: List<ClipItem>) {
        if (items.isEmpty()) return
        val payload =
            items.joinToString("\n\n") {
                if (it.kind == ClipRepository.KIND_FILE) it.file?.let { f -> "[${f.name}]" } ?: it.text
                else it.text
            }
        writeSelection(payload, Feedback.Copied(CopyTarget.Text))
    }

    fun exportJson(items: List<ClipItem>) {
        if (items.isEmpty()) return
        writeSelection(ClipRepository.encode(items.sortedWith(ClipRepository.ordering)), Feedback.Exported(items.size))
    }

    private fun writeSelection(payload: String, then: Feedback) {
        scope.launch {
            lastOwnWrite = payload
            lastCaptured = payload
            runCatching { platform.clipboard.write(payload) }
                .onSuccess { _info.value = then }
                .onFailure { _failure.value = writeBlocked(it) }
        }
    }

    fun toggleRegex() {
        _regex.value = !_regex.value
        validateQuery()
    }

    fun toggleCaseSensitive() {
        _caseSensitive.value = !_caseSensitive.value
        validateQuery()
    }

    private fun validateQuery() {
        val q = _query.value.trim()
        _invalidQuery.value =
            _regex.value && q.isNotEmpty() && runCatching { Regex(q) }.isFailure
    }

    private fun newId(): String = buildString(16) {
        val rnd = CryptographyRandom.Default
        repeat(16) { append(HEX_DIGITS[rnd.nextInt(16)]) }
    }

    fun remove(item: ClipItem) {
        scope.launch { if (repository.remove(item.id)) _info.value = Feedback.Deleted(1) }
    }

    fun clearAll() {
        scope.launch {
            val count = repository.clear()
            if (count > 0) _info.value = Feedback.Deleted(count)
        }
    }

    /** 删掉最近一段时间里产生的记录；置顶条目不在清理范围内。 */
    fun deleteRecent(windowMs: Long) {
        scope.launch {
            val count = repository.removeRecent(Clock.System.now().toEpochMilliseconds() - windowMs)
            if (count > 0) _info.value = Feedback.Deleted(count)
        }
    }

    /** 这段时间里能删掉的条目数，删之前的对话框用它报个数。 */
    fun countRecent(windowMs: Long): Int =
        repository.countSince(Clock.System.now().toEpochMilliseconds() - windowMs)

    fun undoDelete() {
        scope.launch {
            val batch = repository.undo() ?: return@launch
            _info.value = Feedback.Undeleted(batch.size)
            if (batch.size == 1) batch.first().let { if (it.file != null) download(it) }
        }
    }

    /** 缩略图取的字节：只有本机留了缓存的图片才有，其余交给界面退回图标。 */
    suspend fun cachedBytes(item: ClipItem): ByteArray? =
            item.file?.localPath?.let { path -> runCatching { repository.readCache(path) }.getOrNull() }

    /**
     * 拖出到访达/桌面：已缓存文件用本机路径；文本写成随机名 .txt 临时文件。
     * 未下载的文件跳过（不偷偷拉网）。可一次多条。
     */
    fun prepareDragOutPaths(items: List<ClipItem>): List<String> {
        if (items.isEmpty()) return emptyList()
        val paths = ArrayList<String>(items.size)
        for (item in items) {
            val file = item.file
            val local = file?.localPath
            when {
                local != null -> paths.add(local)
                file != null -> Unit // 未落盘，跳过
                else -> {
                    val name = "clip-${newId().take(8)}.txt"
                    writeDragOutTemp(name, item.text.encodeToByteArray())?.let { paths.add(it) }
                }
            }
        }
        return paths
    }

    /** 存到系统下载目录：本机有缓存就用缓存，同伴的条目先取回来；文本现写成随机名字的 .txt。 */
    fun saveToDownloads(item: ClipItem) {
        val file = item.file
        scope.launch {
            val bytes =
                    if (file == null) item.text.encodeToByteArray()
                    else
                            file.localPath?.let { runCatching { repository.readCache(it) }.getOrNull() }
                                    ?: runCatching { engine.fetchFile(file) }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                _failure.value = Feedback.DownloadFailed(file?.name.orEmpty())
                return@launch
            }
            val name = file?.name?.takeIf { it.isNotBlank() } ?: "text-${newId().take(8)}.txt"
            runCatching { platform.downloads.save(name, bytes) }
                    .onSuccess { _info.value = Feedback.SavedTo(it) }
                    .onFailure { _failure.value = Feedback.DownloadFailed(it.userFacingDetail().orEmpty()) }
        }
    }

    fun checkUpdates() {
        if (_update.value is UpdateState.Checking) return
        _update.value = UpdateState.Checking
        scope.launch {
            runCatching { releases.latest() }
                    .onSuccess { release ->
                        _update.value =
                                if (isBehind(APP_VERSION, release.version)) {
                                    UpdateState.Available(release, release.assetFor(platform.deviceOs, platformArch()))
                                } else {
                                    UpdateState.UpToDate(release.version)
                                }
                    }
                    .onFailure {
                        _update.value = UpdateState.Failed(it.userFacingDetail().orEmpty())
                    }
        }
    }

    /** 安装包落到下载目录：桌面重名会让路，浏览器按它自己的下载行为走。 */
    fun downloadUpdate() {
        val asset = (_update.value as? UpdateState.Available)?.asset ?: return
        _update.value = UpdateState.Downloading(asset, 0)
        scope.launch {
            runCatching {
                val bytes = releases.download(asset) { received, _ ->
                    _update.value = UpdateState.Downloading(asset, received)
                }
                platform.downloads.save(asset.name, bytes)
            }.onSuccess { _update.value = UpdateState.Downloaded(it) }
                    .onFailure {
                        _update.value = UpdateState.Failed(it.userFacingDetail().orEmpty())
                    }
        }
    }

    /** 下载这条路走不通就交给浏览器：它带系统代理，也认断点续传。 */
    fun openUpdateInBrowser() {
        val url = updateBrowseUrl
        if (url.isBlank()) return
        if (!platform.browser.open(url)) _failure.value = Feedback.BrowserMissing
    }

    /** 只有离线攒下来、还没上过天的文件才值得补传；同伴那条本来就人人都有。 */
    fun canResend(item: ClipItem): Boolean = item.file?.link?.isBlank() == true

    /** 进房后把本机缓存里的那一份传出去：还是原来那条条目，只是终于有了链接。 */
    fun resend(item: ClipItem) {
        val file = item.file?.takeIf { it.link.isBlank() } ?: return
        scope.launch {
            val bytes = file.localPath?.let { runCatching { repository.readCache(it) }.getOrNull() }
            if (bytes == null || bytes.isEmpty()) {
                _failure.value = Feedback.SendFailed(file.name)
                return@launch
            }
            runCatching { engine.resend(file, bytes) }
                    .onSuccess { if (it) _info.value = Feedback.FileSent(file.name) }
                    .onFailure { _failure.value = Feedback.SendFailed(it.userFacingDetail().orEmpty()) }
        }
    }

    fun open(item: ClipItem) {
        val file = item.file ?: return
        if (file.localPath != null) {
            platform.opener.open(file.localPath)
            return
        }
        download(item) {
            val refreshed = repository.items.value.firstOrNull { it.id == item.id }?.file
            if (refreshed?.localPath != null) platform.opener.open(refreshed.localPath)
        }
    }

    fun download(item: ClipItem, then: (() -> Unit)? = null) {
        val file = item.file ?: return
        scope.launch {
            runCatching { engine.fetchFile(file) }
                .onSuccess { bytes ->
                    if (bytes != null) {
                        _info.value = Feedback.Downloaded(file.name)
                        then?.invoke()
                    }
                }
                .onFailure { e ->
                    _failure.value = Feedback.DownloadFailed(e.userFacingDetail().orEmpty())
                }
        }
    }

    fun dismissFailure() {
        _failure.value = null
    }

    fun dismissInfo() {
        _info.value = null
    }

    fun clearFeedback(feedback: Feedback) {
        if (_failure.value == feedback) _failure.value = null
        if (_info.value == feedback) _info.value = null
    }

    private fun publish(text: String) {
        scope.launch {
            runCatching { engine.publishText(text) }
                .onSuccess { outbound.remember(text); _info.value = Feedback.Sent(text.length) }
                .onFailure { _failure.value = Feedback.SendFailed(it.userFacingDetail().orEmpty()) }
        }
    }

    private fun readBlocked(e: Throwable) =
        Feedback.ClipboardReadBlocked(
                e.clipboardCode() ?: "unavailable",
                e.userFacingDetail(),
        )

    private fun writeBlocked(e: Throwable) =
        Feedback.ClipboardWriteBlocked(
                e.clipboardCode() ?: "unavailable",
                e.userFacingDetail(),
        )

    private fun startSync() {
        if (receiveJob?.isActive != true) {
            receiveJob = scope.launch {
                engine.clips.collect { event ->
                    val file = event.file
                    if (file != null) {
                        onIncomingFile(file)
                        return@collect
                    }
                    // 关掉自动写入就只做记录：本机剪贴板没变，lastCaptured 也不能提前认下这份内容，
                    // 否则用户后亲手复制同样的文字会被当成"没变化"而不再广播。
                    if (!settings.autoCopyIncoming.value) {
                        _info.value = Feedback.Received(event.senderName, copied = false)
                        return@collect
                    }
                    if (!platform.clipboard.appInForeground) {
                        pendingReceived = event.text to event.senderName
                        _info.value = Feedback.Received(event.senderName, copied = false)
                        return@collect
                    }
                    // 屋里另一台机器（或本机另一个 ClipSync）把我们刚发出去的内容又推回来。
                    // 用户的剪贴板这时候多半已经换成新的一份了，写下去就是把新的盖掉。
                    if (isEcho(event.text)) return@collect
                    // 先记账再写：write() 会挂起，轮询协程能在挂起点插进来读到刚写进去的内容。
                    // 那时 lastOwnWrite 还是上一次的，这份复制就会被当成用户新拷贝再广播一次。
                    lastOwnWrite = event.text
                    lastCaptured = event.text
                    val outcome = runCatching { platform.clipboard.write(event.text) }
                    _info.value = if (outcome.isSuccess) {
                        Feedback.Received(event.senderName)
                    } else {
                        val e = outcome.exceptionOrNull()
                        Feedback.Received(
                                event.senderName,
                                e?.clipboardCode() ?: "unavailable",
                                e?.userFacingDetail(),
                        )
                    }
                }
            }
        }
    }

    fun flushPendingClip() {
        val (text, sender) = pendingReceived ?: return
        pendingReceived = null
        scope.launch {
            if (isEcho(text)) return@launch
            lastOwnWrite = text
            lastCaptured = text
            val outcome = runCatching { platform.clipboard.write(text) }
            _info.value =
                if (outcome.isSuccess) Feedback.Received(sender)
                else {
                    val e = outcome.exceptionOrNull()
                    Feedback.Received(sender, e?.clipboardCode() ?: "unavailable", e?.userFacingDetail())
                }
        }
    }

    companion object {
        /** 和工具条上的 120:00 一致：录满两小时自动停。 */
        const val RECORD_LIMIT_SEC: Int = 120 * 60

        private const val MILLIS_PER_DAY = 24 * 60 * 60 * 1000L
        private const val SCREENSHOT_MIME = "image/png"
        const val MAX_ROOM_CODE = 24
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val ROOM_ALPHABET = "ABCDEFGHJKMNPQRSTVWXYZ23456789"

        fun randomRoomCode(): String {
            val rnd = CryptographyRandom.Default
            return buildString(6) { repeat(6) { append(ROOM_ALPHABET[rnd.nextInt(ROOM_ALPHABET.length)]) } }
        }
    }
}

private fun Throwable.clipboardCode(): String? = (this as? ClipboardUnavailable)?.code

/** 设备署名 + 系统标签；名字里已经带系统（Web）就不重复。 */
internal fun deviceLabel(name: String, os: String): String =
    if (os.isBlank() || name.contains(os, ignoreCase = true)) name else "$name · $os"
