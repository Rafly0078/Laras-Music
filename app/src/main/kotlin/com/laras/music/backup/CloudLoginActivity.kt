// CloudLoginActivity.kt

package com.laras.music.backup

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.laras.music.MainActivity
import com.laras.music.di.CloudBackupEntryPoint
import dagger.hilt.android.EntryPointAccessors

/** where dropbox's and onedrive's login pages send the browser back to; it passes the answer on and brings laras to the front again */
class CloudLoginActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent?.data?.let { redirect ->
            EntryPointAccessors.fromApplication(applicationContext, CloudBackupEntryPoint::class.java)
                .cloudSignIn()
                .handleRedirect(redirect)
        }
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
