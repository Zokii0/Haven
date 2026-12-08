package io.github.kennethchoinfosec.haven.migration;

import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.UserManager;

/**
 * Runs in every profile where this package is installed after it is updated to the bridge.
 * Inside the work profile it registers the cross-profile intent filter that lets the
 * personal profile hand the migration (with the new app's APK paths) to the work profile,
 * and hides the work-profile launcher entry. In the personal profile it makes sure the
 * migration intent is forwarded instead of being handled locally.
 */
public class PackageReplacedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            return;
        }
        DevicePolicyManager dpm = context.getSystemService(DevicePolicyManager.class);
        if (dpm.isProfileOwnerApp(context.getPackageName())) {
            MigrationActivity.prepareWorkProfile(context);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && !context.getSystemService(UserManager.class).isManagedProfile()) {
            MigrationActivity.preparePersonalProfile(context);
        }
    }
}
