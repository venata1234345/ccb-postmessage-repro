package com.example.ccbrepro

import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsCallback
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession
import androidx.browser.trusted.TrustedWebActivityIntentBuilder

/**
 * Minimal reproduction for crbug.com/533785362 — mirrors the CCB (Chrome<->native) flow and
 * logs of a production Trusted Web Activity host (HomeActivity).
 *
 * Custom Tabs postMessage channel breaks after a FULL document reload on Chrome 150:
 * postMessage() returns -3 (RESULT_FAILURE_MESSAGING_ERROR) forever, even though
 * requestPostMessageChannel() returns true and onMessageChannelReady() fires again.
 * Worked on Chrome 149 (returned 0).
 *
 * Flow:
 *   warmup() -> newSession(callback) -> launch tab on a DAL-verified origin
 *   -> onNavigationEvent(NAVIGATION_FINISHED) -> requestChannelWithRetry() (origin, origin)
 *   -> onMessageChannelReady() -> sendMessageToWeb(TWA_CCB_INITIALIZED) [logs result code]
 *   -> pull-to-refresh / location.reload() (full document reload)
 *   -> requestPostMessageChannel() == true, onMessageChannelReady() fires
 *   -> postMessage() == -3 on every subsequent attempt (bug).
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "CCBRepro"

        private const val RETRY_INTERVAL_MS = 800L
        private const val MAX_RETRY_ATTEMPTS = 5

        // Same "native ready" ping the production host sends on channel-ready.
        private const val CCB_INITIALIZED_EVENT = "{\"eventName\":\"TWA_CCB_INITIALIZED\"}"

        // Page to load in the Custom Tab (re-registers its window "message" listener on every load).
        private val LAUNCH_URL: Uri = Uri.parse("https://venkata-twa-ccb.onrender.com/index.html")

        // Bare origin (scheme://host, NO path) — required for postMessage source/target.
        // Verified via Digital Asset Links (common.use_as_origin).
        private val ORIGIN: Uri = Uri.parse("https://venkata-twa-ccb.onrender.com")
    }

    private var mClient: CustomTabsClient? = null
    private var mSession: CustomTabsSession? = null
    private var connection: CustomTabsServiceConnection? = null

    private var mValidated = false
    private var hasReceivedMessage = false

    private val retryHandler = Handler(Looper.getMainLooper())
    private var attempt = 0

    private lateinit var status: TextView

    // ---- Custom Tabs callback (mirrors HomeActivity.customTabsCallback) ----
    private val customTabsCallback: CustomTabsCallback = object : CustomTabsCallback() {

        override fun onPostMessage(message: String, extras: Bundle?) {
            super.onPostMessage(message, extras)
            if (!hasReceivedMessage) {
                hasReceivedMessage = true
                log("First message received. Retry loop will stop.")
            }
            log("Got message: $message")
            log("CCB \u2190 $message")
        }

        override fun onRelationshipValidationResult(
            relation: Int, requestedOrigin: Uri, result: Boolean, extras: Bundle?
        ) {
            log("Relationship validation: result=$result, relation=$relation, origin=$requestedOrigin")
            mValidated = result
            if (!result) {
                log("Digital Asset Links verification FAILED for origin: $requestedOrigin. " +
                        "Check: 1) assetlinks.json accessible 2) SHA-256 matches signing key 3) package name")
            }
        }

        // Listens for navigation; (re)requests the postMessage channel when one finishes —
        // including after a FULL document reload (pull-to-refresh / location.reload()).
        override fun onNavigationEvent(navigationEvent: Int, extras: Bundle?) {
            log("onNavigationEvent: event=${navName(navigationEvent)}, validated=$mValidated, session=${mSession != null}")
            if (navigationEvent != CustomTabsCallback.NAVIGATION_FINISHED) {
                return
            }
            if (!mValidated) {
                log("Asset Links validation pending \u2014 will still attempt channel request.")
            }
            // Always re-request on NAVIGATION_FINISHED so a reload re-establishes the channel.
            requestChannelWithRetry()
        }

        override fun onMessageChannelReady(extras: Bundle?) {
            log("Message channel ready.")
            sendMessageToWeb(CCB_INITIALIZED_EVENT)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)

        findViewById<Button>(R.id.btnLaunch).setOnClickListener {
            // Fresh session + relaunch — the only known recovery per the bug.
            hasReceivedMessage = false
            bindAndLaunch()
        }
        findViewById<Button>(R.id.btnPing).setOnClickListener {
            sendMessageToWeb("{\"eventName\":\"MANUAL_PING\"}")
        }

        bindAndLaunch()
    }

    /** Binds the Custom Tabs service, warms up, creates a session, launches the tab. */
    private fun bindAndLaunch() {
        val packageName = CustomTabsClient.getPackageName(this, null) ?: run {
            log("Custom Tabs package name not found.")
            return
        }
        log("Using browser package: $packageName")

        connection = object : CustomTabsServiceConnection() {
            override fun onCustomTabsServiceConnected(name: ComponentName, client: CustomTabsClient) {
                mClient = client
                // validateRelationship requires warmup to have been called.
                client.warmup(0L)
                val session = client.newSession(customTabsCallback)
                mSession = session
                if (session == null) {
                    log("Custom Tabs session is null after newSession().")
                    return
                }
                log("Service connected; session created. Launching TWA \u2026")

                // Same launch logic as HomeActivity.launchTwa: TrustedWebActivityIntentBuilder
                // with the additional trusted origin, launched at the target package.
                val builder = TrustedWebActivityIntentBuilder(LAUNCH_URL).apply {
                    setAdditionalTrustedOrigins(listOf(ORIGIN.toString()))
                }
                log("LaunchURL = $LAUNCH_URL, TrustedOrigins = ${listOf(ORIGIN.toString())}")
                val twaIntent = builder.build(session)
                twaIntent.intent.setPackage(packageName)
                startActivity(twaIntent.intent)
                log("TWA launched.")
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                mClient = null
                mSession = null
            }
        }
        CustomTabsClient.bindCustomTabsService(this, packageName, connection!!)
    }

    /** Mirrors HomeActivity.requestChannelWithRetry (Handler-based instead of coroutines). */
    private fun requestChannelWithRetry() {
        val session = mSession ?: run {
            log("PostMessage: Session is null, cannot request channel.")
            return
        }
        // Custom Tabs postMessage expects an ORIGIN (scheme://host[:port]), NOT the full URL.
        val originUri = Uri.Builder()
            .scheme(ORIGIN.scheme)
            .encodedAuthority(ORIGIN.authority)
            .build()
        log("PostMessage: using origin=$originUri (from launchURL=$LAUNCH_URL)")
        attempt = 0
        retryHandler.removeCallbacksAndMessages(null)
        tryRequestChannel(session, originUri)
    }

    private fun tryRequestChannel(session: CustomTabsSession, originUri: Uri) {
        if (hasReceivedMessage) {
            log("PostMessage: Channel established \u2014 message already received. Stopping retries.")
            return
        }
        if (isFinishing || isDestroyed) {
            log("PostMessage: Activity not available. Stopping retries.")
            return
        }
        val result = session.requestPostMessageChannel(originUri, originUri, Bundle())
        log("PostMessage: Attempt ${attempt + 1}/$MAX_RETRY_ATTEMPTS \u2192 result=$result, validated=$mValidated")
        if (result) {
            log("PostMessage: requestPostMessageChannel returned true. Waiting for onMessageChannelReady callback.")
            return
        }
        attempt++
        if (attempt < MAX_RETRY_ATTEMPTS) {
            retryHandler.postDelayed({ tryRequestChannel(session, originUri) }, RETRY_INTERVAL_MS)
        } else {
            log("PostMessage: All $MAX_RETRY_ATTEMPTS attempts FAILED. validated=$mValidated. " +
                    "CCB communication will not work.")
        }
    }

    /** Mirrors HomeActivity.sendMessageToWeb — logs the result code + meaning. */
    private fun sendMessageToWeb(message: String) {
        log("sendMessageToWeb session: $mSession")
        val result = mSession?.postMessage(message, null)
        if (result == null) {
            log("Cannot send message - session is null: $message")
            return
        }
        val meaning = when (result) {
            0 -> "SUCCESS (delivered to validated target origin)"
            -1 -> "FAILURE_DISALLOWED (origin not validated / channel not ready)"
            -2 -> "FAILURE_REMOTE_ERROR"
            -3 -> "FAILURE_MESSAGING_ERROR"
            else -> "UNKNOWN($result)"
        }
        log("Sent message to web: result=$result [$meaning] msg=$message")
    }

    private fun navName(e: Int) = when (e) {
        CustomTabsCallback.NAVIGATION_STARTED -> "NAVIGATION_STARTED(1)"
        CustomTabsCallback.NAVIGATION_FINISHED -> "NAVIGATION_FINISHED(2)"
        CustomTabsCallback.NAVIGATION_FAILED -> "NAVIGATION_FAILED(3)"
        CustomTabsCallback.NAVIGATION_ABORTED -> "NAVIGATION_ABORTED(4)"
        CustomTabsCallback.TAB_SHOWN -> "TAB_SHOWN(5)"
        CustomTabsCallback.TAB_HIDDEN -> "TAB_HIDDEN(6)"
        else -> "EVENT($e)"
    }

    private fun log(msg: String) {
        Log.d(TAG, msg)
        runOnUiThread { status.append("$msg\n") }
    }

    override fun onDestroy() {
        super.onDestroy()
        retryHandler.removeCallbacksAndMessages(null)
        connection?.let { runCatching { unbindService(it) } }
    }
}
