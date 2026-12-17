package org.lumiax.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.lumiax.app.importer.LumiaXUiState
import org.lumiax.apps.InstalledApplication

@Composable
fun HomeScreen(
    state: LumiaXUiState,
    padding: PaddingValues,
    onImport: () -> Unit,
    onOpen: (InstalledApplication) -> Unit,
    onLaunch: (InstalledApplication) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(20.dp),
    ) {
        Text("LumiaX", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Windows Phone 8.1 compatibility environment (0.6.5-dev)",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        Text("Installed Applications", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        if (state.applications.isEmpty()) {
            Text(
                "No applications installed.",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(state.applications, key = { it.productId }) { application ->
                    InstalledApplicationRow(
                        application = application,
                        busy = state.busy,
                        onOpen = onOpen,
                        onLaunch = onLaunch,
                    )
                    HorizontalDivider()
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onImport,
            enabled = !state.busy,
            modifier = Modifier.semantics { contentDescription = "Import Package" },
        ) {
            Text("+ Import Package")
        }
        if (state.busy) {
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun InstalledApplicationRow(
    application: InstalledApplication,
    busy: Boolean,
    onOpen: (InstalledApplication) -> Unit,
    onLaunch: (InstalledApplication) -> Unit,
) {
    val isLaunchable = application.framework.contains("Silverlight", ignoreCase = true) ||
        application.framework.contains("WinRT", ignoreCase = true) ||
        application.framework.contains("Windows Runtime", ignoreCase = true) ||
        application.framework.contains("XNA", ignoreCase = true)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen(application) }
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(application.title, style = MaterialTheme.typography.bodyLarge)
            Text(
                listOf(application.framework, application.architecture, application.version)
                    .filter { it.isNotBlank() }
                    .joinToString(" - "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        FilledTonalButton(
            onClick = { onLaunch(application) },
            enabled = !busy,
            modifier = Modifier.semantics {
                contentDescription = if (isLaunchable) "Launch" else "Try launch"
            },
        ) {
            Text(if (isLaunchable) "Launch" else "Try launch")
        }
    }
}
