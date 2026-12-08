package io.github.kennethchoinfosec.haven.migration;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Runs in every profile where this package is installed after it is updated to the bridge.
 * Inside the work profile it registers the cross-profile intent filter that lets the
 * personal profile hand the migration (with the new app's APK paths) to the work profile.
 */
public class PackageReplacedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            MigrationActivity.registerMigrateForwarding(context);
        }
    }
}
