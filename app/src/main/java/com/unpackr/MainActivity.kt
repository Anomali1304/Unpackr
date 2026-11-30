package com.unpackr

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unpackr.ui.screens.DetectedScreen
import com.unpackr.ui.screens.ExtractingScreen
import com.unpackr.ui.screens.HomeScreen
import com.unpackr.ui.screens.OptionsBottomSheet
import com.unpackr.ui.screens.ResultScreen
import com.unpackr.ui.screens.SettingsScreen
import com.unpackr.ui.screens.UnsupportedScreen
import com.unpackr.ui.theme.ExpressiveMotion
import com.unpackr.ui.theme.PredictiveBackContainer
import com.unpackr.ui.theme.UnpackrTheme
import com.unpackr.ui.viewmodel.ScreenState
import com.unpackr.ui.viewmodel.UnpackrViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: UnpackrViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)

        splashScreen.setOnExitAnimationListener { splashScreenView ->
            splashScreenView.view.animate()
                .alpha(0f)
                .setDuration(260L)
                .withEndAction { splashScreenView.remove() }
                .start()
        }

        enableEdgeToEdge()

        setContent {
            UnpackrTheme {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val notifPermissionLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.RequestPermission(),
                        onResult = {}
                    )
                    LaunchedEffect(Unit) {
                        if (ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                UnpackrApp(viewModel = viewModel)
            }
        }
    }
}

@Composable
fun UnpackrApp(viewModel: UnpackrViewModel) {
    val context = LocalContext.current
    val screenState by viewModel.screenState.collectAsStateWithLifecycle()
    val selectedPartitions by viewModel.selectedPartitions.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val options by viewModel.options.collectAsStateWithLifecycle()
    val recentFiles by viewModel.recentItems.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val errorMessage by viewModel.errorMessage.collectAsStateWithLifecycle()
    val storageWarning by viewModel.storageWarning.collectAsStateWithLifecycle()

    val mainTab by viewModel.mainTab.collectAsStateWithLifecycle()
    val downloadedFiles by viewModel.downloadedFiles.collectAsStateWithLifecycle()
    val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()

    var showOptionsSheet by remember { mutableStateOf(false) }
    var showExitDialog by remember { mutableStateOf(false) }
    var showCancelInspectDialog by remember { mutableStateOf(false) }

    if (showCancelInspectDialog) {
        AlertDialog(
            onDismissRequest = { showCancelInspectDialog = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(R.string.inspect_cancel_title), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.inspect_cancel_msg), color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirmButton = {
                Button(
                    onClick = {
                        showCancelInspectDialog = false
                        viewModel.cancelInspection()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Text(stringResource(R.string.inspect_cancel_stop), fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                FilledTonalButton(onClick = { showCancelInspectDialog = false }) {
                    Text(stringResource(R.string.inspect_cancel_continue))
                }
            }
        )
    }

    if (showExitDialog) {
        AlertDialog(
            onDismissRequest = { showExitDialog = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            icon = {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            },
            title = { Text(stringResource(R.string.exit_confirm_title), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.exit_confirm_msg), color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirmButton = {
                Button(
                    onClick = {
                        showExitDialog = false
                        (context as? Activity)?.finish()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Text(stringResource(R.string.exit_confirm_exit), fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                FilledTonalButton(onClick = { showExitDialog = false }) {
                    Text(stringResource(R.string.exit_confirm_stay))
                }
            }
        )
    }

    storageWarning?.let { warning ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissStorageWarning() },
            icon = { Icon(Icons.Default.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text(warning.title, fontWeight = FontWeight.Bold) },
            text = { Text(warning.message) },
            confirmButton = {
                if (warning.canProceedAnyway && warning.onProceed != null) {
                    Button(
                        onClick = { warning.onProceed.invoke() },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary)
                    ) {
                        Text(stringResource(R.string.storage_warning_proceed), fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(onClick = { viewModel.dismissStorageWarning() }) {
                        Text("OK", fontWeight = FontWeight.Bold)
                    }
                }
            },
            dismissButton = {
                if (warning.canProceedAnyway && warning.onProceed != null) {
                    TextButton(onClick = { viewModel.dismissStorageWarning() }) {
                        Text(stringResource(R.string.home_url_cancel))
                    }
                }
            }
        )
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = screenState,
            contentKey = { it::class },
            transitionSpec = {
                if (targetState is ScreenState.Home) {
                    (slideInHorizontally(animationSpec = ExpressiveMotion.SpatialOffset) { -it / 5 } +
                        scaleIn(animationSpec = ExpressiveMotion.SpatialDefault, initialScale = 0.96f) +
                        fadeIn(animationSpec = tween(220)))
                        .togetherWith(
                            slideOutHorizontally(animationSpec = ExpressiveMotion.SpatialOffset) { it / 4 } +
                                scaleOut(animationSpec = ExpressiveMotion.SpatialDefault, targetScale = 0.92f) +
                                fadeOut(animationSpec = tween(160))
                        )
                } else {
                    (slideInHorizontally(animationSpec = ExpressiveMotion.SpatialOffset) { it / 4 } +
                        scaleIn(animationSpec = ExpressiveMotion.SpatialDefault, initialScale = 0.94f) +
                        fadeIn(animationSpec = tween(220)))
                        .togetherWith(
                            slideOutHorizontally(animationSpec = ExpressiveMotion.SpatialOffset) { -it / 5 } +
                                scaleOut(animationSpec = ExpressiveMotion.SpatialDefault, targetScale = 0.96f) +
                                fadeOut(animationSpec = tween(160))
                        )
                }
            },
            label = "screen_transition"
        ) { state ->
            when (state) {
                is ScreenState.Home -> {
                    BackHandler(enabled = !isLoading && mainTab == 0) {
                        showExitDialog = true
                    }

                    PredictiveBackContainer(
                        enabled = !isLoading && mainTab != 0,
                        onBack = { viewModel.setMainTab(0) }
                    ) {
                        HomeScreen(
                            isLoading = isLoading,
                            errorMessage = errorMessage,
                            recentFiles = recentFiles,
                            downloadedFiles = downloadedFiles,
                            activeDownloads = activeDownloads,
                            selectedTab = mainTab,
                            onTabSelected = { viewModel.setMainTab(it) },
                            onFileSelected = { uri -> viewModel.loadFirmwareUri(uri) },
                            onUrlSubmitted = { url -> viewModel.loadFirmwareUrl(url) },
                            onRecentItemSelected = { item -> viewModel.loadRecentItem(item) },
                            onNavigateSettings = { viewModel.navigateTo(ScreenState.Settings) },
                            onRefreshDownloads = { viewModel.refreshDownloadedFiles() },
                            onDeleteDownloadedFile = { item, callback -> viewModel.deleteDownloadedFile(item, callback) },
                            onOpenDownloadedFile = { item -> viewModel.openDownloadedFile(item) },
                            onStartDownloadUrl = { url, ctx -> viewModel.startDownloadToUnpackr(url, ctx) },
                            onPauseDownload = { id -> viewModel.pauseDownload(id) },
                            onResumeDownload = { id -> viewModel.resumeDownload(id) },
                            onCancelDownload = { id -> viewModel.cancelDownload(id) },
                            onDismissDownload = { id -> viewModel.dismissDownload(id) },
                            onClearRecents = { viewModel.clearRecentItems() },
                            onDeleteSelectedRecents = { keys -> viewModel.deleteRecentItems(keys) }
                        )
                    }
                }

                is ScreenState.Detected -> {
                    PredictiveBackContainer(
                        enabled = !isLoading,
                        onBack = { viewModel.navigateTo(ScreenState.Home) }
                    ) {
                        DetectedScreen(
                            info = state.info,
                            match = state.match,
                            selectedPartitions = selectedPartitions,
                            searchQuery = searchQuery,
                            isRemoteUrl = state.isRemoteUrl,
                            remoteFileName = state.remoteFileName,
                            remoteFileSize = state.remoteFileSize,
                            onSearchQueryChange = { viewModel.updateSearchQuery(it) },
                            onTogglePartition = { viewModel.togglePartition(it) },
                            onSelectAll = { viewModel.selectAll(state.info.partitions) },
                            onDeselectAll = { viewModel.deselectAll() },
                            onSelectCommon = { viewModel.selectCommon(state.info.partitions) },
                            onSelectSystem = { viewModel.selectSystem(state.info.partitions) },
                            onOptionsClick = { showOptionsSheet = true },
                            onStartExtraction = { viewModel.startExtraction() },
                            onDownloadFullRom = { viewModel.downloadFullRom(context) },
                            onBack = { viewModel.navigateTo(ScreenState.Home) }
                        )
                    }

                    if (showOptionsSheet) {
                        OptionsBottomSheet(
                            currentOptions = options,
                            onDismiss = { showOptionsSheet = false },
                            onSave = { viewModel.updateOptions(it) }
                        )
                    }
                }

                is ScreenState.Extracting -> {
                    ExtractingScreen(
                        currentPartition = state.currentPartition,
                        progress = state.progress,
                        speedBytesPerSec = state.speed,
                        etaSeconds = state.etaSeconds,
                        onCancel = { viewModel.cancelExtraction() }
                    )
                }

                is ScreenState.Result -> {
                    PredictiveBackContainer(
                        onBack = { viewModel.navigateTo(ScreenState.Home) }
                    ) {
                        ResultScreen(
                            successful = state.successful,
                            failed = state.failed,
                            durationMs = state.durationMs,
                            onDone = { viewModel.navigateTo(ScreenState.Home) }
                        )
                    }
                }

                is ScreenState.Unsupported -> {
                    PredictiveBackContainer(
                        onBack = { viewModel.navigateTo(ScreenState.Home) }
                    ) {
                        UnsupportedScreen(
                            title = state.title,
                            reason = state.reason,
                            solution = state.solution,
                            technical = state.technical,
                            onBack = { viewModel.navigateTo(ScreenState.Home) }
                        )
                    }
                }

                is ScreenState.Settings -> {
                    PredictiveBackContainer(
                        onBack = { viewModel.navigateTo(ScreenState.Home) }
                    ) {
                        SettingsScreen(
                            onBack = { viewModel.navigateTo(ScreenState.Home) }
                        )
                    }
                }
            }
        }

        // Highest priority BackHandler when archive/URL inspection is loading
        BackHandler(enabled = isLoading) {
            showCancelInspectDialog = true
        }
    }
}
