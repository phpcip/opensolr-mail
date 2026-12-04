package com.opensolr.mail

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.TextView
import com.opensolr.mail.data.Transfer

/**
 * Runs in its own process: waits for the app to be closed, puts a staged import in place of the app's data, then
 * starts the app on it. Nothing of the app is open here, so no file is replaced under a running app.
 */
class RestoreActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private var waited = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = getString(R.string.import_applying)
            gravity = Gravity.CENTER
            textSize = 18f
            setTextColor(0xFFF1F5F9.toInt())
            setBackgroundColor(0xFF111111.toInt())
        })
        handler.post(::waitForApp)
    }

    private fun waitForApp() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val appRunning = am.runningAppProcesses?.any { it.processName == packageName } == true
        // the app ends itself right after starting this; a few seconds at most
        if (appRunning && waited < 100) {
            waited++
            handler.postDelayed(::waitForApp, 100)
            return
        }
        Thread {
            val error = runCatching { Transfer.applyStaged(applicationContext) }.exceptionOrNull()
            handler.post {
                if (error != null) {
                    (window.decorView.findViewById<android.view.View>(android.R.id.content) as? android.view.ViewGroup)
                        ?.getChildAt(0)?.let { (it as? TextView)?.text = getString(R.string.import_failed, error.message ?: error.javaClass.simpleName) }
                    return@post
                }
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
                Runtime.getRuntime().exit(0)
            }
        }.start()
    }

    companion object {
        /** True in the process this activity runs in: the app sets nothing up there. */
        fun isRestoreProcess(): Boolean = Application.getProcessName().endsWith(":restore")

        private object Application {
            fun getProcessName(): String =
                if (android.os.Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName()
                else runCatching { java.io.File("/proc/self/cmdline").readText().trim('\u0000', ' ') }.getOrDefault("")
        }
    }
}
