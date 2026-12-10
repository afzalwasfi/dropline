package com.dropline.autodj

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import com.dropline.autodj.state.DropLineController
import com.dropline.autodj.ui.preview.FakeDropLineController
import com.dropline.autodj.ui.shell.DropLineAppUi
import com.dropline.autodj.ui.shell.SharedIn
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class MainActivity : ComponentActivity() {

    /** Shares (YouTube "Share → DropLine", audio files) waiting for the UI; each is delivered once. */
    private val shared = Channel<SharedIn>(Channel.BUFFERED)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val (controller, demo) = resolveController()
        if (savedInstanceState == null) handleShare(intent)
        setContent { DropLineAppUi(controller, shared.receiveAsFlow(), demoMode = demo) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /**
     * The real controller comes from [DropLineApp] (platform layer). FALLBACK only: if it cannot be
     * created, run the UI on the simulated [FakeDropLineController] and show a DEMO banner.
     */
    private fun resolveController(): Pair<DropLineController, Boolean> {
        val real = runCatching { (application as? DropLineApp)?.controller }
            .onFailure { Log.e("DropLine", "DropLineApp.controller failed, using the demo controller", it) }.getOrNull()
        return if (real != null) real to false
        else FakeDropLineController(FakeDropLineController.Scenario.READY, scope = lifecycleScope) to true
    }

    private fun handleShare(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val stream = streamExtra(intent)
                when {
                    !text.isNullOrBlank() && (intent.type?.startsWith("text/") == true || stream == null) -> shared.trySend(SharedIn.Text(text.trim()))
                    stream != null -> shared.trySend(SharedIn.Files(listOf(stream)))
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = streamListExtra(intent)
                if (list.isNotEmpty()) shared.trySend(SharedIn.Files(list))
            }
            else -> return
        }
        intent.action = null   // consumed
    }

    @Suppress("DEPRECATION")
    private fun streamExtra(i: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streamListExtra(i: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()
}
