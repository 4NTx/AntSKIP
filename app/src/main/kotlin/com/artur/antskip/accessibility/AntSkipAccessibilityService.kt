package com.artur.antskip.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.artur.antskip.R
import com.artur.antskip.data.PreferenceStore
import com.artur.antskip.domain.SkipAction
import com.artur.antskip.domain.StreamingProvider
import com.artur.antskip.matcher.SkipMatcher
import com.artur.antskip.tile.AutoSkipTileService

class AntSkipAccessibilityService : AccessibilityService() {
    private val preferences by lazy { PreferenceStore(this) }
    private val matcher by lazy { SkipMatcher(preferences) }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var lastClickAtMillis = 0L
    private var lastTargetSignature: String? = null
    private var lastSameTargetClickAtMillis = 0L
    private var sameTargetAttempts = 0
    private var lastAttemptWasGesture = false
    private var activeProviderPackage: String? = null
    private var recheckScheduled = false

    private val recheckRunnable = Runnable {
        recheckScheduled = false
        val pkg = activeProviderPackage ?: return@Runnable
        val provider = StreamingProvider.fromPackageName(pkg) ?: return@Runnable
        if (!preferences.isAutomationEnabled || !preferences.isProviderEnabled(provider)) return@Runnable
        processCurrentWindows(provider)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.notificationTimeout = SERVICE_NOTIFICATION_TIMEOUT_MS
        info.packageNames = StreamingProvider.allSupportedPackages().toTypedArray()
        info.flags = info.flags or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        serviceInfo = info
        preferences.appendDiagnosticLog("Serviço de acessibilidade ativo e pronto")
        AutoSkipTileService.requestUpdate(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        recheckScheduled = false
        if (instance == this) {
            instance = null
        }
        preferences.appendDiagnosticLog("Serviço de acessibilidade desativado")
        AutoSkipTileService.requestUpdate(this)
    }

    fun lockScreen(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            performGlobalAction(GLOBAL_ACTION_HOME)
        }

    fun disableService(): Boolean =
        try {
            disableSelf()
            true
        } catch (_: Exception) {
            false
        }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val eventPackage = event?.packageName?.toString().orEmpty()
        var provider = StreamingProvider.fromPackageName(eventPackage)

        // PERFORMANCE: If event is from another app, return immediately without touching IPC!
        if (provider == null) {
            if (eventPackage.isNotBlank()) return
            val root = rootInActiveWindow ?: return
            val rootPackage = root.packageName?.toString().orEmpty()
            provider = StreamingProvider.fromPackageName(rootPackage) ?: return
        }

        activeProviderPackage = provider.packageName

        if (!preferences.isAutomationEnabled || !preferences.isProviderEnabled(provider)) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        val elapsedSinceLastClick = now - lastClickAtMillis
        if (elapsedSinceLastClick < CLICK_COOLDOWN_MS) {
            scheduleRecheck(CLICK_COOLDOWN_MS - elapsedSinceLastClick + RECHECK_BUFFER_MS)
            return
        }

        processCurrentWindows(provider)
    }

    private fun processCurrentWindows(provider: StreamingProvider) {
        val now = SystemClock.elapsedRealtime()
        val activeRoot = rootInActiveWindow ?: return
        val activePackage = activeRoot.packageName?.toString().orEmpty()
        if (activePackage.isNotBlank() && StreamingProvider.fromPackageName(activePackage) != provider) {
            return
        }

        val match = findTargetAcrossWindows(activeRoot, provider)
        if (match == null) {
            if (lastTargetSignature != null && now - lastSameTargetClickAtMillis >= CLICK_COOLDOWN_MS) {
                lastTargetSignature = null
                sameTargetAttempts = 0
                lastAttemptWasGesture = false
            }
            return
        }

        val signature = buildTargetSignature(provider, match)
        if (signature != lastTargetSignature) {
            sameTargetAttempts = 0
            lastAttemptWasGesture = false
        } else {
            val elapsedSameTarget = now - lastSameTargetClickAtMillis
            if (sameTargetAttempts >= MAX_SAME_TARGET_ATTEMPTS) {
                if (elapsedSameTarget < SAME_TARGET_STUCK_COOLDOWN_MS) return
                sameTargetAttempts = 0
                lastAttemptWasGesture = false
            } else if (elapsedSameTarget < CLICK_COOLDOWN_MS) {
                scheduleRecheck(CLICK_COOLDOWN_MS - elapsedSameTarget + RECHECK_BUFFER_MS)
                return
            }
        }

        val forceGestureRetry = sameTargetAttempts >= 1 && !lastAttemptWasGesture && canUseGestureFallback(match)
        val standardClicked = if (forceGestureRetry) {
            false
        } else {
            match.targets.any { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        }
        val gestureClicked = !standardClicked && canUseGestureFallback(match) && tapBounds(provider, match.action, match.gestureBounds)
        val success = standardClicked || gestureClicked

        if (success) {
            lastClickAtMillis = now
            lastTargetSignature = signature
            lastSameTargetClickAtMillis = now
            sameTargetAttempts++
            lastAttemptWasGesture = gestureClicked

            if (sameTargetAttempts == 1) {
                preferences.appendDiagnosticLog("PULOU ${match.action.label} no ${provider.label} ('${match.matchedText}')")
                showSkipToast(match.action)
            } else {
                preferences.appendDiagnosticLog("Reenviou toque por gesto em ${match.action.label} no ${provider.label} ('${match.matchedText}')")
            }

            if (sameTargetAttempts < MAX_SAME_TARGET_ATTEMPTS || gestureClicked) {
                scheduleRecheck(RECHECK_DELAY_MS)
            }
        } else if (match.targets.isNotEmpty() || canUseGestureFallback(match)) {
            preferences.appendDiagnosticLog("Falha ao tocar em: ${match.action.label} no ${provider.label} ('${match.matchedText}')")
        }
    }

    private fun findTargetAcrossWindows(activeRoot: AccessibilityNodeInfo, provider: StreamingProvider): SkipMatcher.MatchResult? {
        matcher.findTarget(activeRoot, provider)?.let { return it }
        val appWindows = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return null

        for (window in appWindows) {
            val windowRoot = window.root ?: continue
            if (windowRoot == activeRoot) continue
            val pkg = windowRoot.packageName?.toString().orEmpty()
            if (StreamingProvider.fromPackageName(pkg) != provider) continue
            matcher.findTarget(windowRoot, provider)?.let { return it }
        }
        return null
    }

    private fun scheduleRecheck(delayMs: Long) {
        if (recheckScheduled) return
        recheckScheduled = true
        mainHandler.postDelayed(recheckRunnable, maxOf(100L, delayMs))
    }

    private fun buildTargetSignature(provider: StreamingProvider, match: SkipMatcher.MatchResult): String =
        "${provider.name}|${match.action.name}|${match.matchedText}|${match.gestureBounds.flattenToString()}"

    override fun onInterrupt() = Unit

    private fun showSkipToast(action: SkipAction) {
        if (!preferences.isToastNotificationEnabled) return
        val messageRes = when (action) {
            SkipAction.INTRO -> R.string.toast_skipping_intro
            SkipAction.RECAP -> R.string.toast_skipping_recap
            SkipAction.CREDITS -> R.string.toast_skipping_credits
            SkipAction.NEXT_EPISODE -> R.string.toast_skipping_next_episode
        }
        mainHandler.post {
            Toast.makeText(this, getString(messageRes), Toast.LENGTH_SHORT).show()
        }
    }

    private fun canUseGestureFallback(match: SkipMatcher.MatchResult): Boolean =
        !match.gestureBounds.isEmpty && match.gestureBounds.width() > 10 && match.gestureBounds.height() > 10

    private fun tapBounds(provider: StreamingProvider, action: SkipAction, bounds: Rect): Boolean {
        val gestureBuilder = GestureDescription.Builder()
        gestureBuilder.addStroke(
            GestureDescription.StrokeDescription(
                tapPath(bounds.exactCenterX(), bounds.exactCenterY()),
                0L,
                GESTURE_TAP_DURATION_MS,
            ),
        )
        return dispatchGesture(gestureBuilder.build(), null, null)
    }

    private fun tapPath(x: Float, y: Float): Path =
        Path().apply { moveTo(x, y) }

    companion object {
        var instance: AntSkipAccessibilityService? = null
            private set

        private const val SERVICE_NOTIFICATION_TIMEOUT_MS = 100L
        private const val CLICK_COOLDOWN_MS = 1_500L
        private const val RECHECK_DELAY_MS = 2_200L
        private const val RECHECK_BUFFER_MS = 120L
        private const val MAX_SAME_TARGET_ATTEMPTS = 2
        private const val SAME_TARGET_STUCK_COOLDOWN_MS = 12_000L
        private const val GESTURE_TAP_DURATION_MS = 60L
    }
}
