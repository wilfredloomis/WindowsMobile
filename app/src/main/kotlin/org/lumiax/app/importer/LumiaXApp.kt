package org.lumiax.app.importer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import org.lumiax.app.ui.HomeScreen
import org.lumiax.app.ui.InspectorScreen
import org.lumiax.app.ui.SilverlightHostScreen
import org.lumiax.app.ui.WinRtHostScreen
import org.lumiax.app.ui.XnaHostScreen

@Composable
fun LumiaXApp(viewModel: LumiaXViewModel, onImport: () -> Unit) {
    val state by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val message = state.message

    LaunchedEffect(message) {
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            viewModel.messageShown()
        }
    }

    val hasRunningSession = state.runningSession != null || state.runningWinRt != null || state.runningXna != null
    BackHandler(enabled = hasRunningSession) { viewModel.onGuestBack() }
    BackHandler(enabled = !hasRunningSession && state.inspection != null) { viewModel.closeInspector() }

    MaterialTheme {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { padding ->
            val session = state.runningSession
            val winRtSession = state.runningWinRt
            val xnaSession = state.runningXna
            val inspection = state.inspection
            when {
                session != null -> {
                    SilverlightHostScreen(
                        snapshot = session,
                        padding = padding,
                        onTap = viewModel::onGuestTap,
                        onTextChange = viewModel::onGuestTextChange,
                        onValueChange = viewModel::onGuestValueChange,
                        onSelectIndex = viewModel::onGuestSelectIndex,
                        onAppBarAction = viewModel::onGuestAppBarAction,
                        onDismissDialog = viewModel::onGuestDismissDialog,
                        onBack = viewModel::onGuestBack,
                        onExit = viewModel::closeSession,
                        loadImage = viewModel::loadGuestImage,
                        mediaStatus = state.mediaStatus,
                        onMediaControl = viewModel::onMediaControl,
                        onMediaSeek = viewModel::onMediaSeek,
                        onHold = viewModel::onGuestHold,
                        onKeySubmit = viewModel::onGuestKeySubmit,
                        onWebNavigating = viewModel::onGuestWebNavigating,
                        onWebNavigated = viewModel::onGuestWebNavigated,
                        onWebLoadCompleted = viewModel::onGuestWebLoadCompleted,
                        onWebNavigationFailed = viewModel::onGuestWebNavigationFailed,
                        onWebScriptNotify = viewModel::onGuestWebScriptNotify,
                    )
                }
                winRtSession != null -> {
                    WinRtHostScreen(
                        snapshot = winRtSession,
                        padding = padding,
                        onControlClick = viewModel::onWinRtControlClick,
                        onControlTextChange = viewModel::onWinRtControlTextChange,
                        onControlToggle = viewModel::onWinRtControlToggle,
                        onBack = viewModel::onGuestBack,
                        onExit = viewModel::closeSession,
                    )
                }
                xnaSession != null -> {
                    XnaHostScreen(
                        snapshot = xnaSession,
                        padding = padding,
                        onTouch = viewModel::onXnaTouch,
                        onBack = viewModel::onGuestBack,
                        onExit = viewModel::closeSession,
                    )
                }
                inspection == null -> {
                    HomeScreen(
                        state = state,
                        padding = padding,
                        onImport = onImport,
                        onOpen = viewModel::openInstalled,
                        onLaunch = viewModel::launchInstalled,
                    )
                }
                else -> {
                    InspectorScreen(
                        state = state,
                        padding = padding,
                        onInstall = viewModel::installPending,
                        onLaunch = viewModel::launchCurrent,
                        onRunLab = viewModel::runCompatibilityLab,
                        onUninstall = viewModel::uninstallCurrent,
                        onClose = viewModel::closeInspector,
                    )
                }
            }
        }
    }
}
