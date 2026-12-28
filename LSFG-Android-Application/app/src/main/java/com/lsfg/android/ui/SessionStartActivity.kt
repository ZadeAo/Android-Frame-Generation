package com.lsfg.android.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.lsfg.android.prefs.LsfgPreferences
import com.lsfg.android.session.SessionActivity

/**
 * Translucent launcher used by the Automatic Overlay flow: starts the in-app virtual display
 * session for the selected target app without requiring any screen-recording consent.
 */
class SessionStartActivity : Activity() {

    companion object {
        private const val TAG = "SessionStart"
        private const val EXTRA_TARGET_PACKAGE = "target_package"

        fun buildIntent(ctx: Context, targetPackage: String): Intent =
            Intent(ctx, SessionStartActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_TARGET_PACKAGE, targetPackage)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = intent.getStringExtra(EXTRA_TARGET_PACKAGE)
        if (target.isNullOrEmpty()) {
            Log.w(TAG, "no target package — finishing")
            finish()
            return
        }
        val prefs = LsfgPreferences(this).load()
        SessionActivity.start(this, target, captureSource = prefs.captureSource)
        finish()
    }
}
