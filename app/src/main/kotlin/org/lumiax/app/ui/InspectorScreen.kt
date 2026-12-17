package org.lumiax.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.material3.Surface
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.lumiax.app.importer.Inspection
import org.lumiax.app.importer.LumiaXUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InspectorScreen(
    state: LumiaXUiState,
    padding: PaddingValues,
    onInstall: () -> Unit,
    onLaunch: () -> Unit,
    onRunLab: () -> Unit = {},
    onUninstall: () -> Unit,
    onClose: () -> Unit,
) {
    val inspection = state.inspection ?: return

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding),
    ) {
        TopAppBar(
            title = { Text("Package Inspector") },
            actions = {
                TextButton(onClick = onClose) { Text("Close") }
            },
        )
        if (state.busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(20.dp),
        ) {
            item { Header(inspection) }
            item {
                val info = inspection.info
                InspectorRow("Format:", info.format.displayName)
                InspectorRow("Application:", info.identity.title)
                InspectorRow("Architecture:", info.architecture.displayName)
                InspectorRow("Framework:", info.framework.displayName)
                InspectorRow(
                    "Dependencies:",
                    info.dependencies.all.joinToString(", ").ifEmpty { "None declared" },
                )
                InspectorRow(
                    "Referenced:",
                    info.dependencies.referencedAssemblies.joinToString(", ").ifEmpty { "None read" },
                )
                InspectorRow("Compatibility:", inspection.compatibility)
            }
            item {
                val info = inspection.info
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                InspectorRow("Version:", info.identity.version)
                InspectorRow("Publisher:", info.identity.publisher)
                InspectorRow("Product ID:", info.identity.productId)
                InspectorRow("Entry point:", info.entryPoint ?: "Not declared")
                InspectorRow("Capabilities:", info.capabilities.joinToString(", ").ifEmpty { "None declared" })
                InspectorRow(
                    "Binaries:",
                    info.nativeBinaries.joinToString(", ") {
                        val kind = if (it.isManaged) "managed" else it.machine.name.lowercase()
                        "${it.path} ($kind)"
                    }.ifEmpty { "None found" },
                )
                InspectorRow("Files:", info.fileCount.toString())
            }
            if (inspection.requirements.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(12.dp))
                    Text("Requirements", style = MaterialTheme.typography.titleSmall)
                    for (requirement in inspection.requirements) {
                        Text(
                            requirement,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
            if (inspection.info.problems.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(12.dp))
                    Text("Inspection notes", style = MaterialTheme.typography.titleSmall)
                    for (problem in inspection.info.problems) {
                        Text(
                            problem,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
            item {
                Spacer(Modifier.height(20.dp))
                Text(
                    if (inspection.canRun) {
                        "Experimental ${inspection.info.framework.displayName} host (LumiaX 0.6.5-dev) can launch this package."
                    } else {
                        "This package requires a runtime layer that is not implemented in LumiaX 0.6.5-dev yet."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row {
                    if (inspection.installed) {
                        if (inspection.canRun) {
                            Button(onClick = onLaunch, enabled = !state.busy) { Text("Launch") }
                            Spacer(Modifier.width(8.dp))
                        }
                        OutlinedButton(onClick = onRunLab, enabled = !state.busy) { Text("Run Lab") }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = onUninstall, enabled = !state.busy) { Text("Uninstall") }
                    } else if (inspection.info.isWindowsPhonePackage) {
                        Button(onClick = onInstall, enabled = !state.busy) { Text("Install") }
                    }
                }
                val labReport = state.labReport
                if (!labReport.isNullOrBlank()) {
                    val context = LocalContext.current
                    var copied by remember(labReport) { mutableStateOf(false) }
                    Spacer(Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Compatibility Lab Report", style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("LumiaX Compatibility Lab Report", labReport))
                                copied = true
                                Toast.makeText(context, "Compatibility report copied", Toast.LENGTH_SHORT).show()
                            },
                        ) {
                            Text(if (copied) "Copied" else "Copy Report")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        SelectionContainer {
                            Text(
                                text = labReport,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun Header(inspection: Inspection) {
    val icon = inspection.icon
    val bitmap = remember(icon) { icon?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "Application icon",
                modifier = Modifier.size(56.dp),
            )
            Spacer(Modifier.width(16.dp))
        }
        Text(inspection.info.identity.title, style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
private fun InspectorRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(140.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}
