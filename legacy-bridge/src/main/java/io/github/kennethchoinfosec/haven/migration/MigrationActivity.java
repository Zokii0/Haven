package io.github.kennethchoinfosec.haven.migration;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.ApplicationInfo;
import android.content.pm.CrossProfileApps;
import android.content.pm.LauncherApps;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Html;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.github.kennethchoinfosec.haven.R;
import io.github.kennethchoinfosec.haven.receivers.HavenDeviceAdminReceiver;

/**
 * Moves an existing 0.1.x work profile to com.arcturus.haven.
 *
 * <p>Personal profile: checks that the new app is installed and opens this activity inside
 * the work profile. Work profile (where this package is the profile owner): installs the
 * new app into the profile with PackageInstaller if needed and calls
 * {@link DevicePolicyManager#transferOwnership}.</p>
 */
public class MigrationActivity extends Activity {
    private static final String TAG = "HavenMigration";

    static final String TARGET_PACKAGE = "com.arcturus.haven";
    static final String TARGET_ADMIN_RECEIVER = "com.arcturus.haven.receivers.HavenDeviceAdminReceiver";
    static final String TARGET_TRY_START_SERVICE = "com.arcturus.haven.action.TRY_START_SERVICE";
    static final String EXTRA_MIGRATED_FROM = "com.arcturus.haven.extra.MIGRATED_FROM";
    /** Forwarded from the personal profile to the work profile; carries the APK paths. */
    static final String ACTION_MIGRATE = "io.github.kennethchoinfosec.haven.action.MIGRATE";
    static final String EXTRA_TARGET_APKS = "io.github.kennethchoinfosec.haven.extra.TARGET_APKS";
    private static final String LAUNCHER_ALIAS =
            "io.github.kennethchoinfosec.haven.migration.Launcher";
    private static final String MIGRATE_ALIAS =
            "io.github.kennethchoinfosec.haven.migration.MigrateFromPersonal";
    private static final String ACTION_INSTALL_RESULT =
            "io.github.kennethchoinfosec.haven.migration.INSTALL_RESULT";
    private static final String RELEASES_URL =
            "https://github.com/Kenneth-Cho-InfoSec/Haven/releases/latest";

    private DevicePolicyManager mPolicyManager;
    private AlertDialog mDialog;
    private BroadcastReceiver mInstallReceiver;
    // APK paths of the new app, sent by the personal-profile side.
    private String[] mTargetApks;
    // Set once the transfer has been attempted, so that onResume() does not replace the
    // result with a fresh evaluation (starting the new app pauses and resumes us).
    private boolean mShowingResult;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private int mFinishChecks;
    private boolean mWaitingForTransfer;
    private boolean mResumed;
    private boolean mPendingTransfer;
    private boolean mPermissionChecked;
    private boolean mSkipPermissionCheck;
    // Not cleared in onPause(): it watches the permission while Settings is in front.
    private final Handler mPermissionHandler = new Handler(Looper.getMainLooper());
    private static final int REQUEST_INSTALL_PERMISSION = 1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mPolicyManager = getSystemService(DevicePolicyManager.class);
        readTargetApks(getIntent());
        if (!mPolicyManager.isProfileOwnerApp(getPackageName()) && !isInManagedProfile()) {
            preparePersonalProfile(this);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        readTargetApks(intent);
    }

    private void readTargetApks(Intent intent) {
        String[] apks = intent == null ? null : intent.getStringArrayExtra(EXTRA_TARGET_APKS);
        if (apks != null && apks.length > 0) {
            mTargetApks = apks;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        if (mPendingTransfer) {
            mPendingTransfer = false;
            transferProfile();
            return;
        }
        if (mShowingResult) {
            return;
        }
        // Re-evaluate every time, e.g. after the user installed the new app and came back.
        if (mPolicyManager.isProfileOwnerApp(getPackageName())) {
            prepareWorkProfile(this);
            showWorkProfileStep();
        } else if (isInManagedProfile()) {
            showMessage(getString(R.string.migration_already_done));
        } else {
            showPersonalProfileStep();
        }
    }

    @Override
    protected void onPause() {
        mResumed = false;
        // Checks continue in onResume() when the user comes back.
        mHandler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        mHandler.removeCallbacksAndMessages(null);
        mPermissionHandler.removeCallbacksAndMessages(null);
        unregisterInstallReceiver();
        dismissDialog();
        super.onDestroy();
    }

    // ---- Personal profile ----

    private void showPersonalProfileStep() {
        if (mWaitingForTransfer) {
            if (isTargetInstalled() && isMigrationDone()) {
                mWaitingForTransfer = false;
                showFinishStep();
            } else {
                showDialog(new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(R.string.migration_title)
                        .setMessage(R.string.migration_waiting)
                        .setNegativeButton(R.string.migration_close, (d, w) -> finish()));
                mHandler.removeCallbacksAndMessages(null);
                mHandler.postDelayed(this::showPersonalProfileStep, 1000);
            }
            return;
        }
        if (isTargetInstalled() && isMigrationDone()) {
            showFinishStep();
            return;
        }
        if (isTargetInstalled() && isTargetInWorkProfile()) {
            // The profile was just handed over and the new app is still applying its
            // policies. Check again shortly.
            if (mFinishChecks++ < 20) {
                showDialog(new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(R.string.migration_title)
                        .setMessage(R.string.migration_finishing)
                        .setNegativeButton(R.string.migration_close, (d, w) -> finish()));
                mHandler.postDelayed(this::showPersonalProfileStep, 500);
                return;
            }
        }
        if (findWorkProfile() == null) {
            // Nothing to move: this user never set up a work profile with the old Haven (or
            // removed it). Point them to the new Haven and let them remove this app.
            showNoProfileStep();
            return;
        }
        if (!isTargetInstalled()) {
            showDialog(new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(R.string.migration_title)
                    .setMessage(html(R.string.migration_need_new_app))
                    .setPositiveButton(R.string.migration_download, (d, w) -> openReleasesPage())
                    .setNegativeButton(R.string.migration_close, (d, w) -> finish()));
            return;
        }

        UserHandle workProfile = findWorkProfile();
        if (workProfile == null) {
            showNoProfileStep();
            return;
        }

        showDialog(new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.migration_title)
                .setMessage(html(R.string.migration_ready))
                .setPositiveButton(R.string.migration_continue, (d, w) -> openInWorkProfile(workProfile))
                .setNegativeButton(R.string.migration_close, (d, w) -> finish()));
    }

    private void showNoProfileStep() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.migration_title)
                .setMessage(html(isTargetInstalled()
                        ? R.string.migration_no_work_profile
                        : R.string.migration_no_work_profile_get_new))
                .setNegativeButton(R.string.migration_close, (d, w) -> finish());
        if (isTargetInstalled()) {
            // Same as Finish: open the new Haven and offer to uninstall this app.
            builder.setPositiveButton(R.string.migration_finish, (d, w) -> finishMigration());
        } else {
            builder.setPositiveButton(R.string.migration_download, (d, w) -> openReleasesPage());
        }
        showDialog(builder);
    }

    private void showFinishStep() {
        showDialog(new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.migration_title)
                .setMessage(R.string.migration_done)
                .setPositiveButton(R.string.migration_finish, (d, w) -> finishMigration())
                .setNegativeButton(R.string.migration_close, (d, w) -> finish()));
    }

    /** Opens the new Haven and asks the user to uninstall this bridge on top of it. */
    private void finishMigration() {
        List<Intent> intents = new ArrayList<>();
        Intent open = getPackageManager().getLaunchIntentForPackage(TARGET_PACKAGE);
        if (open != null) {
            intents.add(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        intents.add(new Intent(Intent.ACTION_DELETE, Uri.fromParts("package", getPackageName(), null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            startActivities(intents.toArray(new Intent[0]));
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "Cannot finish the migration", e);
        }
        finish();
    }

    /**
     * True once the new Haven manages the work profile: it then registers its cross-profile
     * intent filters, so TRY_START_SERVICE resolves to the system forwarder (the same check
     * the new Haven uses to detect its work profile).
     */
    private boolean isMigrationDone() {
        Intent probe = new Intent(TARGET_TRY_START_SERVICE);
        for (ResolveInfo info : getPackageManager().queryIntentActivities(probe, 0)) {
            if (!TARGET_PACKAGE.equals(info.activityInfo.packageName)
                    && !getPackageName().equals(info.activityInfo.packageName)) {
                return true;
            }
        }
        return false;
    }

    private boolean isTargetInWorkProfile() {
        LauncherApps launcherApps = getSystemService(LauncherApps.class);
        UserManager userManager = getSystemService(UserManager.class);
        for (UserHandle user : userManager.getUserProfiles()) {
            if (user.equals(android.os.Process.myUserHandle())) {
                continue;
            }
            try {
                if (launcherApps.isPackageEnabled(TARGET_PACKAGE, user)) {
                    return true;
                }
            } catch (SecurityException ignored) {
                // Not a profile of this user.
            }
        }
        return false;
    }

    private UserHandle findWorkProfile() {
        CrossProfileApps crossProfileApps = getSystemService(CrossProfileApps.class);
        List<UserHandle> profiles = crossProfileApps.getTargetUserProfiles();
        return profiles.isEmpty() ? null : profiles.get(0);
    }

    private void openInWorkProfile(UserHandle workProfile) {
        UserManager userManager = getSystemService(UserManager.class);
        if (userManager.isQuietModeEnabled(workProfile)) {
            showMessage(getString(R.string.migration_work_paused));
            return;
        }

        // An app in the work profile cannot see packages that are only installed in the
        // personal profile, so send it the APK paths of the new app (like Haven does when it
        // clones an app). This goes through the cross-profile intent filter that the bridge
        // registers inside the work profile.
        Intent forward = buildMigrateForwardIntent();
        if (forward != null) {
            try {
                startActivity(forward);
                // Stay open in the background: Android may not let the work-profile side
                // bring us back once it is done (background activity start limits), so we
                // watch for the end of the move ourselves and show the final step when the
                // user returns here.
                mWaitingForTransfer = true;
                return;
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w(TAG, "Cannot forward the migration intent", e);
            }
        }

        // Fallback: the filter is not registered yet (e.g. the work profile has not run the
        // updated bridge). Opening the bridge inside the profile registers it; the work-profile
        // side then asks the user to come back here and continue again.
        try {
            getSystemService(CrossProfileApps.class).startMainActivity(
                    new ComponentName(getPackageName(), LAUNCHER_ALIAS), workProfile);
            finish();
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "Cannot start migration inside the work profile", e);
            showMessage(getString(R.string.migration_cannot_open_work));
        }
    }

    private Intent buildMigrateForwardIntent() {
        final ApplicationInfo target;
        try {
            target = getPackageManager().getApplicationInfo(TARGET_PACKAGE, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
        List<String> apks = new ArrayList<>();
        apks.add(target.sourceDir);
        if (target.splitSourceDirs != null) {
            apks.addAll(Arrays.asList(target.splitSourceDirs));
        }

        Intent intent = new Intent(ACTION_MIGRATE)
                .addCategory(Intent.CATEGORY_DEFAULT)
                .putExtra(EXTRA_TARGET_APKS, apks.toArray(new String[0]));
        // Pick the system's cross-profile forwarder, not our own copy in this profile.
        List<ResolveInfo> matches = getPackageManager().queryIntentActivities(intent, 0);
        for (ResolveInfo info : matches) {
            if (!getPackageName().equals(info.activityInfo.packageName)) {
                intent.setComponent(new ComponentName(
                        info.activityInfo.packageName, info.activityInfo.name));
                return intent;
            }
        }
        return null;
    }

    /**
     * Work profile (profile owner): accept ACTION_MIGRATE from the personal profile and hide
     * the launcher entry, so the only "Haven migration" icon is the personal-profile one.
     */
    static void prepareWorkProfile(Context context) {
        registerMigrateForwarding(context);
        setAliasEnabled(context, MIGRATE_ALIAS, true);
        setAliasEnabled(context, LAUNCHER_ALIAS, false);
    }

    /**
     * Personal profile: do not handle ACTION_MIGRATE here, so the system forwards it to the
     * work profile instead of offering a chooser with both profiles.
     */
    static void preparePersonalProfile(Context context) {
        setAliasEnabled(context, MIGRATE_ALIAS, false);
    }

    private static void setAliasEnabled(Context context, String alias, boolean enabled) {
        context.getPackageManager().setComponentEnabledSetting(
                new ComponentName(context.getPackageName(), alias),
                enabled ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                        : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);
    }

    /** Lets the personal profile start ACTION_MIGRATE inside this work profile. */
    private static void registerMigrateForwarding(Context context) {
        DevicePolicyManager dpm = context.getSystemService(DevicePolicyManager.class);
        if (!dpm.isProfileOwnerApp(context.getPackageName())) {
            return;
        }
        IntentFilter filter = new IntentFilter(ACTION_MIGRATE);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        try {
            dpm.addCrossProfileIntentFilter(
                    new ComponentName(context, HavenDeviceAdminReceiver.class),
                    // Activities in the managed profile may receive this intent when it is
                    // sent from the parent (personal) profile.
                    filter, DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT);
        } catch (SecurityException e) {
            Log.w(TAG, "Cannot register the migration intent filter", e);
        }
    }

    private void openReleasesPage() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL)));
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "No browser available", e);
        }
    }

    // ---- Work profile (we are the profile owner) ----

    private void showWorkProfileStep() {
        showDialog(new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.migration_title)
                .setMessage(html(R.string.migration_confirm))
                .setPositiveButton(R.string.migration_start, (d, w) -> migrate())
                .setNegativeButton(R.string.migration_close, (d, w) -> finish()));
    }

    private void migrate() {
        mShowingResult = true;
        if (isTargetInstalled()) {
            transferProfile();
        } else {
            installTargetIntoProfile();
        }
    }

    /**
     * Installs the copy of the new app from the personal profile into this work profile.
     *
     * <p>DevicePolicyManager#installExistingPackage() is limited to device owners and
     * affiliated profile owners, so it is not available to an ordinary work profile. Like
     * Haven's own "install into work profile", this streams the APK files of the personal
     * profile's copy into a PackageInstaller session instead.</p>
     */
    private void installTargetIntoProfile() {
        if (!mPermissionChecked && !mSkipPermissionCheck
                && !getPackageManager().canRequestPackageInstalls()) {
            requestInstallPermission();
            return;
        }
        final List<String> apks = new ArrayList<>();
        if (mTargetApks != null) {
            // Sent by the personal-profile side of the bridge.
            if (!areInstalledTargetApks(mTargetApks)) {
                showMessage(getString(R.string.migration_install_failed_detail,
                        "Unexpected APK location"));
                return;
            }
            apks.addAll(Arrays.asList(mTargetApks));
        } else {
            // Without it, the personal profile's copy is usually not visible from here.
            mShowingResult = false;
            showMessage(getString(R.string.migration_open_from_personal));
            return;
        }

        showDialog(new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.migration_title)
                .setMessage(R.string.migration_installing)
                .setCancelable(false));

        new Thread(() -> {
            String error = null;
            try {
                PackageInstaller installer = getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(TARGET_PACKAGE);
                int sessionId = installer.createSession(params);
                try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                    int index = 0;
                    for (String path : apks) {
                        File file = new File(path);
                        try (InputStream in = new FileInputStream(file);
                             OutputStream out = session.openWrite(
                                     "apk" + (index++) + ".apk", 0, file.length())) {
                            byte[] buffer = new byte[64 * 1024];
                            int read;
                            while ((read = in.read(buffer)) != -1) {
                                out.write(buffer, 0, read);
                            }
                            session.fsync(out);
                        }
                    }
                    session.commit(createInstallCallback());
                }
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Installing the new app into the work profile failed", e);
                error = String.valueOf(e.getMessage());
            }
            if (error != null) {
                final String message = error;
                runOnUiThread(() -> showMessage(
                        getString(R.string.migration_install_failed_detail, message)));
            }
        }).start();
    }

    /**
     * Only accept the installed copy of the new app: files under /data/app whose base APK
     * declares com.arcturus.haven. Other apps cannot write there, so a forged intent cannot
     * make us install some other APK as the new profile owner. PackageManager also requires
     * the same signature as the copy already installed in the personal profile.
     */
    private boolean areInstalledTargetApks(String[] paths) {
        try {
            for (String path : paths) {
                if (!new File(path).getCanonicalPath().startsWith("/data/app/")) {
                    return false;
                }
            }
        } catch (IOException e) {
            return false;
        }
        android.content.pm.PackageInfo info =
                getPackageManager().getPackageArchiveInfo(paths[0], 0);
        return info != null && TARGET_PACKAGE.equals(info.packageName);
    }

    /**
     * Opens "Install unknown apps" for this app ourselves, instead of letting the installer do
     * it. Android leaves that settings screen open after the switch is turned on, so we watch
     * for the permission and close the screen (finishActivity) as soon as it is granted.
     */
    private void requestInstallPermission() {
        Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", getPackageName(), null));
        try {
            startActivityForResult(settings, REQUEST_INSTALL_PERMISSION);
        } catch (ActivityNotFoundException e) {
            // Fall back to the installer's own prompt.
            Log.w(TAG, "Cannot open the install permission screen", e);
            mSkipPermissionCheck = true;
            installTargetIntoProfileAfterPermission();
            return;
        }
        mPermissionHandler.removeCallbacksAndMessages(null);
        mPermissionHandler.postDelayed(mPermissionPoll, 500);
    }

    private final Runnable mPermissionPoll = new Runnable() {
        @Override
        public void run() {
            if (getPackageManager().canRequestPackageInstalls()) {
                finishActivity(REQUEST_INSTALL_PERMISSION);
            } else {
                mPermissionHandler.postDelayed(this, 500);
            }
        }
    };

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_INSTALL_PERMISSION) {
            return;
        }
        mPermissionHandler.removeCallbacksAndMessages(null);
        if (getPackageManager().canRequestPackageInstalls()) {
            installTargetIntoProfileAfterPermission();
        } else {
            showMessage(getString(R.string.migration_install_permission_needed));
        }
    }

    private void installTargetIntoProfileAfterPermission() {
        mPermissionChecked = true;
        installTargetIntoProfile();
    }

    private IntentSender createInstallCallback() {
        unregisterInstallReceiver();
        mInstallReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                onInstallResult(intent);
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_INSTALL_RESULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(mInstallReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(mInstallReceiver, filter);
        }
        Intent intent = new Intent(ACTION_INSTALL_RESULT).setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // PackageInstaller fills in the result extras.
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        return PendingIntent.getBroadcast(this, 0, intent, flags).getIntentSender();
    }

    private void onInstallResult(Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            // Not a silent install on this device: let the user confirm it.
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                // Keep the confirmation in this task, so Android returns here afterwards.
                try {
                    startActivity(confirm);
                    return;
                } catch (ActivityNotFoundException | SecurityException e) {
                    Log.w(TAG, "Cannot show the install confirmation", e);
                }
            }
            status = PackageInstaller.STATUS_FAILURE;
        }
        unregisterInstallReceiver();
        if (status == PackageInstaller.STATUS_SUCCESS && isTargetInstalled()) {
            if (mResumed) {
                transferProfile();
            } else {
                // Finish in onResume(): Android does not let a background app open the
                // personal-profile side or start the new app.
                mPendingTransfer = true;
            }
        } else {
            String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Log.w(TAG, "Install into the work profile failed: " + status + " " + message);
            showMessage(getString(R.string.migration_install_failed_detail,
                    String.valueOf(message)));
        }
    }

    private void unregisterInstallReceiver() {
        if (mInstallReceiver != null) {
            try {
                unregisterReceiver(mInstallReceiver);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered.
            }
            mInstallReceiver = null;
        }
    }

    private void transferProfile() {
        ComponentName admin = new ComponentName(this, HavenDeviceAdminReceiver.class);
        ComponentName target = new ComponentName(TARGET_PACKAGE, TARGET_ADMIN_RECEIVER);

        try {
            // The intent filters registered by 0.1.x point to actions that no longer exist
            // in this package. Remove them while we still own the profile; the new app
            // registers its own filters once it becomes the profile owner.
            mPolicyManager.clearCrossProfileIntentFilters(admin);

            PersistableBundle extras = new PersistableBundle();
            extras.putString(EXTRA_MIGRATED_FROM, getPackageName());
            mPolicyManager.transferOwnership(admin, target, extras);
        } catch (IllegalArgumentException e) {
            // Thrown when the target admin does not declare <support-transfer-ownership/>.
            Log.w(TAG, "Target does not accept ownership transfer", e);
            showMessage(getString(R.string.migration_not_supported, String.valueOf(e.getMessage())));
            return;
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "transferOwnership failed", e);
            showMessage(getString(R.string.migration_failed, String.valueOf(e.getMessage())));
            return;
        }

        // Bring the personal-profile side to the front first: it shows the final step
        // (open the new Haven, uninstall this bridge). Do this before starting the new app,
        // because the new app hides this package inside the profile, which ends this process.
        boolean openedPersonal = openPersonalProfile();

        // Start the new app once inside the profile so that it leaves the stopped state and
        // finishes its profile-owner setup even if the TRANSFER_OWNERSHIP_COMPLETE broadcast
        // was not delivered. Its launcher entry hides itself again right away.
        Intent launch = getPackageManager().getLaunchIntentForPackage(TARGET_PACKAGE);
        if (launch != null) {
            try {
                startActivity(launch);
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w(TAG, "Could not start the new app inside the work profile", e);
            }
        }

        // This copy inside the work profile is not needed anymore. A profile owner of an
        // ordinary work profile cannot uninstall silently, and the new Haven usually hides its
        // own launcher activity before it could ask, so ask for it here while we are still in
        // the foreground. The system shows the usual uninstall prompt (with the work badge).
        try {
            startActivity(new Intent(Intent.ACTION_DELETE,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "Cannot ask to uninstall the work-profile copy", e);
        }

        if (openedPersonal) {
            finish();
        } else {
            showMessage(getString(R.string.migration_done));
        }
    }

    private boolean openPersonalProfile() {
        List<UserHandle> targets = getSystemService(CrossProfileApps.class).getTargetUserProfiles();
        if (targets.isEmpty()) {
            return false;
        }
        try {
            getSystemService(CrossProfileApps.class).startMainActivity(
                    new ComponentName(getPackageName(), LAUNCHER_ALIAS), targets.get(0));
            return true;
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "Cannot open the personal profile side", e);
            return false;
        }
    }

    // ---- Helpers ----

    private CharSequence html(int resId) {
        return Html.fromHtml(getString(resId), Html.FROM_HTML_MODE_LEGACY);
    }

    private boolean isTargetInstalled() {
        try {
            getPackageManager().getPackageInfo(TARGET_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private boolean isInManagedProfile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return getSystemService(UserManager.class).isManagedProfile();
        }
        return false;
    }

    private void showMessage(String message) {
        showDialog(new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.migration_title)
                .setMessage(message)
                .setPositiveButton(R.string.migration_close, (d, w) -> finish()));
    }

    private void showDialog(AlertDialog.Builder builder) {
        dismissDialog();
        mDialog = builder
                .setOnCancelListener(d -> finish())
                .show();
    }

    private void dismissDialog() {
        if (mDialog != null) {
            mDialog.setOnCancelListener(null);
            mDialog.dismiss();
            mDialog = null;
        }
    }
}
