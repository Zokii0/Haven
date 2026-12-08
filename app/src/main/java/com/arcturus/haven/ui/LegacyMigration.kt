package com.arcturus.haven.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.UserManager
import androidx.core.content.pm.PackageInfoCompat
import com.arcturus.haven.R
import com.arcturus.haven.util.Utility
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Detects a work profile that is still owned by Haven 0.1.x and points the user to the
 * migration bridge instead of starting a new setup (which would fail while that profile exists).
 */
object LegacyMigration {
    // First version code of the migration bridge (Haven 0.1.6).
    private const val BRIDGE_VERSION_CODE = 10L
    private const val RELEASES_URL = "https://github.com/Kenneth-Cho-InfoSec/Haven/releases"

    fun needsMigration(activity: Activity): Boolean {
        if (legacyVersionCode(activity) == null) return false
        val userManager = activity.getSystemService(UserManager::class.java)
        val hasOtherProfile = userManager.userProfiles.any { it != Process.myUserHandle() }
        return hasOtherProfile && !Utility.isWorkProfileAvailable(activity)
    }

    fun showPrompt(activity: Activity) {
        val version = legacyVersionCode(activity) ?: 0L
        val bridgeInstalled = version >= BRIDGE_VERSION_CODE
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.legacy_migration_title)
            .setMessage(
                if (bridgeInstalled) R.string.legacy_migration_open_bridge
                else R.string.legacy_migration_update_old
            )
            .setPositiveButton(
                if (bridgeInstalled) R.string.legacy_migration_open
                else R.string.legacy_migration_download
            ) { _, _ ->
                val intent = if (bridgeInstalled) {
                    activity.packageManager.getLaunchIntentForPackage(Utility.LEGACY_PACKAGE)
                } else {
                    Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL))
                }
                if (intent != null) {
                    runCatching { activity.startActivity(intent) }
                }
                activity.finish()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> activity.finish() }
            .setOnCancelListener { activity.finish() }
            .show()
    }

    private fun legacyVersionCode(activity: Activity): Long? = try {
        PackageInfoCompat.getLongVersionCode(
            activity.packageManager.getPackageInfo(Utility.LEGACY_PACKAGE, 0)
        )
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }
}
