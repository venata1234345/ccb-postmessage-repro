package com.example.ccbrepro

import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsCallback
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession

/**
 * Minimal reproduction for crbug.com/533785362
 *
 * Custom Tabs postMessage channel breaks after a FULL document reload on Chrome 150:
 * postMessage() returns -3 (RESULT_FAILURE_MESSAGING_ERROR) forever, even though
 * requestPostMessageChannel() returns true and onMessageChannelReady() fires again.
 * Worked on Chrome 149 (returned 0).
 *
 * Flow:
 *   warmup() -> newSession(callback) -> launch tab on a DAL-verified origin
 *   -> onNavigationEvent(NAVIGATION_FINISHED) -> requestPostMessageChannel(origin, origin)
 *   -> onMessageChannelReady() -> postMessage() == 0 (works)
 *   -> pull-to-refresh / location.reload() in the page (full document reload)
 *   -> requestPostMessageChannel() == true, onMessageChannelReady() fires
 *   -> postMessage() == -3 on every subsequent attempt (bug).
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "CCBRepro"

        // Bare origin (scheme://host) verified via Digital Asset Links (common.use_as_origin).
        // The page served here re-registers its window "message" listener on every load.
        private val ORIGIN: Uri = Uri.parse("https://venkata-twa-ccb.onrender.com")

        // Prefer stable Chrome; fall back to the default Custom Tabs provider.
        private const val CHROME_PACKAGE = "com.android.chrome"
    }

    private var client: CustomTabsClient? = null
    private var session: CustomTabsSession? = null
    private var connection: CustomTabsServiceConnection? = null
    private var channelReadyCount = 0

    private lateinit var status: TextView

    private val callback = object : CustomTabsCallback() {
        override fun onRelationshipValidationResult(
            relation: Int, requestedOrigin: Uri, result: Boolean, extras: Bundle?
        ) {
            log("onRelationshipValidationResult: origin=$requestedOrigin validated=$result")
        }

        override fun onNavigationEvent(navigationEvent: Int, extras: Bundle?) {
            log("onNavigationEvent: ${navName(navigationEvent)}")
            // Re-request the channel whenever a navigation finishes (incl. after a full reload).
            if (navigationEvent == NAVIGATION_FINISHED) {
                val ok = session?.requestPostMessageChannel(ORIGIN, ORIGIN, Bundle())
                log("requestPostMessageChannel -> $ok")
            }
        }

        override fun onMessageChannelReady(extras: Bundle?) {
            channelReadyCount++
            val result = session?.postMessage("{\"type\":\"ping\",\"n\":$channelReadyCount}", null)
            log("onMessageChannelReady #$channelReadyCount -> postMessage result=$result ${meaning(result)}")
        }

        override fun onPostMessage(message: String, extras: Bundle?) {
            log("onPostMessage (from web): $message")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)

        findViewById<Button>(R.id.btnLaunch).setOnClickListener { bindAndLaunch() }
        findViewById<Button>(R.id.btnPing).setOnClickListener {
            val result = session?.postMessage("{\"type\":\"manual-ping\"}", null)
            log("manual postMessage result=$result ${meaning(result)}")
        }

        bindAndLaunch()
    }

    private fun bindAndLaunch() {
        val pkg = CustomTabsClient.getPackageName(this, listOf(CHROME_PACKAGE))
            ?: CustomTabsClient.getPackageName(this, null)
            ?: CHROME_PACKAGE
        log("Using browser package: $pkg")

        connection = object : CustomTabsServiceConnection() {
            override fun onCustomTabsServiceConnected(name: ComponentName, c: CustomTabsClient) {
                client = c
                // validateRelationship requires warmup to have been called.
                c.warmup(0L)
                session = c.newSession(callback)
                log("Service connected; session created. Launching Custom Tab…")
                val intent = CustomTabsIntent.Builder(session).build()
                intent.launchUrl(this@MainActivity, ORIGIN)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                client = null
                session = null
            }
        }
        CustomTabsClient.bindCustomTabsService(this, pkg, connection!!)
    }

    private fun meaning(r: Int?) = when (r) {
        0 -> "SUCCESS"
        -1 -> "FAILURE_DISALLOWED"
        -2 -> "FAILURE_REMOTE_ERROR"
        -3 -> "FAILURE_MESSAGING_ERROR"
        null -> "(session null)"
        else -> "UNKNOWN($r)"
    }

    private fun navName(e: Int) = when (e) {
        NAVIGATION_STARTED -> "NAVIGATION_STARTED(1)"
        NAVIGATION_FINISHED -> "NAVIGATION_FINISHED(2)"
        NAVIGATION_FAILED -> "NAVIGATION_FAILED(3)"
        NAVIGATION_ABORTED -> "NAVIGATION_ABORTED(4)"
        TAB_SHOWN -> "TAB_SHOWN(5)"
        TAB_HIDDEN -> "TAB_HIDDEN(6)"
        else -> "EVENT($e)"
    }

    private fun log(msg: String) {
        Log.d(TAG, msg)
        runOnUiThread { status.append("$msg\n") }
    }

    override fun onDestroy() {
        super.onDestroy()
        connection?.let { runCatching { unbindService(it) } }
    }
}
