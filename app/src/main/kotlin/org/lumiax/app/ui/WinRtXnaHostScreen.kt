package org.lumiax.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.lumiax.runtimes.winrt.xaml.WinRtControl
import org.lumiax.runtimes.xna.input.TouchLocationState

data class WinRtHostSnapshot(
    val title: String,
    val applicationId: String,
    val activationMode: String,
    val lifecycleState: String,
    val activationSucceeded: Boolean,
    val hresultHex: String,
    val errorDetail: String?,
    val winMdCount: Int,
    val inProcessServerCount: Int,
    val currentPageType: String?,
    val canGoBack: Boolean,
    val rootControl: WinRtControl?,
    val diagnostics: List<String>,
    val revision: Long = 0L,
)

data class XnaHostSnapshot(
    val title: String,
    val frameworkName: String,
    val isRunning: Boolean,
    val isMixedMode: Boolean,
    val backBufferWidth: Int,
    val backBufferHeight: Int,
    val pixels: IntArray,
    val presentCount: Long,
    val drawCallCount: Long,
    val loadedManagedAssemblies: List<String>,
    val loadedNativeDependencies: List<String>,
    val activeTouchCount: Int,
    val diagnostics: List<String>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is XnaHostSnapshot) return false
        return title == other.title &&
            frameworkName == other.frameworkName &&
            isRunning == other.isRunning &&
            isMixedMode == other.isMixedMode &&
            backBufferWidth == other.backBufferWidth &&
            backBufferHeight == other.backBufferHeight &&
            presentCount == other.presentCount &&
            drawCallCount == other.drawCallCount &&
            activeTouchCount == other.activeTouchCount &&
            diagnostics == other.diagnostics
    }

    override fun hashCode(): Int {
        var result = title.hashCode()
        result = 31 * result + presentCount.hashCode()
        result = 31 * result + drawCallCount.hashCode()
        result = 31 * result + activeTouchCount
        return result
    }
}

@Composable
fun WinRtHostScreen(
    snapshot: WinRtHostSnapshot,
    padding: PaddingValues,
    onControlClick: (WinRtControl) -> Unit,
    onControlTextChange: (WinRtControl, String) -> Unit,
    onControlToggle: (WinRtControl, Boolean) -> Unit,
    onBack: () -> Unit,
    onExit: () -> Unit,
) {
    var showDiagnostics by remember { mutableStateOf(!snapshot.activationSucceeded || snapshot.rootControl == null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF101216))
            .padding(padding),
    ) {
        HostTopBar(
            title = snapshot.title,
            subtitle = snapshot.currentPageType ?: "WinRT 8.1 (${snapshot.activationMode})",
            infoCount = snapshot.diagnostics.size,
            showBack = true,
            onBack = onBack,
            onToggleInfo = { showDiagnostics = !showDiagnostics },
            onExit = onExit,
        )

        if (showDiagnostics) {
            Surface(
                color = Color(0xFF1B1F27),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "WinRT 8.1 Runtime Diagnostics",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color(0xFF6BA8FF),
                        )
                        TextButton(onClick = { showDiagnostics = false }) {
                            Text("Hide", color = Color(0xFFB0B8C5))
                        }
                    }
                    Text(
                        "State: ${snapshot.lifecycleState} • Mode: ${snapshot.activationMode} • HR: ${snapshot.hresultHex}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFE0E6F0),
                    )
                    Text(
                        "AppId: ${snapshot.applicationId} • WinMD: ${snapshot.winMdCount} • InProcessServers: ${snapshot.inProcessServerCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB0B8C5),
                    )
                    if (!snapshot.errorDetail.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            snapshot.errorDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFF8A80),
                        )
                    }
                    if (snapshot.diagnostics.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        for (line in snapshot.diagnostics.take(8)) {
                            Text(
                                "• $line",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFC8D0DC),
                            )
                        }
                    }
                }
            }
        }

        val root = snapshot.rootControl
        if (root != null) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RenderWinRtControl(
                    control = root,
                    revision = snapshot.revision,
                    onClick = onControlClick,
                    onTextChange = onControlTextChange,
                    onToggle = onControlToggle,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (snapshot.activationSucceeded) "WinRT Session Active" else "WinRT Activation Incomplete",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        snapshot.errorDetail
                            ?: "No WinRT XAML page tree was loaded for this package (${snapshot.activationMode}).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFB0B8C5),
                    )
                }
            }
        }
    }
}

@Composable
private fun RenderWinRtControl(
    control: WinRtControl,
    revision: Long,
    onClick: (WinRtControl) -> Unit,
    onTextChange: (WinRtControl, String) -> Unit,
    onToggle: (WinRtControl, Boolean) -> Unit,
) {
    // Reference revision to ensure Compose reads updated properties on interaction
    @Suppress("UNUSED_VARIABLE")
    val rev = revision

    val textValue = control.getProperty("Text")?.toString()
        ?: control.getProperty("Content")?.toString()
        ?: control.getProperty("Header")?.toString()
        ?: control.getProperty("Label")?.toString()
        ?: ""

    when (control.typeName) {
        "TextBlock" -> {
            if (textValue.isNotEmpty()) {
                Text(
                    text = textValue,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White,
                )
            }
        }
        "Button", "AppBarButton", "HyperlinkButton" -> {
            Button(onClick = { onClick(control) }) {
                Text(textValue.ifBlank { control.name ?: control.typeName })
            }
        }
        "TextBox", "PasswordBox" -> {
            val current = control.getProperty("Text")?.toString() ?: ""
            OutlinedTextField(
                value = current,
                onValueChange = { onTextChange(control, it) },
                label = { Text(control.getProperty("Header")?.toString() ?: control.name ?: control.typeName) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        "ToggleSwitch", "CheckBox" -> {
            val checked = (control.getProperty("IsOn") as? Boolean)
                ?: (control.getProperty("IsChecked") as? Boolean)
                ?: false
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    textValue.ifBlank { control.name ?: control.typeName },
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White,
                )
                Switch(
                    checked = checked,
                    onCheckedChange = { onToggle(control, it) },
                )
            }
        }
        "ProgressRing" -> {
            CircularProgressIndicator()
        }
        "CommandBar" -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1F242D))
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (child in control.children) {
                    RenderWinRtControl(child, revision, onClick, onTextChange, onToggle)
                }
            }
        }
        else -> {
            val orientation = control.getProperty("Orientation")?.toString()
            if (control.typeName == "StackPanel" && orientation.equals("Horizontal", ignoreCase = true)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (child in control.children) {
                        RenderWinRtControl(child, revision, onClick, onTextChange, onToggle)
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (control.children.isEmpty() && textValue.isNotEmpty()) {
                        Text(
                            text = textValue,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFE0E6F0),
                        )
                    }
                    for (child in control.children) {
                        RenderWinRtControl(child, revision, onClick, onTextChange, onToggle)
                    }
                }
            }
        }
    }
}

@Composable
fun XnaHostScreen(
    snapshot: XnaHostSnapshot,
    padding: PaddingValues,
    onTouch: (id: Int, state: TouchLocationState, x: Float, y: Float) -> Unit,
    onBack: () -> Unit,
    onExit: () -> Unit,
) {
    var showDiagnostics by remember { mutableStateOf(false) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    val frameBitmap = remember(snapshot.presentCount, snapshot.backBufferWidth, snapshot.backBufferHeight) {
        val w = snapshot.backBufferWidth.coerceAtLeast(1)
        val h = snapshot.backBufferHeight.coerceAtLeast(1)
        val expected = w * h
        val src = if (snapshot.pixels.size == expected) snapshot.pixels else IntArray(expected) { 0xFF6495ED.toInt() }
        Bitmap.createBitmap(src, w, h, Bitmap.Config.ARGB_8888)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(padding),
    ) {
        HostTopBar(
            title = snapshot.title,
            subtitle = "${snapshot.frameworkName} • ${snapshot.backBufferWidth}x${snapshot.backBufferHeight} • Frames: ${snapshot.presentCount}",
            infoCount = snapshot.diagnostics.size,
            showBack = true,
            onBack = onBack,
            onToggleInfo = { showDiagnostics = !showDiagnostics },
            onExit = onExit,
        )

        if (showDiagnostics) {
            Surface(
                color = Color(0xFF1B1F27),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "XNA 4.0 Runtime Diagnostics",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color(0xFF66E0A3),
                        )
                        TextButton(onClick = { showDiagnostics = false }) {
                            Text("Hide", color = Color(0xFFB0B8C5))
                        }
                    }
                    Text(
                        "Running: ${snapshot.isRunning} • Mixed SL+XNA: ${snapshot.isMixedMode} • DrawCalls: ${snapshot.drawCallCount} • Touches: ${snapshot.activeTouchCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFE0E6F0),
                    )
                    Text(
                        "Managed CIL (${snapshot.loadedManagedAssemblies.size}): ${snapshot.loadedManagedAssemblies.take(5).joinToString(", ").ifEmpty { "None" }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB0B8C5),
                        fontFamily = FontFamily.Monospace,
                    )
                    if (snapshot.loadedNativeDependencies.isNotEmpty()) {
                        Text(
                            "Native ARM (${snapshot.loadedNativeDependencies.size}): ${snapshot.loadedNativeDependencies.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFB0B8C5),
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    if (snapshot.diagnostics.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        for (line in snapshot.diagnostics.take(8)) {
                            Text(
                                "• $line",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFC8D0DC),
                            )
                        }
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(8.dp),
            contentAlignment = Alignment.Center,
        ) {
            val aspect = snapshot.backBufferWidth.toFloat() / snapshot.backBufferHeight.coerceAtLeast(1).toFloat()
            Image(
                bitmap = frameBitmap.asImageBitmap(),
                contentDescription = "XNA GraphicsDevice backbuffer",
                contentScale = ContentScale.FillBounds,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspect)
                    .border(1.dp, Color(0xFF2B3240))
                    .onSizeChanged { viewportSize = it }
                    .pointerInput(snapshot.backBufferWidth, snapshot.backBufferHeight) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val toBackBuffer: (Float, Float) -> Pair<Float, Float> = { px, py ->
                                val vw = viewportSize.width.coerceAtLeast(1).toFloat()
                                val vh = viewportSize.height.coerceAtLeast(1).toFloat()
                                val bx = (px / vw * snapshot.backBufferWidth).coerceIn(0f, snapshot.backBufferWidth.toFloat())
                                val by = (py / vh * snapshot.backBufferHeight).coerceIn(0f, snapshot.backBufferHeight.toFloat())
                                bx to by
                            }
                            val (dx, dy) = toBackBuffer(down.position.x, down.position.y)
                            onTouch(down.id.value.toInt(), TouchLocationState.PRESSED, dx, dy)
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val (mx, my) = toBackBuffer(change.position.x, change.position.y)
                                if (event.type == PointerEventType.Release || !change.pressed) {
                                    onTouch(down.id.value.toInt(), TouchLocationState.RELEASED, mx, my)
                                    break
                                } else {
                                    onTouch(down.id.value.toInt(), TouchLocationState.MOVED, mx, my)
                                }
                            }
                        }
                    },
            )
        }
    }
}

@Composable
private fun HostTopBar(
    title: String,
    subtitle: String,
    infoCount: Int,
    showBack: Boolean,
    onBack: () -> Unit,
    onToggleInfo: () -> Unit,
    onExit: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF14181F))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            TextButton(onClick = onBack) {
                Text("←", color = Color.White)
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Color.White)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Color(0xFF9EA8B8))
        }
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onToggleInfo) {
            Text("Info ($infoCount)", color = Color(0xFF6BA8FF))
        }
        TextButton(onClick = onExit) {
            Text("Exit", color = Color.White)
        }
    }
    HorizontalDivider(color = Color(0xFF252B36))
}
