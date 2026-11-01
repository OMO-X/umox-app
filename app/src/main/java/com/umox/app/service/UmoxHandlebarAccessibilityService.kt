package com.umox.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.umox.app.stream.ScreenCastService

/**
 * Background Accessibility Service untuk menangkap input joystick stang motor OMOWAY (`omo-XX-XX-XX`).
 *
 * ATURAN KETAT:
 * - HANYA me-routing tombol yang berasal dari perangkat Bluetooth OMOWAY (`omo-*`).
 * - Tombol dari Intercom helm (Sena, Cardo, Freedconn, Ejeas, dll) atau tombol fisik HP
 *   TIDAK di-routing (lolos ke sistem / Spotify / pemutar musik).
 */
class UmoxHandlebarAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo?.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        } ?: AccessibilityServiceInfo().apply {
            flags = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        }
        Log.i(TAG, "✔ UmoxHandlebarAccessibilityService aktif & siaga memfilter tombol stang OMOWAY (omo-*).")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        // HANYA tombol dari bluetooth omo-XX-XX-XX yang di-routing!
        if (ScreenCastService.isOmowayJoystick(event)) {
            return ScreenCastService.handleJoystickKeyEvent(event)
        }
        // Intercom atau perangkat lain: loloskan ke pemutar musik / sistem
        return false
    }

    companion object {
        private const val TAG = "UmoxHandlebarAccess"
    }
}
