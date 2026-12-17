package org.lumiax.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import org.lumiax.app.importer.LumiaXApp
import org.lumiax.app.importer.LumiaXViewModel
import org.lumiax.app.media.AndroidGuestMediaBackend
import org.lumiax.runtimes.silverlight.host.SilverlightHostRequest

class MainActivity : ComponentActivity() {
    private val viewModel: LumiaXViewModel by viewModels {
        ViewModelFactory(
            container = (application as LumiaXApplication).container,
            openStream = { handle -> contentResolver.openInputStream(Uri.parse(handle)) },
            onHostRequest = ::handleHostRequest,
            mediaBackend = AndroidGuestMediaBackend(cacheDir),
        )
    }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) viewModel.import(uri.toString(), displayName(uri) ?: "package.xap")
        }

    private val photoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            val values = if (uri == null) {
                emptyMap()
            } else {
                mapOf("OriginalFileName" to (displayName(uri) ?: "photo"), "ChosenPhotoUri" to uri.toString())
            }
            viewModel.deliverChooserResult("PhotoChooserTask", values, cancelled = uri == null)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LumiaXApp(viewModel = viewModel, onImport = { importLauncher.launch(arrayOf("*/*")) })
        }
    }

    override fun onPause() {
        super.onPause()
        viewModel.onHostPaused()
    }

    override fun onResume() {
        super.onResume()
        viewModel.onHostResumed()
    }

    /** Phase 7: converts guest launcher/chooser requests into Android intents. */
    private fun handleHostRequest(request: SilverlightHostRequest) {
        when (request.kind) {
            "WebBrowserTask" -> {
                val url = request.values["URL"] ?: request.values["Uri"] ?: return
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    .onFailure { toast("No browser available") }
            }
            "EmailComposeTask" -> {
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    type = "message/rfc822"
                    data = Uri.parse("mailto:")
                    request.values["To"]?.let { putExtra(Intent.EXTRA_EMAIL, arrayOf(it)) }
                    request.values["Subject"]?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
                    request.values["Body"]?.let { putExtra(Intent.EXTRA_TEXT, it) }
                }
                runCatching { startActivity(intent) }.onFailure { toast("No mail app available") }
            }
            "SmsComposeTask" -> {
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("smsto:${request.values["To"].orEmpty()}")
                    request.values["Body"]?.let { putExtra("sms_body", it) }
                }
                runCatching { startActivity(intent) }.onFailure { toast("No messaging app available") }
            }
            "MarketplaceDetailTask" -> {
                val id = request.values["ContentIdentifier"] ?: packageName
                val url = "https://www.windowsphone.com/s?appid=$id"
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    .onFailure { toast("No browser available") }
            }
            "PhotoChooserTask", "CameraCaptureTask" -> photoLauncher.launch("image/*")
            "SavePhoneNumberTask", "SaveEmailAddressTask" -> toast("${request.kind} is not available on Android")
            else -> toast("${request.kind} is not available on Android")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun displayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment
}

class ViewModelFactory(
    private val container: AppContainer,
    private val openStream: (String) -> java.io.InputStream?,
    private val onHostRequest: (SilverlightHostRequest) -> Unit = {},
    private val mediaBackend: org.lumiax.app.media.GuestMediaBackend = org.lumiax.app.media.NoOpGuestMediaBackend(),
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        LumiaXViewModel(
            applications = container.applications,
            inspector = container.inspector,
            compatibility = container.compatibility,
            runtimeManager = container.runtimeManager,
            openStream = openStream,
            onHostRequest = onHostRequest,
            mediaBackend = mediaBackend,
            virtualOs = container.systemEnvironment,
        ) as T
}
