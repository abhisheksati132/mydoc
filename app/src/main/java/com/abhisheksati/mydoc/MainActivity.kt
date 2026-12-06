package com.abhisheksati.mydoc

import com.abhisheksati.mydoc.util.SecureLog
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.abhisheksati.mydoc.designsystem.components.AppSnackbarHost
import com.abhisheksati.mydoc.designsystem.components.LocalGlassEffectMode
import com.abhisheksati.mydoc.designsystem.motion.LocalReducedMotion
import com.abhisheksati.mydoc.designsystem.motion.rememberReducedMotion
import com.abhisheksati.mydoc.data.local.AppThemeMode
import com.abhisheksati.mydoc.designsystem.animation.AppMotion
import com.abhisheksati.mydoc.designsystem.animation.LocalAnimatedVisibilityScope
import com.abhisheksati.mydoc.designsystem.animation.LocalSharedTransitionScope
import com.abhisheksati.mydoc.designsystem.animation.documentHero
import com.abhisheksati.mydoc.designsystem.animation.documentHeroKey
import com.abhisheksati.mydoc.designsystem.preview.DesignSystemPreviewScreen
import com.abhisheksati.mydoc.designsystem.tokens.AppDesignSystemTheme
import com.abhisheksati.mydoc.designsystem.tokens.LocalAppColors
import com.abhisheksati.mydoc.domain.model.DocumentFile
import com.abhisheksati.mydoc.domain.model.toMediaItem
import com.abhisheksati.mydoc.security.AppLockScreen
import com.abhisheksati.mydoc.security.BiometricLockHelper
import com.abhisheksati.mydoc.tools.ui.ToolRunnerSheet
import com.abhisheksati.mydoc.tools.viewmodel.ToolsViewModel
import com.abhisheksati.mydoc.ui.home.HomeScreen
import com.abhisheksati.mydoc.ui.search.SpotlightSearchSheet
import com.abhisheksati.mydoc.ui.settings.SettingsScreen
import com.abhisheksati.mydoc.ui.viewer.DocumentViewerScreen
import com.abhisheksati.mydoc.update.UpdateManager
import com.abhisheksati.mydoc.util.DocumentSiblings
import com.abhisheksati.mydoc.util.UserMessages
import com.abhisheksati.mydoc.util.shareFile
import com.abhisheksati.mydoc.viewmodel.HomeViewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.abhisheksati.mydoc.designsystem.components.showMessage

@OptIn(ExperimentalSharedTransitionApi::class)
class MainActivity : ComponentActivity() {

    private var stoppedTimestamp: Long = 0L

    private sealed interface ActiveScreen {
        data object Lock : ActiveScreen
        data object DesignSystemPreview : ActiveScreen
        data object Settings : ActiveScreen
        data object Search : ActiveScreen
        data class Preview(val item: com.abhisheksati.mydoc.domain.model.StorageItem) : ActiveScreen
        data class Document(val document: DocumentFile) : ActiveScreen
        data class Photo(val item: com.abhisheksati.mydoc.domain.model.MediaItem, val allPhotos: List<com.abhisheksati.mydoc.domain.model.MediaItem>) : ActiveScreen
        data class Video(val item: com.abhisheksati.mydoc.domain.model.MediaItem) : ActiveScreen
        data class Audio(val item: com.abhisheksati.mydoc.domain.model.MediaItem) : ActiveScreen
        data object Home : ActiveScreen
    }

    private fun ActiveScreen.isViewer(): Boolean =
        this is ActiveScreen.Document || this is ActiveScreen.Photo ||
            this is ActiveScreen.Video || this is ActiveScreen.Audio

    // Peer screens slide in from the side rather than carrying a shared element.
    private fun ActiveScreen.isPeer(): Boolean =
        this is ActiveScreen.Settings || this is ActiveScreen.DesignSystemPreview ||
            this is ActiveScreen.Search

    companion object {
        const val ACTION_QUICK_SCAN = "com.abhisheksati.mydoc.action.QUICK_SCAN"
        const val ACTION_SEARCH = "com.abhisheksati.mydoc.action.SEARCH"
        const val ACTION_MERGE_PDF = "com.abhisheksati.mydoc.action.MERGE_PDF"
        const val ACTION_OPEN_RECENT = "com.abhisheksati.mydoc.action.OPEN_RECENT"
        const val EXTRA_RECENT_URI = "com.abhisheksati.mydoc.extra.RECENT_URI"
        val pageTurnEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
        val quickScanEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    }

    private val homeViewModel: HomeViewModel by viewModels {
        val app = application as MyDocApp
        HomeViewModel.Factory(app.documentRepository, app.settingsRepository, app.libraryRepository)
    }

    private val toolsViewModel: ToolsViewModel by viewModels {
        ToolsViewModel.Factory(application)
    }

    private val fileManagerViewModel: com.abhisheksati.mydoc.viewmodel.FileManagerViewModel by viewModels {
        val app = application as MyDocApp
        com.abhisheksati.mydoc.viewmodel.FileManagerViewModel.Factory(app.storageRepository, app.settingsRepository)
    }

    private val storageViewModel: com.abhisheksati.mydoc.ui.storage.StorageViewModel by viewModels {
        val app = application as MyDocApp
        com.abhisheksati.mydoc.ui.storage.StorageViewModel.Factory(this, app.storageRepository)
    }

    private lateinit var updateManager: UpdateManager
    private var currentPreview by mutableStateOf<com.abhisheksati.mydoc.domain.model.StorageItem?>(null)
    private var previewActionsPath by mutableStateOf<String?>(null)
    private var currentDocument by mutableStateOf<DocumentFile?>(null)
    private var docSiblings by mutableStateOf<List<DocumentFile>>(emptyList())
    private var currentPhoto by mutableStateOf<Pair<com.abhisheksati.mydoc.domain.model.MediaItem, List<com.abhisheksati.mydoc.domain.model.MediaItem>>?>(null)
    private var currentVideo by mutableStateOf<com.abhisheksati.mydoc.domain.model.MediaItem?>(null)
    private var currentAudio by mutableStateOf<com.abhisheksati.mydoc.domain.model.MediaItem?>(null)
    private var isSettingsOpen by mutableStateOf(false)
    private var isSpotlightSearchOpen by mutableStateOf(false)
    private var isDiscoveryRequested by mutableStateOf(false)
    private var isDesignSystemPreviewOpen by mutableStateOf(false)
    private var isAppUnlocked by mutableStateOf(true)

    /**
     * An incoming VIEW/SEND intent, held until the app is unlocked. Handling it immediately read
     * the document and copied it into the offline cache before anyone had authenticated, so the
     * lock protected the screen but not the bytes.
     */
    private var pendingIntent: Intent? = null
    // The launch intent is handled before setContent, so the event flow has no subscriber yet.
    // The flag makes a cold Quick Scan survive until composition can read it.
    private val pendingQuickScan = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var isContentReady = false
    @Volatile
    private var waitingForActivityResult = false

    // The splash may be held this long at most; a stalled first frame must not trap the user.
    private val splashDeadlineMs = SystemClock.elapsedRealtime() + 1_200L

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen().setKeepOnScreenCondition {
            !isContentReady && SystemClock.elapsedRealtime() < splashDeadlineMs
        }
        super.onCreate(savedInstanceState)
        pendingInstallUri = savedInstanceState?.getString("pending_install_uri")?.let(Uri::parse)
        enableEdgeToEdge()

        // uiMode is not in configChanges, so a dark-mode switch recreates the activity; without
        // this, Settings/Search were dumped back to Home. The lock flag stays fail-closed.
        if (savedInstanceState != null) {
            currentPreview = savedInstanceState.getString("preview_path")?.let { com.abhisheksati.mydoc.domain.model.StorageItem(File(it)) }
            previewActionsPath = savedInstanceState.getString("preview_actions_path")
            isSettingsOpen = savedInstanceState.getBoolean("settings_open")
            isSpotlightSearchOpen = savedInstanceState.getBoolean("spotlight_open")
            isDesignSystemPreviewOpen = savedInstanceState.getBoolean("design_preview_open")
            val docUri = savedInstanceState.getString("active_doc_uri")
            if (docUri != null) {
                currentDocument = DocumentFile(
                    uri = docUri,
                    displayName = savedInstanceState.getString("active_doc_name") ?: "Document",
                    sizeBytes = savedInstanceState.getLong("active_doc_size"),
                    mimeType = savedInstanceState.getString("active_doc_mime") ?: "*/*",
                    lastOpenedTimestamp = savedInstanceState.getLong("active_doc_time"),
                    pageCount = savedInstanceState.getInt("active_doc_pages"),
                    lastPage = savedInstanceState.getInt("active_doc_last_page"),
                    isFavorite = savedInstanceState.getBoolean("active_doc_fav")
                )
            }
        }

        val app = application as MyDocApp
        if (app.settingsRepository.isBiometricLockEnabled.value) {
            isAppUnlocked = false
        }

        updateManager = UpdateManager(this)
        LauncherShortcuts.publish(this)
        com.abhisheksati.mydoc.widget.ContinueReadingWidget.refresh(this)

        // Silent launch update check (throttled to max once every 24h, respecting user setting)
        if (app.settingsRepository.checkUpdatesOnLaunch.value) {
            lifecycleScope.launch {
                updateManager.checkForUpdates(isLaunchCheck = true)
            }
        }

        handleIncomingIntentWhenUnlocked(intent)

        setContent {
            LaunchedEffect(Unit) { isContentReady = true }

            val wallpaperColorsEnabled by app.settingsRepository.wallpaperColorsEnabled.collectAsStateWithLifecycle()
            val themeMode by app.settingsRepository.themeMode.collectAsStateWithLifecycle()
            val amoledBlack by app.settingsRepository.amoledBlack.collectAsStateWithLifecycle()
            val glassAppearance by app.settingsRepository.glassAppearance.collectAsStateWithLifecycle()
            val motionStyle by app.settingsRepository.motionStyle.collectAsStateWithLifecycle()
            val glassEffectMode by app.settingsRepository.glassEffectMode.collectAsStateWithLifecycle()
            val hapticsEnabled by app.settingsRepository.isHapticFeedbackEnabled.collectAsStateWithLifecycle()
            val autoResumeVideo by app.settingsRepository.autoResumeVideo.collectAsStateWithLifecycle()
            val videoSeekSeconds by app.settingsRepository.videoSeekSeconds.collectAsStateWithLifecycle()
            val videoAutoLoop by app.settingsRepository.videoAutoLoop.collectAsStateWithLifecycle()
            val isBiometricLockEnabled by app.settingsRepository.isBiometricLockEnabled.collectAsStateWithLifecycle()
            val introSeen by app.settingsRepository.hasSeenIntro.collectAsStateWithLifecycle()
            val isDark = when (themeMode) {
                AppThemeMode.BLACK, AppThemeMode.DARK -> true
                AppThemeMode.LIGHT -> false
                AppThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            val isBlack = themeMode == AppThemeMode.BLACK || (isDark && amoledBlack)
            val reducedMotion by rememberReducedMotion()

            // The app can force light/dark independently of the system, so the
            // bars must follow the app theme rather than system night mode.
            LaunchedEffect(isDark) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !isDark
                    isAppearanceLightNavigationBars = !isDark
                }
            }

            val confirmCredentialLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                if (result.resultCode == Activity.RESULT_OK) {
                    isAppUnlocked = true
                }
            }

            val attemptUnlock = {
                BiometricLockHelper.promptBiometricAuthentication(
                    activity = this@MainActivity,
                    confirmCredentialLauncher = confirmCredentialLauncher,
                    onSuccess = { isAppUnlocked = true },
                    onError = { errMsg ->
                        this@MainActivity.showMessage(errMsg)
                    }
                )
            }

            LaunchedEffect(isAppUnlocked, isBiometricLockEnabled) {
                if (isBiometricLockEnabled) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                }
                if (!isAppUnlocked && isBiometricLockEnabled) {
                    attemptUnlock()
                }
            }

            // Drain whatever the launcher handed us, but only once there is an unlocked session
            // to put it in.
            LaunchedEffect(isAppUnlocked) {
                if (isAppUnlocked) {
                    pendingIntent?.let { incoming ->
                        pendingIntent = null
                        handleIncomingIntent(incoming)
                    }
                }
            }

            AppDesignSystemTheme(
                darkTheme = isDark,
                dynamicColor = wallpaperColorsEnabled,
                amoledBlack = isBlack,
                reducedMotion = reducedMotion
            ) {
                CompositionLocalProvider(
                    LocalGlassEffectMode provides glassEffectMode,
                    com.abhisheksati.mydoc.designsystem.components.LocalGlassAppearance provides glassAppearance,
                    com.abhisheksati.mydoc.designsystem.animation.LocalMotionStyle provides motionStyle,
                    LocalReducedMotion provides reducedMotion,
                    com.abhisheksati.mydoc.designsystem.tokens.LocalHapticsEnabled provides hapticsEnabled
                ) {
                    val selectedTool by toolsViewModel.selectedTool.collectAsStateWithLifecycle()

                // The tile used to post into a replay-zero shared flow whose only subscriber was
                // HomeScreen, so tapping it from the viewer, settings or search dropped the request
                // on the floor. The request is state now, and a pending one resolves to Home.
                var quickScanRequested by remember { mutableStateOf(false) }
                val triggerQuickScan = {
                    isDesignSystemPreviewOpen = false
                    isSettingsOpen = false
                    isSpotlightSearchOpen = false
                    currentPhoto = null
                    currentVideo = null
                    currentAudio = null
                    currentDocument = null
                    currentPreview = null
                    quickScanRequested = true
                }
                LaunchedEffect(Unit) {
                    if (pendingQuickScan.getAndSet(false)) triggerQuickScan()
                    MainActivity.quickScanEvents.collect { triggerQuickScan() }
                }

                val photo = currentPhoto
                val video = currentVideo
                val audio = currentAudio
                val doc = currentDocument
                val preview = currentPreview
                val activeScreen: ActiveScreen = when {
                    !isAppUnlocked && isBiometricLockEnabled -> ActiveScreen.Lock
                    quickScanRequested -> ActiveScreen.Home
                    isDesignSystemPreviewOpen && BuildConfig.DEBUG -> ActiveScreen.DesignSystemPreview
                    isSettingsOpen -> ActiveScreen.Settings
                    isSpotlightSearchOpen -> ActiveScreen.Search
                    photo != null -> ActiveScreen.Photo(photo.first, photo.second)
                    video != null -> ActiveScreen.Video(video)
                    audio != null -> ActiveScreen.Audio(audio)
                    doc != null -> ActiveScreen.Document(doc)
                    preview != null -> ActiveScreen.Preview(preview)
                    else -> ActiveScreen.Home
                }

                // One back entry point, unwinding in the same order the screens are
                // resolved above. Lock is excluded on purpose: back must still exit.
                val popActiveScreen: () -> Unit = {
                    when {
                        isDesignSystemPreviewOpen -> isDesignSystemPreviewOpen = false
                        isSettingsOpen -> isSettingsOpen = false
                        isSpotlightSearchOpen -> isSpotlightSearchOpen = false
                        selectedTool != null -> toolsViewModel.closeTool()
                        currentPhoto != null -> currentPhoto = null
                        currentVideo != null -> currentVideo = null
                        currentAudio != null -> currentAudio = null
                        currentDocument != null -> currentDocument = null
                        currentPreview != null -> currentPreview = null
                    }
                }

                val isRootShowing =
                    activeScreen == ActiveScreen.Home || activeScreen == ActiveScreen.Lock
                BackHandler(enabled = !isRootShowing || selectedTool != null) {
                    popActiveScreen()
                }

                // Shared by the library lists and the search destination: one item,
                // one routing rule, no duplicated open logic.
                val openLibraryItem: (com.abhisheksati.mydoc.domain.model.LibraryItem) -> Unit = { item ->
                    when (item.kind) {
                        com.abhisheksati.mydoc.domain.model.MediaKind.DOCUMENT -> {
                            lifecycleScope.launch {
                                val res = app.documentRepository.registerOpenedDocument(Uri.parse(item.uri))
                                res.onSuccess { doc ->
                                    currentDocument = doc
                                }.onFailure {
                                    currentDocument = DocumentFile(
                                        uri = item.uri,
                                        displayName = item.name,
                                        sizeBytes = item.sizeBytes,
                                        mimeType = item.mimeType,
                                        lastOpenedTimestamp = System.currentTimeMillis()
                                    )
                                }
                            }
                        }
                        com.abhisheksati.mydoc.domain.model.MediaKind.PHOTO -> {
                            val m = item.toMediaItem()
                            val currentHomeState = homeViewModel.uiState.value
                            val allLibraryItems = currentHomeState.libraryItems.ifEmpty { currentHomeState.recentLibraryItems }
                            val allPhotos = allLibraryItems
                                .filter { it.kind == com.abhisheksati.mydoc.domain.model.MediaKind.PHOTO }
                                .map { it.toMediaItem() }
                            currentPhoto = Pair(m, if (allPhotos.any { it.uri == m.uri }) allPhotos else listOf(m))
                        }
                        com.abhisheksati.mydoc.domain.model.MediaKind.VIDEO -> {
                            currentVideo = item.toMediaItem()
                        }
                        com.abhisheksati.mydoc.domain.model.MediaKind.AUDIO -> {
                            currentAudio = item.toMediaItem()
                        }
                    }
                }

                // Sibling list is recomputed on every document change, so every open path —
                // library, recents, browse, intent — gets the same swipe-to-next-document behaviour.
                LaunchedEffect(currentDocument?.uri) {
                    // Enumerated off the main thread and cancellable: reading a folder's file
                    // metadata here used to stall the exact moment a document was opening, and a
                    // scan abandoned by a newer document must not publish stale siblings after it.
                    docSiblings = DocumentSiblings
                        .readableDocumentsIn(currentDocument?.uri?.toPathFile())
                }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = LocalAppColors.current.background
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        // One shared-element host for the whole app: the row you tapped
                        // becomes the document you are reading.
                        SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
                            val sharedScope = this
                            val screenState = rememberSaveableStateHolder()
                            AnimatedContent(
                                targetState = activeScreen,
                                transitionSpec = {
                                    val targetIsDetail = targetState.isViewer()
                                    val initialIsDetail = initialState.isViewer()
                                    val targetIsPeer = targetState.isPeer()
                                    val initialIsPeer = initialState.isPeer()
                                    val targetIsDocument = targetState is ActiveScreen.Document
                                    val initialIsDocument = initialState is ActiveScreen.Document

                                    when {
                                        reducedMotion -> androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
                                        // Home list -> document viewer (and back): the hero carries it.
                                        targetIsDocument && (initialState is ActiveScreen.Home || initialState is ActiveScreen.Preview) ->
                                            AppMotion.heroEnter() togetherWith AppMotion.heroExit()
                                        initialIsDocument && (targetState is ActiveScreen.Home || targetState is ActiveScreen.Preview) ->
                                            AppMotion.heroEnter() togetherWith AppMotion.heroExit()
                                        // Opening a document / photo / video / audio.
                                        targetIsDetail -> AppMotion.detailEnter() togetherWith AppMotion.detailExit()
                                        // Coming back from one.
                                        initialIsDetail -> AppMotion.detailReturnEnter() togetherWith AppMotion.detailReturnExit()
                                        // Pushing Settings / Design System to the right.
                                        targetIsPeer -> AppMotion.peerEnter(forward = true) togetherWith AppMotion.peerExit(forward = true)
                                        // Popping back to the left.
                                        initialIsPeer -> AppMotion.peerEnter(forward = false) togetherWith AppMotion.peerExit(forward = false)
                                        else -> AppMotion.neutralEnter() togetherWith AppMotion.neutralExit()
                                    }
                                },
                                label = "screenTransition"
                            ) { screen ->
                                val visibilityScope = this
                                CompositionLocalProvider(
                                    LocalSharedTransitionScope provides sharedScope,
                                    LocalAnimatedVisibilityScope provides visibilityScope
                                ) {
                                    when (screen) {
                                        ActiveScreen.Lock -> {
                                            AppLockScreen(
                                                onUnlockClick = { attemptUnlock() }
                                            )
                                        }
                                        ActiveScreen.DesignSystemPreview -> {
                                            DesignSystemPreviewScreen(
                                                onBackClick = { isDesignSystemPreviewOpen = false }
                                            )
                                        }
                                        ActiveScreen.Settings -> {
                                            SettingsScreen(
                                                onInstallApk = ::requestApkInstallation,
                                                updateManager = updateManager,
                                                settingsRepository = app.settingsRepository,
                                                onBackClick = { isSettingsOpen = false },
                                                onDesignSystemPreviewClick = if (BuildConfig.DEBUG) {
                                                    { isDesignSystemPreviewOpen = true }
                                                } else {
                                                    {}
                                                },
                                                onClearRecent = {
                                                    app.libraryRepository.clearAllRecents()
                                                }
                                            )
                                        }
                                        ActiveScreen.Search -> {
                                            // Collected here, not at the activity root, so list
                                            // updates recompose only this destination.
                                            val libraryState by homeViewModel.uiState.collectAsStateWithLifecycle()
                                            SpotlightSearchSheet(
                                                initialContents = isDiscoveryRequested,
                                                items = libraryState.libraryItems.ifEmpty { libraryState.recentLibraryItems },
                                                onItemClick = { item ->
                                                    isSpotlightSearchOpen = false
                                                    openLibraryItem(item)
                                                },
                                                onDismiss = { isSpotlightSearchOpen = false },
                                                onBrowseFolders = { homeViewModel.selectTab(com.abhisheksati.mydoc.domain.model.HomeTab.LIBRARY) }
                                            )
                                        }
                                        is ActiveScreen.Photo -> {
                                            val photos = screen.allPhotos.ifEmpty { listOf(screen.item) }
                                            // Identity is the URI, not data-class equality: the tapped item is
                                            // rebuilt from the intent/MediaStore while the pager list is built
                                            // from file stamps, so equal-looking entries never compare equal.
                                            val initialIndex = photos
                                                .indexOfFirst { it.uri == screen.item.uri }
                                                .takeIf { it >= 0 }
                                                ?: photos.indexOfFirst { photo ->
                                                    screen.item.filePath != null &&
                                                        photo.filePath == screen.item.filePath
                                                }
                                            androidx.compose.runtime.key(screen.item.uri.toString()) {
                                                com.abhisheksati.mydoc.ui.media.PhotoViewerScreen(
                                                    items = photos,
                                                    initialIndex = initialIndex.coerceAtLeast(0),
                                                    mediaRepository = app.mediaRepository,
                                                    onBackClick = { currentPhoto = null }
                                                )
                                            }
                                        }
                                        is ActiveScreen.Video -> {
                                            com.abhisheksati.mydoc.ui.media.VideoPlayerScreen(
                                                item = screen.item,
                                                mediaRepository = app.mediaRepository,
                                                autoResume = autoResumeVideo,
                                                autoLoop = videoAutoLoop,
                                                seekSeconds = videoSeekSeconds,
                                                onBackClick = { currentVideo = null }
                                            )
                                        }
                                        is ActiveScreen.Audio -> {
                                            com.abhisheksati.mydoc.ui.media.AudioPlayerScreen(
                                                item = screen.item,
                                                onBackClick = { currentAudio = null }
                                            )
                                        }
                                        is ActiveScreen.Preview -> {
                                            screenState.SaveableStateProvider("preview:${screen.item.path}") {
                                                com.abhisheksati.mydoc.ui.files.FileQuickPreviewSheet(
                                                    item = screen.item,
                                                    asScreen = true,
                                                    onDismiss = { currentPreview = null },
                                                    onOpen = { handleOpenFile(screen.item.file) },
                                                    onOpenPage = if (screen.item.extension == "pdf") ({ page -> handleOpenFile(screen.item.file, initialPage = page) }) else null,
                                                    onMore = {
                                                        previewActionsPath = screen.item.path
                                                        currentPreview = null
                                                    },
                                                    onShare = { com.abhisheksati.mydoc.ui.files.shareFiles(this@MainActivity, listOf(screen.item.file)) })
                                            }
                                        }
                                        is ActiveScreen.Document -> {
                                            val activeDoc = screen.document
                                            Box(modifier = Modifier.fillMaxSize()) {
                                                DocumentViewerScreen(
                                                    document = activeDoc,
                                                    onBackClick = { currentDocument = null },
                                                    onShareClick = { shareDocument(activeDoc) },
                                                    onSwipeToNextDocument = { openSiblingDocument(1) },
                                                    onSwipeToPreviousDocument = { openSiblingDocument(-1) },
                                                    onDocumentUpdated = { newDoc ->
                                                        currentDocument = newDoc
                                                    },
                                                    onSelectTool = { tool ->
                                                        toolsViewModel.selectTool(tool, preselectedUri = Uri.parse(activeDoc.uri))
                                                    },
                                                    modifier = Modifier
                                                )

                                                if (selectedTool != null) {
                                                    ToolRunnerSheet(
                                                        viewModel = toolsViewModel,
                                                        onOpenResultFile = { file, _ ->
                                                            val uri = Uri.fromFile(file)
                                                            val toolSuffix = selectedTool?.defaultSuffix ?: "result"
                                                            val baseDocName = currentDocument?.displayName?.substringBeforeLast('.')
                                                            lifecycleScope.launch {
                                                                val myApp = application as MyDocApp
                                                                val res = myApp.documentRepository.registerOpenedDocument(uri)
                                                                res.onSuccess { doc ->
                                                                    val friendlyName = if (!baseDocName.isNullOrBlank()) {
                                                                        "${baseDocName}_${toolSuffix}.${file.extension}"
                                                                    } else {
                                                                        doc.displayName
                                                                    }
                                                                    toolsViewModel.closeTool()
                                                                    currentDocument = doc.copy(displayName = friendlyName)
                                                                }
                                                            }
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                        ActiveScreen.Home -> {
                                            screenState.SaveableStateProvider("home") {
                                                HomeScreen(
                                                    onPreviewFile = ::showFilePreview,
                                                    previewActionsPath = previewActionsPath,
                                                    onPreviewActionsConsumed = { previewActionsPath = null },
                                                    quickScanRequested = quickScanRequested,
                                                    onQuickScanShown = { currentPreview = null; quickScanRequested = false },
                                                    viewModel = homeViewModel,
                                                    toolsViewModel = toolsViewModel,
                                                    fileManagerViewModel = fileManagerViewModel,
                                                    storageViewModel = storageViewModel,
                                                    updateManager = updateManager,
                                                    onLibraryItemClick = openLibraryItem,
                                                    onDocumentClick = { doc -> currentDocument = doc },
                                                    onOpenFile = { file, siblings -> handleOpenFile(file, siblings) },
                                                    onSettingsClick = { isSettingsOpen = true },
                                                    onSpotlightSearch = { isDiscoveryRequested = false; isSpotlightSearchOpen = true },
                                                    onShareDocument = { doc -> shareDocument(doc) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        AppSnackbarHost()
                    }
                }
                if (!introSeen) {
                    com.abhisheksati.mydoc.ui.onboarding.FirstRunFlow(
                        onFinish = { app.settingsRepository.markIntroSeen() }
                    )
                }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pending_install_uri", pendingInstallUri?.toString())
        outState.putString("preview_path", currentPreview?.path)
        outState.putString("preview_actions_path", previewActionsPath)
        outState.putBoolean("settings_open", isSettingsOpen)
        outState.putBoolean("spotlight_open", isSpotlightSearchOpen)
        outState.putBoolean("design_preview_open", isDesignSystemPreviewOpen)
        currentDocument?.let { doc ->
            outState.putString("active_doc_uri", doc.uri)
            outState.putString("active_doc_name", doc.displayName)
            outState.putLong("active_doc_size", doc.sizeBytes)
            outState.putString("active_doc_mime", doc.mimeType)
            outState.putLong("active_doc_time", doc.lastOpenedTimestamp)
            outState.putInt("active_doc_pages", doc.pageCount)
            outState.putInt("active_doc_last_page", doc.lastPage)
            outState.putBoolean("active_doc_fav", doc.isFavorite)
        }
    }

    override fun onStop() {
        super.onStop()
        stoppedTimestamp = android.os.SystemClock.elapsedRealtime()
        BiometricLockHelper.cancelAuthentication()
        val app = application as MyDocApp
        if (app.settingsRepository.isBiometricLockEnabled.value) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        waitingForActivityResult = true
        super.startActivityForResult(intent, requestCode, options)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        waitingForActivityResult = false
        stoppedTimestamp = android.os.SystemClock.elapsedRealtime()
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onRestart() {
        super.onRestart()
        val app = application as MyDocApp
        if (app.settingsRepository.isBiometricLockEnabled.value) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - stoppedTimestamp
            if (!waitingForActivityResult && stoppedTimestamp > 0L && elapsed > 2500L) {
                isAppUnlocked = false
            }
        }
        // Consume the exemption every restart. If a result is never delivered, leaving it set would
        // suppress biometric re-lock indefinitely on every later return.
        waitingForActivityResult = false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val app = application as MyDocApp
        if (app.settingsRepository.volumeKeyPageTurning.value && currentDocument != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    pageTurnEvents.tryEmit(true)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    pageTurnEvents.tryEmit(false)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val app = application as MyDocApp
        if (app.settingsRepository.volumeKeyPageTurning.value && currentDocument != null) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntentWhenUnlocked(intent)
    }

    private fun handleIncomingIntentWhenUnlocked(intent: Intent?) {
        if (intent == null) return
        if (isAppUnlocked) handleIncomingIntent(intent) else pendingIntent = intent
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        if (intent.action == ACTION_QUICK_SCAN) {
            intent.action = null
            pendingQuickScan.set(true)
            quickScanEvents.tryEmit(Unit)
            return
        }

        if (intent.action == ACTION_SEARCH) {
            intent.action = null
            isDesignSystemPreviewOpen = false
            isSettingsOpen = false
            isSpotlightSearchOpen = true
            return
        }

        if (intent.action == ACTION_MERGE_PDF) {
            intent.action = null
            isSpotlightSearchOpen = false
            isSettingsOpen = false
            isDesignSystemPreviewOpen = false
            currentPhoto = null
            currentVideo = null
            currentAudio = null
            currentDocument = null
            toolsViewModel.selectTool(com.abhisheksati.mydoc.tools.model.PdfTool.MERGE)
            return
        }

        if (intent.action == ACTION_OPEN_RECENT) {
            // The URI is only an identity: opening it requires a matching row in our own recents
            // table, so a forged intent can only ask for a document the user already sees.
            val recentUri = intent.getStringExtra(EXTRA_RECENT_URI)
            intent.action = null
            intent.removeExtra(EXTRA_RECENT_URI)
            if (recentUri != null) openRecentDocument(recentUri)
            return
        }

        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> null
        }

        if (uri != null) {
            // Guard against external intents targeting private internal app storage or our own FileProvider
            if (uri.scheme == "content" && uri.authority == "$packageName.fileprovider") {
                SecureLog.warn("MainActivity", "Blocked attempt to open internal FileProvider URI from external intent")
                showMessage(getString(R.string.main_blocked_private_file))
                return
            }
            if (uri.scheme == "file") {
                val path = uri.path
                if (path != null) {
                    val canonicalFile = runCatching { File(path).canonicalFile }.getOrNull()
                    val privateAppDir = filesDir.parentFile?.canonicalFile?.toPath()
                    if (privateAppDir != null && canonicalFile != null &&
                        (canonicalFile.toPath().startsWith(privateAppDir) || canonicalFile.toPath() == privateAppDir)) {
                        SecureLog.warn("MainActivity", "Blocked attempt to open an internal private file")
                        showMessage(getString(R.string.main_blocked_private_file))
                        return
                    }
                }
            }
            // Consume the intent so subsequent launches or crashes do not re-trigger in an infinite loop
            intent.action = null
            intent.data = null
            openUriOrFile(uri = uri, mimeType = intent.type, allowApkInstall = false)
        }
    }

    internal fun showFilePreview(item: com.abhisheksati.mydoc.domain.model.StorageItem) {
        currentPreview = item
    }

    private fun handleOpenFile(file: File, siblingFiles: List<File>? = null, initialPage: Int? = null) {
        val uri = Uri.fromFile(file)
        openUriOrFile(uri = uri, fileName = file.name, file = file, siblingFiles = siblingFiles, initialPage = initialPage, allowApkInstall = true)
    }

    /** Widget row tap: open the named document if it is still a recent, falling back to our copy. */
    private fun openRecentDocument(recentUri: String) {
        val app = application as MyDocApp
        lifecycleScope.launch {
            val doc = runCatching {
                app.documentRepository.getRecents().first().firstOrNull { it.uri == recentUri }
            }.getOrNull() ?: return@launch
            val result = app.documentRepository.registerOpenedDocument(Uri.parse(doc.uri))
            result.onSuccess { opened -> currentDocument = opened }
                .onFailure {
                    val saved = File(app.filesDir, "saved_docs").resolve(
                        com.abhisheksati.mydoc.util.DocumentIdentity.savedDocsName(doc.uri, doc.displayName)
                    )
                    if (saved.isFile) {
                        openUriOrFile(Uri.fromFile(saved), fileName = doc.displayName, file = saved)
                    } else {
                        showMessage(getString(R.string.widget_open_failed))
                    }
                }
        }
    }

    /** Steps to the neighbouring document; false when the current one is already at the end of the folder. */
    private fun openSiblingDocument(delta: Int): Boolean {
        val current = currentDocument ?: return false
        val siblings = docSiblings
        if (siblings.size < 2) return false
        // The opened document can carry a content:// or file:// URI while the sibling list is
        // built from File objects, so the two never agree on `uri` — path, then name, is the
        // only identity they share.
        val currentPath = runCatching { Uri.parse(current.uri).path }.getOrNull()
        val index = siblings.indexOfFirst { sib ->
            val sibPath = runCatching { Uri.parse(sib.uri).path }.getOrNull()
            (currentPath != null && sibPath == currentPath) || sib.displayName == current.displayName
        }
        if (index < 0) return false
        val next = siblings.getOrNull(index + delta) ?: return false
        currentDocument = next
        lifecycleScope.launch {
            val app = application as MyDocApp
            runCatching { app.documentRepository.registerOpenedDocument(Uri.parse(next.uri)) }
        }
        return true
    }

    /** A real on-disk path for a URI string, or null for content:// URIs, which have no sibling folder to walk. */
    private fun String.toPathFile(): File? =
        runCatching { Uri.parse(this).path?.let(::File) }.getOrNull()?.takeIf { it.isFile }

    private var pendingInstallUri: Uri? = null
    private val installPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        val pending = pendingInstallUri
        pendingInstallUri = null
        if (pending != null && packageManager.canRequestPackageInstalls()) {
            runCatching { com.abhisheksati.mydoc.util.LocalApkInstaller.open(this, pending) }
                .onFailure { showMessage(getString(R.string.error_open_package_installer)) }
        }
    }

    private fun requestApkInstallation(uri: Uri) {
        if (packageManager.canRequestPackageInstalls()) {
            com.abhisheksati.mydoc.util.LocalApkInstaller.open(this, uri)
        } else {
            pendingInstallUri = uri
            installPermission.launch(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")))
        }
    }

    private fun openUriOrFile(
        uri: Uri,
        mimeType: String? = null,
        fileName: String? = null,
        file: File? = null,
        siblingFiles: List<File>? = null,
        initialPage: Int? = null,
        allowApkInstall: Boolean = false
    ) {
        val effectiveName = fileName ?: runCatching {
            if (uri.scheme == "content") {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx != -1) cursor.getString(idx) else null
                    } else null
                }
            } else if (uri.scheme == "file") {
                uri.path?.let { File(it).name }
            } else null
        }.getOrNull() ?: uri.lastPathSegment ?: "Media"

        val resolvedMimeFromExt = when {
            effectiveName.endsWith(".jpg", true) || effectiveName.endsWith(".jpeg", true) -> "image/jpeg"
            effectiveName.endsWith(".png", true) -> "image/png"
            effectiveName.endsWith(".webp", true) -> "image/webp"
            effectiveName.endsWith(".gif", true) -> "image/gif"
            effectiveName.endsWith(".bmp", true) -> "image/bmp"
            effectiveName.endsWith(".heic", true) || effectiveName.endsWith(".heif", true) -> "image/heif"
            effectiveName.endsWith(".mp4", true) -> "video/mp4"
            effectiveName.endsWith(".mkv", true) -> "video/x-matroska"
            effectiveName.endsWith(".webm", true) -> "video/webm"
            effectiveName.endsWith(".mov", true) -> "video/quicktime"
            effectiveName.endsWith(".mp3", true) -> "audio/mpeg"
            effectiveName.endsWith(".m4a", true) -> "audio/mp4"
            effectiveName.endsWith(".aac", true) -> "audio/aac"
            effectiveName.endsWith(".flac", true) -> "audio/flac"
            effectiveName.endsWith(".wav", true) -> "audio/wav"
            effectiveName.endsWith(".ogg", true) -> "audio/ogg"
            effectiveName.endsWith(".opus", true) -> "audio/opus"
            else -> com.abhisheksati.mydoc.domain.model.DocumentFormats
                .mimeTypesFor(effectiveName.substringAfterLast('.', ""))
                .firstOrNull()
        }

        val detectedMime = mimeType?.takeIf { it != "*/*" }
            ?: contentResolver.getType(uri)?.takeIf { it != "*/*" }
            ?: resolvedMimeFromExt
            ?: "*/*"

        val displayName = effectiveName

        when {
            allowApkInstall && (detectedMime == com.abhisheksati.mydoc.util.LocalApkInstaller.MIME ||
                displayName.endsWith(".apk", ignoreCase = true)) -> {
                lifecycleScope.launch {
                    try {
                        val staged = com.abhisheksati.mydoc.util.LocalApkInstaller.stage(this@MainActivity, uri)
                        requestApkInstallation(staged)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        showMessage(getString(R.string.error_read_apk))
                    }
                }
            }
            displayName.endsWith(".apks", true) || displayName.endsWith(".xapk", true) -> {
                showMessage(getString(R.string.error_split_bundle))
            }
            detectedMime.startsWith("image/") -> {
                val mediaItem = com.abhisheksati.mydoc.domain.model.MediaItem(
                    id = uri.hashCode().toLong(),
                    uri = uri,
                    displayName = displayName,
                    sizeBytes = file?.length() ?: 0L,
                    mimeType = detectedMime,
                    // Match the stamp used by the sibling list so position and sorting agree.
                    dateAddedSec = file?.lastModified()?.takeIf { it > 0L }?.div(1000L)
                        ?: System.currentTimeMillis() / 1000L,
                    filePath = file?.absolutePath ?: uri.path
                )

                val imageExts = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
                val photos: List<com.abhisheksati.mydoc.domain.model.MediaItem> = when {
                    !siblingFiles.isNullOrEmpty() -> {
                        siblingFiles.map { f ->
                            val fMime = when (f.extension.lowercase()) {
                                "png" -> "image/png"
                                "webp" -> "image/webp"
                                "gif" -> "image/gif"
                                else -> "image/jpeg"
                            }
                            com.abhisheksati.mydoc.domain.model.MediaItem(
                                id = f.absolutePath.hashCode().toLong(),
                                uri = Uri.fromFile(f),
                                displayName = f.name,
                                sizeBytes = f.length(),
                                mimeType = fMime,
                                dateAddedSec = f.lastModified() / 1000L,
                                filePath = f.absolutePath
                            )
                        }
                    }
                    file != null && file.parentFile?.isDirectory == true -> {
                        val parent = file.parentFile
                        val siblings = parent?.listFiles { f ->
                            f.isFile && !f.name.startsWith(".") && f.extension.lowercase() in imageExts
                        }?.sortedBy { it.name.lowercase() }
                        siblings?.map { f ->
                            val fMime = when (f.extension.lowercase()) {
                                "png" -> "image/png"
                                "webp" -> "image/webp"
                                "gif" -> "image/gif"
                                else -> "image/jpeg"
                            }
                            com.abhisheksati.mydoc.domain.model.MediaItem(
                                id = f.absolutePath.hashCode().toLong(),
                                uri = Uri.fromFile(f),
                                displayName = f.name,
                                sizeBytes = f.length(),
                                mimeType = fMime,
                                dateAddedSec = f.lastModified() / 1000L,
                                filePath = f.absolutePath
                            )
                        } ?: listOf(mediaItem)
                    }
                    else -> listOf(mediaItem)
                }

                currentPhoto = Pair(mediaItem, if (photos.any { it.uri == mediaItem.uri }) photos else listOf(mediaItem))
            }
            detectedMime.startsWith("video/") -> {
                val mediaItem = com.abhisheksati.mydoc.domain.model.MediaItem(
                    id = uri.hashCode().toLong(),
                    uri = uri,
                    displayName = displayName,
                    sizeBytes = file?.length() ?: 0L,
                    mimeType = detectedMime,
                    dateAddedSec = System.currentTimeMillis() / 1000L,
                    isVideo = true,
                    filePath = file?.absolutePath ?: uri.path
                )
                currentVideo = mediaItem
            }
            detectedMime.startsWith("audio/") -> {
                val mediaItem = com.abhisheksati.mydoc.domain.model.MediaItem(
                    id = uri.hashCode().toLong(),
                    uri = uri,
                    displayName = displayName,
                    sizeBytes = file?.length() ?: 0L,
                    mimeType = detectedMime,
                    dateAddedSec = System.currentTimeMillis() / 1000L,
                    isAudio = true,
                    filePath = file?.absolutePath ?: uri.path
                )
                currentAudio = mediaItem
            }
            else -> {
                lifecycleScope.launch {
                    try {
                        val app = application as MyDocApp
                        val result = app.documentRepository.registerOpenedDocument(uri)
                        result.onSuccess { doc ->
                            if (initialPage != null) {
                                val view = app.documentRepository.getViewState(doc.uri)
                                    ?: com.abhisheksati.mydoc.domain.model.ViewState(doc.uri)
                                app.documentRepository.saveViewState(view.copy(lastPage = initialPage.coerceAtLeast(0)))
                            }
                            currentDocument = if (initialPage != null) doc.copy(lastPage = initialPage.coerceAtLeast(0)) else doc
                        }.onFailure { e ->
                            if (file != null) {
                                val opened = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    com.abhisheksati.mydoc.util.openFile(this@MainActivity, Uri.fromFile(file), "*/*")
                                }
                                if (!opened) {
                                    this@MainActivity.showMessage(UserMessages.readFailure("MainActivity", e).resolve(this@MainActivity))
                                }
                            } else {
                                this@MainActivity.showMessage(UserMessages.readFailure("MainActivity", e).resolve(this@MainActivity))
                            }
                        }
                    } catch (e: Exception) {
                        this@MainActivity.showMessage(UserMessages.readFailure("MainActivity", e).resolve(this@MainActivity))
                    }
                }
            }
        }
    }

    private fun shareDocument(document: DocumentFile) {
        if (!shareFile(this, Uri.parse(document.uri), document.mimeType, "Share ${document.displayName}")) {
            showMessage(getString(R.string.error_no_share_app))
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_MODERATE) {
            com.abhisheksati.mydoc.ui.viewer.controls.ZoomTileCache.clear()
        }
        com.abhisheksati.mydoc.rendering.cache.TileBitmapCache.trimAll(level)
    }
}
