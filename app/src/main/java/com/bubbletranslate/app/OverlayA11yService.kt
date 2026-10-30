package com.bubbletranslate.app

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Optional. Its only job is to let us add a TYPE_ACCESSIBILITY_OVERLAY window: Android treats those as
 * trusted, so translation boxes can be 100% opaque while your swipes still reach the reader app.
 * It never reads screen content.
 */
class OverlayA11yService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: OverlayA11yService? = null
            private set
        @Volatile
        var onChange: (() -> Unit)? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        onChange?.invoke()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        onChange?.invoke()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        onChange?.invoke()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
