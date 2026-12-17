package org.lumiax.app.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.lumiax.runtimes.silverlight.SilverlightSessionSnapshot
import org.lumiax.runtimes.silverlight.host.ApplicationLifecycleState
import org.lumiax.runtimes.silverlight.host.MediaPlayerBridge
import org.lumiax.runtimes.silverlight.host.SilverlightMediaStatus
import org.lumiax.runtimes.silverlight.xaml.AppBarAction
import org.lumiax.runtimes.silverlight.xaml.GridTrackLength
import org.lumiax.runtimes.silverlight.xaml.XamlColor
import org.lumiax.runtimes.silverlight.xaml.XamlNodeSnapshot
import org.lumiax.runtimes.silverlight.xaml.XamlThickness

private val MetroBlack = Color(0xFF000000)
private val MetroChrome = Color(0xFF1F1F1F)
private val MetroHeaderChrome = Color(0xFF141414)
private val MetroWhite = Color(0xFFFFFFFF)
private val MetroSubtle = Color(0x99FFFFFF)
private val MetroAccent = Color(0xFF0078D7)

/** Phase 7 transport controls for the active guest MediaElement. */
private data class MediaControlHandlers(
    val status: SilverlightMediaStatus?,
    val onControl: (String) -> Unit,
    val onSeek: (Int) -> Unit,
)

private val LocalMediaControl = compositionLocalOf<MediaControlHandlers?> { null }

private data class WebBrowserCallbacks(
    val onNavigating: (Int, String) -> Boolean,
    val onNavigated: (Int, String, Boolean, Boolean) -> Unit,
    val onLoadCompleted: (Int, String, String?) -> Unit,
    val onNavigationFailed: (Int, String, String) -> Unit,
    val onScriptNotify: (Int, String) -> Unit,
)

private val LocalWebBrowserCallbacks = compositionLocalOf<WebBrowserCallbacks?> { null }
private val LocalBoundedHeight = compositionLocalOf { false }

/** Scale factor from Windows Phone 480px logical coordinates to Android dp/sp. */
private const val WP_SCALE = 0.80f

private val remoteImageCache = LruCache<String, Bitmap>(32)

private suspend fun fetchRemoteBitmap(url: String): Bitmap? = withContext(Dispatchers.IO) {
    remoteImageCache.get(url)?.let { return@withContext it }
    runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Windows Phone 8.1; LumiaX)")
        }
        try {
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { input ->
                    val bytes = input.readBytes()
                    if (bytes.isNotEmpty() && bytes.size <= 4 * 1024 * 1024) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { bmp ->
                            remoteImageCache.put(url, bmp)
                        }
                    } else null
                }
            } else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

@Composable
fun SilverlightHostScreen(
    snapshot: SilverlightSessionSnapshot,
    padding: PaddingValues,
    onTap: (Int) -> Unit,
    onTextChange: (Int, String) -> Unit,
    onValueChange: (Int, Double) -> Unit,
    onSelectIndex: (Int, Int) -> Unit,
    onAppBarAction: (Int) -> Unit,
    onDismissDialog: () -> Unit,
    onBack: () -> Unit,
    onExit: () -> Unit,
    loadImage: (String) -> ByteArray?,
    mediaStatus: SilverlightMediaStatus? = null,
    onMediaControl: (String) -> Unit = {},
    onMediaSeek: (Int) -> Unit = {},
    onHold: (Int) -> Unit = {},
    onKeySubmit: (Int) -> Unit = {},
    onWebNavigating: (Int, String) -> Boolean = { _, _ -> false },
    onWebNavigated: (Int, String, Boolean, Boolean) -> Unit = { _, _, _, _ -> },
    onWebLoadCompleted: (Int, String, String?) -> Unit = { _, _, _ -> },
    onWebNavigationFailed: (Int, String, String) -> Unit = { _, _, _ -> },
    onWebScriptNotify: (Int, String) -> Unit = { _, _ -> },
) {
    var showDiagnostics by remember { mutableStateOf(false) }
    var expandAppBarMenu by remember { mutableStateOf(false) }

    CompositionLocalProvider(
        LocalMediaControl provides MediaControlHandlers(mediaStatus, onMediaControl, onMediaSeek),
        LocalWebBrowserCallbacks provides WebBrowserCallbacks(
            onNavigating = onWebNavigating,
            onNavigated = onWebNavigated,
            onLoadCompleted = onWebLoadCompleted,
            onNavigationFailed = onWebNavigationFailed,
            onScriptNotify = onWebScriptNotify,
        ),
    ) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MetroBlack)
            .padding(padding),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Compact LumiaX host status chrome
            HostTopBar(
                snapshot = snapshot,
                showDiagnostics = showDiagnostics,
                onToggleDiagnostics = { showDiagnostics = !showDiagnostics },
                onBack = onBack,
                onExit = onExit,
            )

            if (showDiagnostics) {
                DiagnosticsDrawer(snapshot = snapshot, onClose = { showDiagnostics = false })
            }

            if (snapshot.pageConstructionFailed && snapshot.rootNode != null) {
                Text("Page failed to load", color = MetroWhite, modifier = Modifier.fillMaxWidth()
                    .background(MetroChrome).padding(horizontal = 16.dp, vertical = 8.dp))
            }

            // Guest XAML Viewport
            val root = snapshot.rootNode
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(root?.background?.toComposeColor() ?: MetroBlack),
            ) {
                if (root == null) {
                    FaultOrEmptySurface(snapshot)
                } else {
                    val useBoundedViewport = hasStarGridOrViewportChild(root)
                    if (useBoundedViewport) {
                        CompositionLocalProvider(LocalBoundedHeight provides true) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                RenderXamlNode(
                                    node = root,
                                    onTap = onTap,
                                    onTextChange = onTextChange,
                                    onValueChange = onValueChange,
                                    onSelectIndex = onSelectIndex,
                                    loadImage = loadImage,
                                    onHold = onHold,
                                    onKeySubmit = onKeySubmit,
                                )
                            }
                        }
                    } else {
                        CompositionLocalProvider(LocalBoundedHeight provides false) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                RenderXamlNode(
                                    node = root,
                                    onTap = onTap,
                                    onTextChange = onTextChange,
                                    onValueChange = onValueChange,
                                    onSelectIndex = onSelectIndex,
                                    loadImage = loadImage,
                                    onHold = onHold,
                                    onKeySubmit = onKeySubmit,
                                )
                            }
                        }
                    }
                }
            }

            // Windows Phone 8.1 ApplicationBar (if declared on the active page)
            val appBarItems = root?.appBarActions.orEmpty()
            if (appBarItems.isNotEmpty()) {
                MetroApplicationBar(
                    actions = appBarItems,
                    menuExpanded = expandAppBarMenu,
                    onToggleMenu = { expandAppBarMenu = !expandAppBarMenu },
                    onInvoke = { id ->
                        expandAppBarMenu = false
                        onAppBarAction(id)
                    },
                )
            }
        }

        // Guest MessageBox modal overlay
        val dialog = snapshot.activeDialog
        if (dialog != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xBB000000))
                    .clickable(enabled = true, onClick = {}),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MetroChrome)
                        .padding(24.dp),
                ) {
                    Text(
                        text = dialog.title,
                        color = MetroWhite,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = dialog.message,
                        color = MetroWhite,
                        fontSize = 16.sp,
                    )
                    Spacer(Modifier.height(20.dp))
                    OutlinedButton(
                        onClick = onDismissDialog,
                        shape = RectangleShape,
                        border = BorderStroke(2.dp, MetroWhite),
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text("ok", color = MetroWhite)
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun HostTopBar(
    snapshot: SilverlightSessionSnapshot,
    showDiagnostics: Boolean,
    onToggleDiagnostics: () -> Unit,
    onBack: () -> Unit,
    onExit: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MetroHeaderChrome)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onBack,
            modifier = Modifier.semantics { contentDescription = "Guest Back" },
        ) {
            Text("←", color = MetroWhite, fontSize = 18.sp)
        }
        Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text(
                text = snapshot.appTitle,
                color = MetroWhite,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = snapshot.currentPageUri,
                color = MetroSubtle,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onToggleDiagnostics) {
            val label = if (snapshot.diagnostics.isEmpty()) "Info" else "Info (${snapshot.diagnostics.size})"
            Text(
                text = label,
                color = if (showDiagnostics) MetroAccent else MetroSubtle,
                fontSize = 12.sp,
            )
        }
        TextButton(
            onClick = onExit,
            modifier = Modifier.semantics { contentDescription = "Exit Application" },
        ) {
            Text("Exit", color = MetroWhite, fontSize = 12.sp)
        }
    }
}

@Composable
private fun DiagnosticsDrawer(snapshot: SilverlightSessionSnapshot, onClose: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MetroChrome)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Silverlight Runtime Diagnostics",
                color = MetroAccent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                "Hide",
                color = MetroSubtle,
                fontSize = 12.sp,
                modifier = Modifier.clickable { onClose() },
            )
        }
        Spacer(Modifier.height(4.dp))
        val names = snapshot.loadedAssemblies
        val shown = names.take(6).joinToString(", ")
        val extra = (names.size - 6).coerceAtLeast(0)
        val status = if (snapshot.pageConstructionFailed) "Page failed to load" else snapshot.lifecycleState.name
        Text(
            "State: $status • CIL assemblies (${names.size}): " +
                (shown.ifEmpty { "none" }) + if (extra > 0) " (+$extra more)" else "",
            color = MetroWhite,
            fontSize = 12.sp,
        )
        val categorySummary = snapshot.structuredDiagnostics
            .groupingBy { it.category }
            .eachCount()
            .entries
            .joinToString(" • ") { (cat, count) -> "${cat.displayName}: $count" }
        if (categorySummary.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = categorySummary,
                color = MetroAccent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        if (snapshot.diagnostics.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            // All notes, scrollable: the first 8 alone hid startup exceptions that explain a blank page.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                for (note in snapshot.diagnostics.take(80)) {
                    Text("• $note", color = MetroSubtle, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun FaultOrEmptySurface(snapshot: SilverlightSessionSnapshot) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = when {
                snapshot.pageConstructionFailed -> "Page failed to load"
                snapshot.lifecycleState == ApplicationLifecycleState.FAULTED -> "Page could not be rendered"
                else -> "No visual content loaded"
            },
            color = MetroWhite,
            fontSize = 24.sp,
            fontWeight = FontWeight.Light,
        )
        Spacer(Modifier.height(12.dp))
        val categorySummary = snapshot.structuredDiagnostics
            .groupingBy { it.category }
            .eachCount()
            .entries
            .joinToString(" • ") { (cat, count) -> "${cat.displayName}: $count" }
        if (categorySummary.isNotEmpty()) {
            Text(
                text = categorySummary,
                color = MetroAccent,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        for (note in snapshot.diagnostics) {
            Text(note, color = MetroSubtle, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun RenderXamlNode(
    node: XamlNodeSnapshot,
    onTap: (Int) -> Unit,
    onTextChange: (Int, String) -> Unit,
    onValueChange: (Int, Double) -> Unit,
    onSelectIndex: (Int, Int) -> Unit,
    loadImage: (String) -> ByteArray?,
    onHold: (Int) -> Unit = {},
    onKeySubmit: (Int) -> Unit = {},
) {
    if (!node.visible) return

    val baseModifier = Modifier.applyXamlBox(node, onTap, onHold)

    when (node.tag) {
        "PhoneApplicationPage", "Page", "UserControl", "Frame" -> {
            val bounded = LocalBoundedHeight.current
            val pageMod = if (bounded) baseModifier.fillMaxSize() else baseModifier.fillMaxWidth()
            Box(modifier = pageMod) {
                if (node.children.size <= 1) {
                    for (child in node.children) {
                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                    }
                } else {
                    Column(modifier = if (bounded) Modifier.fillMaxSize() else Modifier.fillMaxWidth()) {
                        for (child in node.children) {
                            RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                        }
                    }
                }
            }
        }

        "Pivot", "Panorama", "Hub", "FlipView" -> {
            RenderPivotOrPanorama(
                node = node,
                isPanorama = node.tag != "Pivot",
                modifier = baseModifier.fillMaxWidth(),
                onTap = onTap,
                onTextChange = onTextChange,
                onValueChange = onValueChange,
                onSelectIndex = onSelectIndex,
                loadImage = loadImage,
                onHold = onHold,
                onKeySubmit = onKeySubmit,
            )
        }

        "PivotItem", "PanoramaItem", "HubSection" -> {
            Column(modifier = baseModifier.fillMaxWidth()) {
                for (child in node.children) {
                    RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                }
            }
        }

        "WrapPanel" -> {
            FlowRow(
                modifier = baseModifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (child in node.children) {
                    RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                }
            }
        }

        "StackPanel", "VirtualizingStackPanel" -> {
            if (node.orientation.equals("Horizontal", ignoreCase = true)) {
                Row(
                    modifier = baseModifier.horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (child in node.children) {
                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                    }
                }
            } else {
                Column(modifier = baseModifier.fillMaxWidth(if (node.horizontalAlignment.equals("Stretch", true)) 1f else 0.98f)) {
                    for (child in node.children) {
                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                    }
                }
            }
        }

        "Grid", "RelativePanel" -> {
            val bounded = LocalBoundedHeight.current && node.height == null
            RenderGrid(
                node = node,
                modifier = if (bounded) baseModifier.fillMaxSize() else baseModifier.fillMaxWidth(),
                onTap = onTap,
                onTextChange = onTextChange,
                onValueChange = onValueChange,
                onSelectIndex = onSelectIndex,
                loadImage = loadImage,
                onHold = onHold,
                onKeySubmit = onKeySubmit,
            )
        }

        "Canvas" -> {
            val sortedChildren = node.children.sortedBy { it.canvasZIndex }
            val computedMinH = if (node.height == null) {
                sortedChildren.maxOfOrNull { c -> ((c.canvasTop ?: 0f) + (c.height ?: 36f)).coerceAtLeast(0f) } ?: 0f
            } else 0f
            val canvasMod = baseModifier.fillMaxWidth().let { m ->
                if (computedMinH > 0f && node.height == null) m.heightIn(min = (computedMinH * WP_SCALE).dp) else m
            }
            Box(modifier = canvasMod) {
                for (child in sortedChildren) {
                    val xOff = ((child.canvasLeft ?: 0f) * WP_SCALE).dp
                    val yOff = ((child.canvasTop ?: 0f) * WP_SCALE).dp
                    val posMod = Modifier
                        .padding(
                            start = xOff.coerceAtLeast(0.dp),
                            top = yOff.coerceAtLeast(0.dp),
                        )
                        .let { mod ->
                            if (xOff < 0.dp || yOff < 0.dp) {
                                mod.offset(
                                    x = xOff.coerceAtMost(0.dp),
                                    y = yOff.coerceAtMost(0.dp),
                                )
                            } else {
                                mod
                            }
                        }
                    Box(modifier = posMod) {
                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                    }
                }
            }
        }

        "ScrollViewer" -> {
            val allowV = !node.verticalScrollBarVisibility.equals("Disabled", ignoreCase = true)
            val allowH = !node.horizontalScrollBarVisibility.equals("Disabled", ignoreCase = true)
            val svMod = baseModifier
                .let { if (node.horizontalAlignment.equals("Stretch", true) && node.width == null) it.fillMaxWidth() else it }
                .let { if (allowV) it.verticalScroll(rememberScrollState()) else it }
                .let { if (allowH) it.horizontalScroll(rememberScrollState()) else it }
            CompositionLocalProvider(LocalBoundedHeight provides false) {
                Column(modifier = svMod) {
                    for (child in node.children) {
                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                    }
                }
            }
        }

        "Popup", "Flyout", "ContentDialog" -> {
            if (node.isOpen) {
                Box(
                    modifier = baseModifier
                        .fillMaxWidth()
                        .background(node.background?.toComposeColor() ?: Color(0xE61F1F1F))
                        .padding(8.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (node.title.isNotEmpty()) {
                            Text(node.title, color = MetroWhite, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(6.dp))
                        }
                        for (child in node.children) {
                            RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                        }
                    }
                }
            }
        }

        "Separator" -> {
            HorizontalDivider(
                color = node.borderBrush?.toComposeColor() ?: Color(0x33FFFFFF),
                modifier = baseModifier.fillMaxWidth().padding(vertical = 4.dp),
            )
        }

        "DatePicker", "TimePicker" -> {
            Column(modifier = baseModifier.fillMaxWidth()) {
                if (node.header.isNotEmpty()) {
                    Text(node.header, color = MetroSubtle, fontSize = 13.sp, modifier = Modifier.padding(bottom = 4.dp))
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.5.dp, MetroWhite, RectangleShape)
                        .background(MetroChrome)
                        .clickable(enabled = node.isEnabled) { onTap(node.id) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = node.text.ifEmpty { if (node.tag == "DatePicker") "Select date" else "Select time" },
                        color = MetroWhite,
                        fontSize = ((node.fontSize ?: 20f) * WP_SCALE).sp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        "Border", "Viewbox", "ContentPresenter", "ContentControl", "ViewportControl", "ItemsPresenter" -> {
            val boxAlign = when {
                node.horizontalAlignment.equals("Right", ignoreCase = true) -> Alignment.End
                node.horizontalAlignment.equals("Center", ignoreCase = true) -> Alignment.CenterHorizontally
                else -> Alignment.Start
            }
            Column(
                modifier = baseModifier.let {
                    if (node.horizontalAlignment.equals("Stretch", ignoreCase = true) && node.width == null) it.fillMaxWidth() else it
                },
                horizontalAlignment = boxAlign,
            ) {
                if (node.children.isEmpty() && node.text.isNotEmpty()) {
                    MetroTextBlock(node, Modifier)
                } else {
                    for (child in node.children) {
                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                    }
                }
            }
        }

        "TextBlock", "RichTextBlock", "RichTextBox", "Paragraph", "Span" -> {
            MetroTextBlock(node, baseModifier)
        }

        "Button", "RepeatButton" -> {
            val bg = node.background?.toComposeColor() ?: Color.Transparent
            val fg = node.foreground?.toComposeColor() ?: MetroWhite
            val borderCol = node.borderBrush?.toComposeColor() ?: MetroWhite
            Button(
                onClick = { onTap(node.id) },
                enabled = node.isEnabled,
                shape = RectangleShape,
                border = BorderStroke(2.dp, if (node.isEnabled) borderCol else MetroSubtle),
                colors = ButtonDefaults.buttonColors(
                    containerColor = bg,
                    contentColor = fg,
                    disabledContainerColor = Color.Transparent,
                    disabledContentColor = MetroSubtle,
                ),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                modifier = baseModifier.let { mod ->
                    if (node.horizontalAlignment.equals("Stretch", ignoreCase = true) && node.width == null) {
                        mod.fillMaxWidth()
                    } else {
                        mod
                    }
                },
            ) {
                if (node.children.isNotEmpty()) {
                    Column {
                        for (child in node.children) {
                            RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                        }
                    }
                } else {
                    Text(
                        text = node.text,
                        fontSize = ((node.fontSize ?: 20f) * WP_SCALE).sp,
                        fontWeight = FontWeight.SemiBold,
                        color = fg,
                    )
                }
            }
        }

        "HyperlinkButton", "Hyperlink" -> {
            Text(
                text = node.text.ifEmpty { node.navigateUri ?: "Link" },
                color = node.foreground?.toComposeColor() ?: MetroAccent,
                fontSize = ((node.fontSize ?: 20f) * WP_SCALE).sp,
                textDecoration = TextDecoration.Underline,
                modifier = baseModifier
                    .clickable(enabled = node.isEnabled) { onTap(node.id) }
                    .padding(vertical = 6.dp),
            )
        }

        "TextBox", "PhoneTextBox", "PasswordBox", "MTextBox", "AutoCompleteBox", "SearchBox" -> {
            val isPassword = node.tag == "PasswordBox"
            Column(modifier = baseModifier.fillMaxWidth()) {
                if (node.header.isNotEmpty()) {
                    Text(node.header, color = MetroSubtle, fontSize = 13.sp, modifier = Modifier.padding(bottom = 4.dp))
                }
                OutlinedTextField(
                    value = node.text,
                    onValueChange = { onTextChange(node.id, it) },
                    enabled = node.isEnabled,
                    readOnly = node.isReadOnly,
                    singleLine = true,
                    shape = RectangleShape,
                    visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = if (node.hasKeyUpHandler) {
                        KeyboardOptions(imeAction = ImeAction.Send)
                    } else {
                        KeyboardOptions.Default
                    },
                    keyboardActions = if (node.hasKeyUpHandler) {
                        KeyboardActions(
                            onSend = { onKeySubmit(node.id) },
                            onDone = { onKeySubmit(node.id) },
                        )
                    } else {
                        KeyboardActions.Default
                    },
                    placeholder = if (node.placeholder.isNotEmpty()) {
                        { Text(node.placeholder, color = Color.DarkGray) }
                    } else null,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MetroWhite,
                        unfocusedContainerColor = Color(0xFFE6E6E6),
                        focusedTextColor = MetroBlack,
                        unfocusedTextColor = MetroBlack,
                        focusedBorderColor = MetroAccent,
                        unfocusedBorderColor = MetroWhite,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        "CheckBox", "ToggleButton" -> {
            Row(
                modifier = baseModifier
                    .clickable(enabled = node.isEnabled) { onTap(node.id) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = node.isChecked,
                    onCheckedChange = { onTap(node.id) },
                    enabled = node.isEnabled,
                    colors = CheckboxDefaults.colors(
                        checkedColor = MetroAccent,
                        uncheckedColor = MetroWhite,
                        checkmarkColor = MetroWhite,
                    ),
                )
                Spacer(Modifier.width(8.dp))
                Text(node.text, color = MetroWhite, fontSize = ((node.fontSize ?: 20f) * WP_SCALE).sp)
            }
        }

        "ToggleSwitch" -> {
            Row(
                modifier = baseModifier
                    .fillMaxWidth()
                    .clickable(enabled = node.isEnabled) { onTap(node.id) }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (node.header.isNotEmpty()) Text(node.header, color = MetroSubtle, fontSize = 14.sp)
                    Text(if (node.text.isNotEmpty()) node.text else if (node.isChecked) "On" else "Off", color = MetroWhite, fontSize = 18.sp)
                }
                Switch(checked = node.isChecked, onCheckedChange = { onTap(node.id) }, enabled = node.isEnabled)
            }
        }

        "RadioButton" -> {
            Row(
                modifier = baseModifier
                    .clickable(enabled = node.isEnabled) { onTap(node.id) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = node.isChecked, onClick = { onTap(node.id) }, enabled = node.isEnabled)
                Spacer(Modifier.width(8.dp))
                Text(node.text, color = MetroWhite, fontSize = ((node.fontSize ?: 20f) * WP_SCALE).sp)
            }
        }

        "Slider" -> {
            val min = node.minimum.toFloat()
            val max = node.maximum.toFloat().coerceAtLeast(min + 0.01f)
            Slider(
                value = node.numericValue.toFloat().coerceIn(min, max),
                onValueChange = { onValueChange(node.id, it.toDouble()) },
                valueRange = min..max,
                enabled = node.isEnabled,
                modifier = baseModifier.fillMaxWidth(),
            )
        }

        "ProgressRing" -> {
            Box(modifier = baseModifier.padding(8.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    color = node.foreground?.toComposeColor() ?: MetroAccent,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(((node.width ?: 44f) * WP_SCALE).dp),
                )
            }
        }

        "ProgressBar", "PerformanceProgressBar" -> {
            if (node.isIndeterminate) {
                LinearProgressIndicator(
                    color = MetroAccent,
                    trackColor = MetroChrome,
                    modifier = baseModifier.fillMaxWidth(),
                )
            } else {
                val span = (node.maximum - node.minimum).coerceAtLeast(0.001)
                val fraction = ((node.numericValue - node.minimum) / span).toFloat().coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    color = MetroAccent,
                    trackColor = MetroChrome,
                    modifier = baseModifier.fillMaxWidth(),
                )
            }
        }

        "Image" -> {
            val imgSrc = node.imageSource
            val isRemote = imgSrc != null && (imgSrc.startsWith("http://", true) || imgSrc.startsWith("https://", true))
            val localBitmap = remember(imgSrc) {
                if (imgSrc != null && !isRemote) {
                    loadImage(imgSrc)?.let { bytes -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                } else null
            }
            var remoteBitmap by remember(imgSrc) {
                mutableStateOf(if (isRemote && imgSrc != null) remoteImageCache.get(imgSrc) else null)
            }
            LaunchedEffect(imgSrc) {
                if (isRemote && imgSrc != null && remoteBitmap == null) {
                    remoteBitmap = fetchRemoteBitmap(imgSrc)
                }
            }
            val bitmap = localBitmap ?: remoteBitmap
            if (bitmap != null) {
                val scale = when (node.stretch.lowercase()) {
                    "fill" -> ContentScale.FillBounds
                    "uniformtofill" -> ContentScale.Crop
                    "none" -> ContentScale.None
                    else -> ContentScale.Fit
                }
                val imgMod = when {
                    node.width != null && node.height != null -> baseModifier
                    node.width != null -> baseModifier.heightIn(min = 24.dp)
                    node.height != null -> baseModifier.fillMaxWidth()
                    else -> baseModifier.size(
                        width = (bitmap.width.coerceIn(32, 420) * WP_SCALE).dp,
                        height = (bitmap.height.coerceIn(32, 320) * WP_SCALE).dp,
                    )
                }
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = node.name ?: "Image",
                    contentScale = scale,
                    modifier = imgMod,
                )
            }
        }

        "ListPicker", "ComboBox" -> {
            var expanded by remember(node.id) { mutableStateOf(false) }
            val labels = if (node.items.isNotEmpty()) {
                node.items
            } else {
                node.children.mapIndexed { i, c -> c.text.ifEmpty { c.header.ifEmpty { "Item ${i + 1}" } } }
            }
            val activeLabel = labels.getOrNull(node.selectedIndex.coerceAtLeast(0))
                ?: node.text.ifEmpty { node.placeholder.ifEmpty { "Select..." } }
            Column(modifier = baseModifier.fillMaxWidth()) {
                if (node.header.isNotEmpty()) {
                    Text(node.header, color = MetroSubtle, fontSize = 13.sp, modifier = Modifier.padding(bottom = 4.dp))
                }
                Box(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.5.dp, if (node.isEnabled) MetroWhite else MetroSubtle, RectangleShape)
                            .background(MetroChrome)
                            .clickable(enabled = node.isEnabled && labels.isNotEmpty()) { expanded = true }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = activeLabel,
                            color = MetroWhite,
                            fontSize = ((node.fontSize ?: 20f) * WP_SCALE).sp,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text("▾", color = MetroSubtle, fontSize = 16.sp)
                    }
                    DropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        modifier = Modifier.background(MetroChrome),
                    ) {
                        labels.forEachIndexed { idx, label ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = label,
                                        color = if (idx == node.selectedIndex) MetroAccent else MetroWhite,
                                        fontSize = 15.sp,
                                    )
                                },
                                onClick = {
                                    expanded = false
                                    onSelectIndex(node.id, idx)
                                },
                            )
                        }
                    }
                }
            }
        }

        "ListBox", "LongListSelector", "ListView", "GridView" -> {
            Column(modifier = baseModifier.fillMaxWidth()) {
                node.items.forEachIndexed { idx, itemText ->
                    val selected = idx == node.selectedIndex
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (selected) Color(0x330078D7) else Color.Transparent)
                            .clickable { onSelectIndex(node.id, idx) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = itemText,
                            color = if (selected) MetroAccent else MetroWhite,
                            fontSize = 18.sp,
                        )
                    }
                    HorizontalDivider(color = Color(0x22FFFFFF))
                }
                node.children.forEachIndexed { childIdx, child ->
                    val selected = childIdx == node.selectedIndex
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (selected) Color(0x220078D7) else Color.Transparent)
                            .combinedClickable(
                                onClick = {
                                    if (child.hasClickHandler) onTap(child.id) else onSelectIndex(node.id, childIdx)
                                },
                                onLongClick = if (child.hasHoldHandler) ({ onHold(child.id) }) else null,
                            ),
                    ) {
                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                    }
                }
            }
        }

        "ItemsControl" -> {
            Column(modifier = baseModifier.fillMaxWidth()) {
                for (itemText in node.items) {
                    Text(
                        text = itemText,
                        color = MetroWhite,
                        fontSize = 18.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
                for (child in node.children) {
                    RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                }
            }
        }

        "WebBrowser", "WebView" -> {
            val webCallbacks = LocalWebBrowserCallbacks.current
            val bounded = LocalBoundedHeight.current && node.height == null
            val targetUrl = node.navigateUri?.takeIf { it.isNotBlank() }
            val targetHtml = node.htmlContent?.takeIf { it.isNotBlank() }
            val webHeight = ((node.height ?: 460f) * WP_SCALE).dp.coerceIn(180.dp, 720.dp)
            val containerMod = if (bounded) {
                baseModifier.fillMaxSize().background(MetroChrome)
            } else {
                baseModifier.fillMaxWidth().background(MetroChrome)
            }
            Column(modifier = containerMod) {
                if (targetUrl != null) {
                    Text(
                        text = targetUrl,
                        color = MetroSubtle,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MetroHeaderChrome)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                if (targetUrl != null || targetHtml != null) {
                    val viewMod = if (bounded) Modifier.fillMaxWidth().weight(1f) else Modifier.fillMaxWidth().height(webHeight)
                    AndroidView(
                        factory = { ctx ->
                            // `window.external.notify` is a guest-app callback, so it must only be
                            // honored for app-provided markup or local pages. Arbitrary remote
                            // pages must not be able to drive guest handlers through the bridge.
                            val trustedPage = java.util.concurrent.atomic.AtomicBoolean(
                                node.isScriptEnabled && targetHtml != null,
                            )
                            fun isTrustedPageUrl(url: String?): Boolean {
                                if (!node.isScriptEnabled) return false
                                val value = url?.trim().orEmpty()
                                if (targetHtml != null && value == (targetUrl ?: "about:blank")) return true
                                // A blank document has no remote script of its own; data: URLs are
                                // excluded because a remote page could navigate to one that does.
                                return value == "about:blank"
                            }
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = node.isScriptEnabled
                                settings.domStorageEnabled = true
                                settings.loadWithOverviewMode = true
                                settings.useWideViewPort = true
                                addJavascriptInterface(
                                    object {
                                        @JavascriptInterface
                                        fun notify(value: String) {
                                            if (!trustedPage.get()) return
                                            // Re-check on the UI thread in case navigation completed
                                            // between the JS call and this runnable being posted.
                                            post {
                                                if (trustedPage.get()) webCallbacks?.onScriptNotify?.invoke(node.id, value)
                                            }
                                        }
                                    },
                                    "LumiaXExternal",
                                )
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                        trustedPage.set(isTrustedPageUrl(url))
                                        super.onPageStarted(view, url, favicon)
                                    }

                                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                        val reqUrl = request?.url?.toString() ?: return false
                                        val blocked = webCallbacks?.onNavigating?.invoke(node.id, reqUrl) == true
                                        if (blocked) trustedPage.set(false)
                                        return blocked
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        val finalUrl = url ?: targetUrl ?: "about:blank"
                                        trustedPage.set(isTrustedPageUrl(finalUrl))
                                        if (node.isScriptEnabled && view != null && trustedPage.get()) {
                                            view.evaluateJavascript(
                                                "if(!window.external){window.external={};}window.external.notify=function(v){LumiaXExternal.notify(String(v));};",
                                                null,
                                            )
                                        }
                                        webCallbacks?.onNavigated?.invoke(node.id, finalUrl, view?.canGoBack() == true, view?.canGoForward() == true)
                                        if (view != null) {
                                            view.evaluateJavascript("(function(){return document.documentElement?document.documentElement.outerHTML:'';})();") { raw ->
                                                webCallbacks?.onLoadCompleted?.invoke(node.id, finalUrl, raw)
                                            }
                                        } else {
                                            webCallbacks?.onLoadCompleted?.invoke(node.id, finalUrl, null)
                                        }
                                    }

                                    override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                        if (request?.isForMainFrame != false) {
                                            val errUrl = request?.url?.toString() ?: targetUrl ?: "about:blank"
                                            val desc = error?.description?.toString() ?: "Navigation failed"
                                            webCallbacks?.onNavigationFailed?.invoke(node.id, errUrl, desc)
                                        }
                                    }
                                }
                            }
                        },
                        update = { webView ->
                            webView.settings.javaScriptEnabled = node.isScriptEnabled
                            val lastState = webView.tag as? Pair<*, *>
                            val lastKey = lastState?.first as? String
                            val lastSeq = (lastState?.second as? Int) ?: 0
                            val nextKey = if (targetHtml != null) "html:${targetHtml.hashCode()}" else "url:$targetUrl"
                            val cmd = node.browserPendingCommand
                            if (node.browserCommandSeq != lastSeq && cmd != null) {
                                when {
                                    cmd == "goBack" && webView.canGoBack() -> webView.goBack()
                                    cmd == "goForward" && webView.canGoForward() -> webView.goForward()
                                    cmd.startsWith("eval:") && node.isScriptEnabled -> webView.evaluateJavascript(cmd.removePrefix("eval:"), null)
                                }
                                webView.tag = nextKey to node.browserCommandSeq
                            } else if (lastKey != nextKey) {
                                webView.tag = nextKey to node.browserCommandSeq
                                if (targetHtml != null) {
                                    webView.loadDataWithBaseURL(targetUrl ?: "about:blank", targetHtml, "text/html", "UTF-8", null)
                                } else if (targetUrl != null) {
                                    webView.loadUrl(targetUrl)
                                }
                            }
                        },
                        modifier = viewMod,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(72.dp)
                            .padding(12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text("WebBrowser ready (no URL loaded)", color = MetroSubtle, fontSize = 12.sp)
                    }
                }
            }
        }

        "MediaElement" -> RenderMediaElement(node, baseModifier)

        // Microsoft.Expression.Shapes (Blend) shapes: drawn from their geometry parameters. Like WPF/Silverlight,
        // a shape with no Fill/Stroke draws nothing.
        "BlockArrow", "RegularPolygon" -> {
            val fillColor = node.background?.toComposeColor()
            val strokeColor = node.borderBrush?.toComposeColor()
            val strokeWidth = node.borderThickness.left
            androidx.compose.foundation.Canvas(
                modifier = baseModifier.size(
                    width = ((node.width ?: 36f) * WP_SCALE).dp,
                    height = ((node.height ?: 36f) * WP_SCALE).dp,
                ),
            ) {
                val pts = if (node.tag == "BlockArrow") {
                    org.lumiax.runtimes.silverlight.xaml.ShapeGeometry.blockArrow(
                        size.width, size.height,
                        node.shapeProps["Orientation"] ?: "Left",
                        node.shapeProps["ArrowheadAngle"]?.toFloatOrNull() ?: 90f,
                    )
                } else {
                    org.lumiax.runtimes.silverlight.xaml.ShapeGeometry.regularPolygon(
                        size.width, size.height,
                        node.shapeProps["PointCount"]?.toIntOrNull() ?: node.shapeProps["Sides"]?.toIntOrNull() ?: 5,
                        node.shapeProps["InnerRadius"]?.toFloatOrNull() ?: 1f,
                    )
                }
                if (pts.size >= 3) {
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(pts[0].x, pts[0].y)
                        for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
                        close()
                    }
                    if (fillColor != null) drawPath(path, fillColor)
                    if (strokeColor != null && strokeWidth > 0f) {
                        drawPath(
                            path,
                            strokeColor,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = strokeWidth * WP_SCALE * density),
                        )
                    }
                }
            }
        }

        "Rectangle", "Line" -> {
            val fill = node.background?.toComposeColor() ?: MetroAccent
            val strokeColor = node.borderBrush?.toComposeColor()
            val strokeWidth = node.borderThickness.left
            val shapeMod = baseModifier
                .size(
                    width = ((node.width ?: 120f) * WP_SCALE).dp,
                    height = ((node.height ?: if (node.tag == "Line") 2f else 24f) * WP_SCALE).dp,
                )
                .background(fill)
                .let { mod ->
                    if (strokeColor != null && strokeWidth > 0f) {
                        mod.border((strokeWidth * WP_SCALE).dp, strokeColor, RectangleShape)
                    } else {
                        mod
                    }
                }
            Box(modifier = shapeMod)
        }

        "Ellipse", "Arc" -> {
            val fill = node.background?.toComposeColor() ?: MetroAccent
            val strokeColor = node.borderBrush?.toComposeColor()
            val strokeWidth = node.borderThickness.left
            val shapeMod = baseModifier
                .size(
                    width = ((node.width ?: 36f) * WP_SCALE).dp,
                    height = ((node.height ?: 36f) * WP_SCALE).dp,
                )
                .background(fill, CircleShape)
                .let { mod ->
                    if (strokeColor != null && strokeWidth > 0f) {
                        mod.border((strokeWidth * WP_SCALE).dp, strokeColor, CircleShape)
                    } else {
                        mod
                    }
                }
            Box(modifier = shapeMod)
        }

        else -> {
            // Fallback for custom panels, page base classes, or 3rd-party controls: render children cleanly
            val fallbackMod = if (node.width == null && node.horizontalAlignment.equals("Stretch", ignoreCase = true)) {
                baseModifier.fillMaxWidth()
            } else {
                baseModifier
            }
            if (node.children.isNotEmpty()) {
                Column(modifier = fallbackMod) {
                    for (child in node.children) {
                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                    }
                }
            } else if (node.text.isNotEmpty()) {
                MetroTextBlock(node, fallbackMod)
            }
        }
    }
}

/** Phase 7: live MediaElement surface with transport controls and progress. */
@Composable
private fun RenderMediaElement(node: XamlNodeSnapshot, modifier: Modifier) {
    val controls = LocalMediaControl.current
    val status = controls?.status
    val state = status?.state ?: MediaPlayerBridge.MediaState.STOPPED
    val stateLabel = when (state) {
        MediaPlayerBridge.MediaState.PLAYING -> "playing"
        MediaPlayerBridge.MediaState.PAUSED -> "paused"
        MediaPlayerBridge.MediaState.STOPPED -> "stopped"
    }
    val source = status?.source ?: node.imageSource ?: "no source"

    Surface(
        color = MetroChrome,
        shape = RoundedCornerShape(0.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = "MediaElement  •  $stateLabel",
                color = MetroAccent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = source,
                color = MetroSubtle,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            val duration = status?.durationMs ?: 0
            val position = status?.positionMs ?: 0
            if (duration > 0) {
                LinearProgressIndicator(
                    progress = { (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) },
                    color = MetroAccent,
                    trackColor = Color(0x33FFFFFF),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "${formatMediaTime(position)} / ${formatMediaTime(duration)}",
                    color = MetroSubtle,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            } else {
                LinearProgressIndicator(
                    color = MetroAccent,
                    trackColor = Color(0x33FFFFFF),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (status?.error != null) {
                Spacer(Modifier.height(4.dp))
                Text(status.error!!, color = Color(0xFFFF6B65), fontSize = 11.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { controls?.onControl("play") }) {
                    Text("play", color = MetroWhite, fontSize = 13.sp)
                }
                TextButton(onClick = { controls?.onControl("pause") }) {
                    Text("pause", color = MetroWhite, fontSize = 13.sp)
                }
                TextButton(onClick = { controls?.onControl("stop") }) {
                    Text("stop", color = MetroWhite, fontSize = 13.sp)
                }
            }
        }
    }
}

private fun formatMediaTime(ms: Int): String {
    val total = ms / 1000
    return "%02d:%02d".format(total / 60, total % 60)
}

@Composable
private fun RenderPivotOrPanorama(
    node: XamlNodeSnapshot,
    isPanorama: Boolean,
    modifier: Modifier,
    onTap: (Int) -> Unit,
    onTextChange: (Int, String) -> Unit,
    onValueChange: (Int, Double) -> Unit,
    onSelectIndex: (Int, Int) -> Unit,
    loadImage: (String) -> ByteArray?,
    onHold: (Int) -> Unit = {},
    onKeySubmit: (Int) -> Unit = {},
) {
    val pages = node.children
    val activeIdx = if (pages.isEmpty()) 0 else node.selectedIndex.coerceIn(0, pages.lastIndex)

    Column(modifier = modifier.padding(top = 8.dp)) {
        if (node.title.isNotEmpty()) {
            Text(
                text = if (isPanorama) node.title.lowercase() else node.title.uppercase(),
                color = MetroWhite,
                fontSize = if (isPanorama) 38.sp else 14.sp,
                fontWeight = if (isPanorama) FontWeight.Light else FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (pages.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                pages.forEachIndexed { index, item ->
                    val selected = index == activeIdx
                    Text(
                        text = item.header.ifEmpty { item.title.ifEmpty { "section ${index + 1}" } },
                        color = if (selected) MetroWhite else Color(0x66FFFFFF),
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Light,
                        modifier = Modifier.clickable { onSelectIndex(node.id, index) },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            RenderXamlNode(
                node = pages[activeIdx],
                onTap = onTap,
                onTextChange = onTextChange,
                onValueChange = onValueChange,
                onSelectIndex = onSelectIndex,
                loadImage = loadImage,
                onHold = onHold,
                onKeySubmit = onKeySubmit,
            )
        }
    }
}

@Composable
private fun RenderGrid(
    node: XamlNodeSnapshot,
    modifier: Modifier,
    onTap: (Int) -> Unit,
    onTextChange: (Int, String) -> Unit,
    onValueChange: (Int, Double) -> Unit,
    onSelectIndex: (Int, Int) -> Unit,
    loadImage: (String) -> ByteArray?,
    onHold: (Int) -> Unit = {},
    onKeySubmit: (Int) -> Unit = {},
) {
    // Per Silverlight/WPF Grid semantics, a Grid with no RowDefinitions/ColumnDefinitions
    // has exactly 1 implicit row/column (index 0); out-of-range Grid.Row/Grid.Column values
    // clamp to the last defined track rather than inventing extra tracks.
    val maxRow = (node.rowDefinitions.size - 1).coerceAtLeast(0)
    val maxCol = (node.columnDefinitions.size - 1).coerceAtLeast(0)
    fun XamlNodeSnapshot.clampedRow(): Int = gridRow.coerceIn(0, maxRow)
    fun XamlNodeSnapshot.clampedCol(): Int = gridColumn.coerceIn(0, maxCol)

    val overlayChildren = if (maxRow >= 1) {
        node.children.filter { it.clampedRow() == 0 && it.gridRowSpan > maxRow }
    } else {
        emptyList()
    }
    val overlayIds = overlayChildren.map { it.id }.toSet()

    val boundedHeight = LocalBoundedHeight.current || node.height != null
    val hasStarRows = node.rowDefinitions.any { it is GridTrackLength.Star }

    Box(modifier = modifier) {
        Column(modifier = if (boundedHeight && hasStarRows) Modifier.fillMaxSize() else Modifier.fillMaxWidth()) {
            for (r in 0..maxRow) {
                val rowTrack = node.rowDefinitions.getOrNull(r)
                val isStarRow = rowTrack is GridTrackLength.Star && boundedHeight
                val rowMod = when {
                    rowTrack is GridTrackLength.Pixels -> Modifier.fillMaxWidth().height((rowTrack.value * WP_SCALE).dp)
                    rowTrack is GridTrackLength.Star && boundedHeight -> Modifier.fillMaxWidth().weight(rowTrack.weight)
                    else -> Modifier.fillMaxWidth()
                }
                val rowChildren = node.children.filter { it.clampedRow() == r && it.id !in overlayIds }.sortedBy { it.canvasZIndex }
                val fullRowSpanChildren = if (maxCol > 0) {
                    rowChildren.filter { it.clampedCol() == 0 && it.gridColumnSpan > maxCol }
                } else {
                    emptyList()
                }
                val fullRowSpanIds = fullRowSpanChildren.map { it.id }.toSet()
                val columnChildren = rowChildren.filter { it.id !in fullRowSpanIds }

                CompositionLocalProvider(LocalBoundedHeight provides isStarRow) {
                    if (maxCol == 0 || (columnChildren.isEmpty() && fullRowSpanChildren.isNotEmpty())) {
                        // Silverlight Grid cell: multiple children in the same cell overlay in Z-order (Box), respecting alignment.
                        Box(modifier = rowMod) {
                            for (child in rowChildren) {
                                Box(modifier = Modifier.align(child.toComposeAlignment())) {
                                    RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                                }
                            }
                        }
                    } else {
                        Box(modifier = rowMod) {
                            if (columnChildren.isNotEmpty()) {
                                Row(
                                    modifier = if (isStarRow) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    var c = 0
                                    while (c <= maxCol) {
                                        val cellChildren = columnChildren.filter { it.clampedCol() == c }.sortedBy { it.canvasZIndex }
                                        val requestedSpan = cellChildren.maxOfOrNull { it.gridColumnSpan } ?: 1
                                        val maxAllowedSpan = (maxCol - c + 1).coerceAtLeast(1)
                                        val canMerge = requestedSpan > 1 &&
                                            (1 until minOf(requestedSpan, maxAllowedSpan)).all { offset ->
                                                columnChildren.none { it.clampedCol() == c + offset }
                                            }
                                        val span = if (canMerge) minOf(requestedSpan, maxAllowedSpan) else 1
                                        val spannedTracks = (c until (c + span)).map { idx ->
                                            node.columnDefinitions.getOrNull(idx) ?: GridTrackLength.Star(1f)
                                        }
                                        val totalStar = spannedTracks.filterIsInstance<GridTrackLength.Star>().sumOf { it.weight.toDouble() }.toFloat()
                                        val totalPixels = spannedTracks.filterIsInstance<GridTrackLength.Pixels>().sumOf { it.value.toDouble() }.toFloat()
                                        val cellMod = when {
                                            totalStar > 0f -> Modifier.weight(totalStar)
                                            totalPixels > 0f -> Modifier.width((totalPixels * WP_SCALE).dp)
                                            else -> Modifier
                                        }.let { m -> if (isStarRow) m.fillMaxHeight() else m }
                                        Box(modifier = cellMod) {
                                            for (child in cellChildren) {
                                                Box(modifier = Modifier.align(child.toComposeAlignment())) {
                                                    RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                                                }
                                            }
                                        }
                                        c += span
                                    }
                                }
                            }
                            if (fullRowSpanChildren.isNotEmpty()) {
                                for (child in fullRowSpanChildren) {
                                    Box(modifier = Modifier.align(child.toComposeAlignment())) {
                                        RenderXamlNode(child, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        for (overlay in overlayChildren.sortedBy { it.canvasZIndex }) {
            if (overlay.visible) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = overlay.toComposeAlignment()) {
                    RenderXamlNode(overlay, onTap, onTextChange, onValueChange, onSelectIndex, loadImage, onHold, onKeySubmit)
                }
            }
        }
    }
}

@Composable
private fun MetroTextBlock(node: XamlNodeSnapshot, modifier: Modifier) {
    val align = when (node.textAlignment.lowercase()) {
        "center" -> TextAlign.Center
        "right" -> TextAlign.End
        else -> TextAlign.Start
    }
    val rawFontSize = (node.fontSize ?: 20f) * WP_SCALE
    Text(
        text = node.text,
        color = node.foreground?.toComposeColor() ?: MetroWhite,
        fontSize = rawFontSize.sp,
        lineHeight = (rawFontSize * 1.15f).sp,
        fontWeight = if (node.fontWeightBold) FontWeight.Bold else if (rawFontSize >= 36f) FontWeight.Light else FontWeight.Normal,
        textAlign = align,
        maxLines = if (node.textWrapping) Int.MAX_VALUE else 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.let {
            if (align == TextAlign.Center) it.fillMaxWidth() else it
        },
    )
}

@Composable
private fun MetroApplicationBar(
    actions: List<AppBarAction>,
    menuExpanded: Boolean,
    onToggleMenu: () -> Unit,
    onInvoke: (Int) -> Unit,
) {
    val iconButtons = actions.filter { !it.isMenuItem }
    val menuItems = actions.filter { it.isMenuItem }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MetroChrome),
    ) {
        if (menuExpanded && menuItems.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
            ) {
                for (item in menuItems) {
                    Text(
                        text = item.text.lowercase(),
                        color = if (item.isEnabled) MetroWhite else MetroSubtle,
                        fontSize = 18.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = item.isEnabled) { onInvoke(item.id) }
                            .padding(vertical = 8.dp),
                    )
                }
            }
            HorizontalDivider(color = Color(0x33FFFFFF))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (btn in iconButtons) {
                OutlinedButton(
                    onClick = { onInvoke(btn.id) },
                    enabled = btn.isEnabled,
                    shape = RectangleShape,
                    border = BorderStroke(1.5.dp, if (btn.isEnabled) MetroWhite else MetroSubtle),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(btn.text, color = MetroWhite, fontSize = 13.sp)
                }
            }
            if (menuItems.isNotEmpty()) {
                TextButton(onClick = onToggleMenu) {
                    Text("•••", color = MetroWhite, fontSize = 18.sp)
                }
            }
        }
    }
}

private val SELF_CLICKABLE_TAGS = setOf(
    "Button",
    "RepeatButton",
    "HyperlinkButton",
    "CheckBox",
    "ToggleButton",
    "ToggleSwitch",
    "RadioButton",
)

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.applyXamlBox(
    node: XamlNodeSnapshot,
    onTap: (Int) -> Unit,
    onHold: (Int) -> Unit = {},
): Modifier {
    var mod = this.padding(
        start = (node.margin.left.coerceAtLeast(0f) * WP_SCALE).dp,
        top = (node.margin.top.coerceAtLeast(0f) * WP_SCALE).dp,
        end = (node.margin.right.coerceAtLeast(0f) * WP_SCALE).dp,
        bottom = (node.margin.bottom.coerceAtLeast(0f) * WP_SCALE).dp,
    )
    if ((node.hasClickHandler || node.hasHoldHandler) && node.tag !in SELF_CLICKABLE_TAGS) {
        mod = mod.combinedClickable(
            enabled = node.isEnabled,
            onClick = { if (node.hasClickHandler) onTap(node.id) },
            onLongClick = if (node.hasHoldHandler) ({ onHold(node.id) }) else null,
        )
    }
    if (node.translateX != 0f || node.translateY != 0f) {
        mod = mod.offset(x = (node.translateX * WP_SCALE).dp, y = (node.translateY * WP_SCALE).dp)
    }
    node.width?.takeIf { it > 0f }?.let { mod = mod.width((it * WP_SCALE).dp) }
    node.height?.takeIf { it > 0f }?.let { mod = mod.height((it * WP_SCALE).dp) }
    if (node.minWidth != null || node.maxWidth != null) {
        mod = mod.widthIn(
            min = ((node.minWidth ?: 0f).coerceAtLeast(0f) * WP_SCALE).dp,
            max = node.maxWidth?.takeIf { it > 0f }?.let { (it * WP_SCALE).dp } ?: androidx.compose.ui.unit.Dp.Unspecified,
        )
    }
    if (node.minHeight != null || node.maxHeight != null) {
        mod = mod.heightIn(
            min = ((node.minHeight ?: 0f).coerceAtLeast(0f) * WP_SCALE).dp,
            max = node.maxHeight?.takeIf { it > 0f }?.let { (it * WP_SCALE).dp } ?: androidx.compose.ui.unit.Dp.Unspecified,
        )
    }
    val boxShape = if (node.cornerRadius > 0f) {
        RoundedCornerShape((node.cornerRadius * WP_SCALE).dp)
    } else {
        RectangleShape
    }
    if (node.opacity < 0.999f) {
        mod = mod.alpha(node.opacity.coerceIn(0f, 1f))
    }
    if (node.cornerRadius > 0f) {
        mod = mod.clip(boxShape)
    }
    node.background?.let { bg ->
        if ((bg.argb ushr 24) != 0L) {
            mod = mod.background(bg.toComposeColor(), boxShape)
        }
    }
    if (node.borderThickness != XamlThickness.Zero && node.borderBrush != null) {
        val stroke = maxOf(node.borderThickness.left, node.borderThickness.top, 1f)
        mod = mod.border((stroke * WP_SCALE).dp, node.borderBrush!!.toComposeColor(), boxShape)
    }
    if (node.padding != XamlThickness.Zero) {
        mod = mod.padding(
            start = (node.padding.left.coerceAtLeast(0f) * WP_SCALE).dp,
            top = (node.padding.top.coerceAtLeast(0f) * WP_SCALE).dp,
            end = (node.padding.right.coerceAtLeast(0f) * WP_SCALE).dp,
            bottom = (node.padding.bottom.coerceAtLeast(0f) * WP_SCALE).dp,
        )
    }
    return mod
}

private fun XamlColor.toComposeColor(): Color = Color(argb.toInt())


private fun hasStarGridOrViewportChild(node: XamlNodeSnapshot, depth: Int = 0): Boolean {
    if (depth > 4) return false
    if (node.tag == "WebBrowser" || node.tag == "WebView") return true
    if (node.tag == "Grid" && node.rowDefinitions.any { it is GridTrackLength.Star }) return true
    return node.children.any { hasStarGridOrViewportChild(it, depth + 1) }
}

private fun XamlNodeSnapshot.toComposeAlignment(): Alignment {
    val h = horizontalAlignment.lowercase()
    val v = verticalAlignment.lowercase()
    return when {
        h == "center" && v == "center" -> Alignment.Center
        h == "right" && v == "center" -> Alignment.CenterEnd
        h == "left" && v == "center" -> Alignment.CenterStart
        h == "center" && v == "bottom" -> Alignment.BottomCenter
        h == "right" && v == "bottom" -> Alignment.BottomEnd
        h == "left" && v == "bottom" -> Alignment.BottomStart
        h == "center" -> Alignment.TopCenter
        h == "right" -> Alignment.TopEnd
        v == "bottom" -> Alignment.BottomStart
        v == "center" -> Alignment.CenterStart
        else -> Alignment.TopStart
    }
}
