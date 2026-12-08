package com.publabs.bigspender

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.publabs.bigspender.ingest.ShareIntentParser
import com.publabs.bigspender.ui.BigSpenderRoot
import com.publabs.bigspender.ui.appContainer
import com.publabs.bigspender.ui.importing.ShareImport
import com.publabs.bigspender.ui.theme.BigSpenderTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Only a fresh launch handles its share intent. A recreated activity (rotation, or the
        // process restored after being killed) is handed the same intent again together with
        // saved state, and importing it a second time would duplicate the batch.
        if (savedInstanceState == null) handleShare(intent)
        setContent {
            BigSpenderTheme {
                BigSpenderRoot()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    /**
     * Screenshots, PDFs and CSV exports shared from another app or opened with Big Spender: the
     * import starts at once in the app scope (the read permission that comes with the intent does
     * not outlive this task) and the Import tab is shown.
     */
    private fun handleShare(intent: Intent?) {
        if (intent == null || !ShareIntentParser.isShare(intent)) return
        // Reopened from the recents list: the share was dealt with when it first arrived.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        ShareImport.handle(appContainer, ShareIntentParser.parse(intent, contentResolver))
    }
}
