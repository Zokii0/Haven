# Moving a 0.1.x work profile to Haven 1.0

Haven 1.0 uses a new application ID (`com.arcturus.haven`). Installing it does not
update `io.github.kennethchoinfosec.haven` 0.1.x, and the existing work profile stays
owned by the old package. Without a migration path, users have to delete the work
profile, losing every app and its data, before they can use isolation in 1.0.

The `legacy-bridge` module builds a small 0.1.6 APK under the old application ID. It
updates the existing 0.1.x installation in place and hands the work profile over to
`com.arcturus.haven` with `DevicePolicyManager.transferOwnership()` (API 28+).

## How it works

1. The user installs `com.arcturus.haven` in the personal profile and does **not**
   set up isolation in it.
2. The user updates the old Haven to the 0.1.6 bridge ("Haven migration"). The update
   applies to the copy in the personal profile and to the profile-owner copy inside the
   work profile. The device admin receiver keeps its 0.1.x class name, so the bridge
   stays the profile owner. After the update (`MY_PACKAGE_REPLACED`), the work-profile
   copy registers a cross-profile intent filter for `ACTION_MIGRATE` and hides its own
   launcher entry, so users only see one "Haven migration" icon.
3. Opening Haven migration in the personal profile checks that the new app is installed.
   "Continue in work profile" sends `ACTION_MIGRATE` to the work profile with the APK
   paths of the new app as extras. An app inside the work profile cannot see a package
   that is only installed in the personal profile, so the paths have to come from the
   personal side (Haven does the same when it clones apps).
4. Inside the work profile, the bridge:
   - installs `com.arcturus.haven` into the profile by streaming those APKs into a
     `PackageInstaller` session (only APKs under `/data/app` that declare
     `com.arcturus.haven` are accepted). `installExistingPackage()` is not an option: it
     is limited to device owners and affiliated profile owners. Android asks the user to
     allow installs from "Haven migration" and to confirm the install, as it does when
     Haven installs apps into the work profile,
   - clears the 0.1.x cross-profile intent filters,
   - calls `transferOwnership()` to `com.arcturus.haven/.receivers.HavenDeviceAdminReceiver`,
   - starts the new app once inside the profile.
5. `com.arcturus.haven` declares `<support-transfer-ownership/>`. In
   `onTransferOwnershipComplete()`, and again when it is started inside the profile,
   it applies the same policies as a freshly provisioned profile and hides its
   launcher entry.
6. In the personal profile, `MainActivity` checks `Utility.isWorkProfileAvailable()`
   before starting the setup wizard, so the transferred profile is picked up instead of
   provisioning a new one.

After the transfer, the work-profile side opens the personal-profile side of the bridge,
which shows a Finish button: it opens the new Haven and asks the user to uninstall the
bridge from the personal profile. Right after the transfer, the bridge's copy inside the work
profile asks to uninstall itself (system prompt with the work badge), because a profile owner
of an ordinary work profile cannot uninstall silently. The new Haven also offers this when it
is started inside the profile. If the prompt is dismissed, the copy can be uninstalled later
from the work app list.

If the new Haven is opened before the migration, it detects the old package and the existing
work profile (`LegacyMigration`) and points the user to Haven migration instead of starting a
setup that would fail.

Apps, app data, frozen state and user restrictions in the profile are kept. Settings,
freeze lists and launcher shortcuts from 0.1.x are not carried over. After the move,
the user uninstalls Haven migration from the personal profile; its copy in the work
profile can be uninstalled from the new Haven's work app list.

## Releasing the bridge

The bridge must be signed with the same key as the published 0.1.5 APK (certificate
SHA-256 `3f041588698bcd386a9f9bc0ab06ef0cf6b32f226e1cb53510a48bbb3f6cfef5`). Android
refuses the in-place update otherwise.

Create `release/legacy-keystore.properties` (ignored by Git):

```properties
storeFile=haven-legacy-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Then build and verify:

```sh
./gradlew :legacy-bridge:assembleRelease
scripts/print-apk-certificate.sh legacy-bridge/build/outputs/apk/release/legacy-bridge-release.apk
```

If 0.1.x was also distributed through an F-Droid repository, publish the bridge there
under the same application ID so those users receive it as a normal update.

## Testing

1. Install the 0.1.5 release APK and set up a work profile with a few apps.
2. Install a `com.arcturus.haven` build that contains `<support-transfer-ownership/>`.
3. Install the bridge over 0.1.5 (`adb install -r`), open it and follow the prompts.
4. Check that `adb shell dumpsys device_policy` lists `com.arcturus.haven` as the
   profile owner, the work apps still have their data, and the new Haven in the
   personal profile opens its app list without starting setup.
