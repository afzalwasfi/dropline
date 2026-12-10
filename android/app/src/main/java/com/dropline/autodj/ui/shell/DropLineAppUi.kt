package com.dropline.autodj.ui.shell

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.dropline.autodj.state.DropLineController
import com.dropline.autodj.ui.theme.DropLineTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** Something shared into DropLine from another app (YouTube "Share", a file manager, …). */
sealed interface SharedIn {
    data class Text(val text: String) : SharedIn
    data class Files(val uris: List<Uri>) : SharedIn
}

/**
 * Entry point used by MainActivity: theme + Activity-bound pieces (file picker, notification
 * permission, incoming shares) wrapped around [DropLineRoot].
 */
@Composable
fun DropLineAppUi(controller: DropLineController, shared: Flow<SharedIn>, demoMode: Boolean = false) {
    DropLineTheme {
        val ctx = LocalContext.current
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        val prefs = remember { ctx.getSharedPreferences("dropline_ui", 0) }

        val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (controller.state.value.engine == null) controller.playPause()   // start regardless of the answer
        }
        val playPause = {
            val starting = controller.state.value.engine == null
            if (starting && Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked_notifications", false) &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                prefs.edit().putBoolean("asked_notifications", true).apply()
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else controller.playPause()
        }

        val addFiles: (List<Uri>) -> Unit = { uris ->
            if (uris.isNotEmpty()) {
                for (u in uris) runCatching { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                controller.addLocalFiles(uris.map { it.toString() })
            }
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            addFiles(uris)
            if (uris.isNotEmpty()) scope.launch { snackbar.showSnackbar(if (uris.size == 1) "Adding 1 file to your set…" else "Adding ${uris.size} files to your set…") }
        }

        LaunchedEffect(shared) {
            shared.collect { s ->
                when (s) {
                    is SharedIn.Text -> { controller.addText(s.text); snackbar.showSnackbar("Added from share — preparing it now") }
                    is SharedIn.Files -> { addFiles(s.uris); snackbar.showSnackbar("Adding ${s.uris.size} file${if (s.uris.size == 1) "" else "s"}…") }
                }
            }
        }

        DropLineRoot(
            controller,
            RootActions(playPause = playPause, pickFiles = { picker.launch(arrayOf("audio/*")) }),
            snackbar = snackbar,
            demoBanner = demoMode,
        )
    }
}
