package org.cyclingcommons.scout

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Dedicated OAuth callback trampoline (RFC 8252 / AppAuth pattern).
 *
 * Receives `${applicationId}://oauth/callback?...` from Chrome Custom Tabs,
 * clears the Custom Tab from the back stack, and delivers the callback URI
 * to the existing [MainActivity] via `onNewIntent`.
 */
class OAuthRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val forward = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = intent?.data
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(forward)
        finish()
    }
}
