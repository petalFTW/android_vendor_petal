# wear-compat handoff (2026-12-03)

Read `README.md` first. This file covers where things stand and how to continue on another machine.

## Physical OnePlus Watch 2 account-copy update (2026-12-05)

This is separate from the Android watch-profile handoff below. Phone logs from 22:12 and 22:17 show the physical watch completing UKEY2, receiving the account-start message after phone confirmation, then sending `secondDeviceAuthPayload.fidoMessage`. The earlier bootstrap timeout is no longer the last observed stage.

The reference Wear GMS `DirectTransferChannel` and `Ctap2Reader` exchange raw CTAP2 bytes over that payload: a command byte with CBOR where applicable, and a status byte with CBOR on successful replies. In `~/Desktop/GmsCore`, `WearBootstrapSession` routes these messages to `WearDirectTransferCtap` after confirmation. Physical-watch logs at 22:53 confirm `GetInfo` and its reply, followed by `GetAssertion`. The 23:03 build validates the assertion request and checks microG's local screen-lock credentials for `google.com` and the selected account's registered user handle. An eligible key signs the challenge only after biometric confirmation. The build is installed; this path has not yet been verified with a new watch attempt.

The reference source's account-bound assertion path looks up a CryptAuth key handle for `fido:android_software_key`; the existing `device_key` and `authzen` enrollment does not establish that a Google-accepted FIDO credential is available. The remaining milestones are a user-verified assertion from an eligible credential for the selected account and confirmation that the watch actually added the account.

For this hardware workflow, build and install each microG change on the connected PLR110, then verify the package update. The first CTAP2 build was installed as `/tmp/opencode/petal-gms-wear-ctap.apk` on 2026-12-05 at 22:52 (phone time).

## What the zip contains

| Path in zip | Goes to | Notes |
| --- | --- | --- |
| `wear-compat/` | `/android/vendor/petal/wear-compat/` | Whole project; build dirs dropped |
| `GmsCore/…` | `~/Desktop/GmsCore/…` (same relative paths) | Every microG file changed or added for this, copied over the top of the tree |
| `device/oneplus/macanc/petal_macanc.mk` | same path under `/android` | Adds the `inherit-product` line for `vendor/petal/wear-compat/wear-compat.mk` |
| `prebuilt/gms.apk` | `/android/vendor/petal/apps/PetalServices/prebuilt/microg/gms.apk` | Unsigned microG build including these changes |
| `rig/` | scratch | Patched emulator `services.jar`, system stub, profile overlay APK, and the microG fake-signature cert |
| `memory/wear-compat-2in1.md` | `~/.claude/projects/-android/memory/` | Claude's running notes; add a line to MEMORY.md |

Signing keys are **not** included. Use `vendor/petal-priv/keys/platform.*` on the other machine
(the phone's microG is signed with that platform key, SHA-256 `3a7f40e6…`).

## Phone state (OnePlus PLR110, macanc, user build)

- microG is the build from this work (adb-installed update, platform key).
- `PetalWatch` versionCode 2 is adb-installed and platform-signed, but gets no privileged permissions,
  because Android 15+ allowlists signature permissions only for preinstalled apps.
- The watch profile is user 10 "Watch" (managed type), created by `rig/phone-setup.sh` (now with `user_setup_complete=1`).
- The link is up on both sides, confirmed in logcat.
- Google Wallet's wear build is installed in the watch. The phone Wallet is **not** installed in user 0, so the two aren't paired.
- Undo everything with `rig/phone-setup.sh SERIAL --undo`, then uninstall `org.petalos.wearcompat.launcher`.

## Open items, in priority order

1. **Account handoff to the watch.** The watch profile has no Google accounts because accounts are per user. A real watch
   gets them from the phone at pairing. Plan: in microG, the watch's `LocalPeerLink` asks the phone's hub (a
   new transaction such as `TX_ACCOUNTS`, same-app and profile-group checked like `TX_HELLO`) for the
   `com.google` accounts and their master tokens, then creates them with `AccountManager.addAccountExplicitly`
   on the watch side. Offer it once from the Watch app ("Use your phone's Google account on the watch"),
   never silently. The `ADD_ACCOUNTS` stand-in (`WatchAccountsActivity`) covers manual sign-in for now.
2. **Wear system intents.** Wear apps call Wear OS home and system UI directly (`ADD_ACCOUNTS` is handled now).
   Collect more from real apps (`com.google.android.clockwork.*` and `com.google.android.wearable.*` actions) and stub them in the Watch app.
3. **In-app install prompt** (adb-installed builds): verified on the phone with Wallet after setting
   `user_setup_complete`. The remove-app prompt path hasn't been exercised yet.
4. **ROM build** (`petal_macanc.mk` already inherits `wear-compat.mk`): Watch becomes a privileged system app,
   installs are silent, and the `org.petalos.profile.WATCH` type is available. Validate with `m nothing`, then build. The custom
   profile type was verified on an Android 15 emulator only. Its badge labels and colors are mandatory, or system_server crashes at boot.
5. **Launcher.** Stock launchers don't list apps from a custom-type profile. The Watch app is the watch home.
   Optionally teach petal's Launcher3 fork to show the watch profile as a tab.
6. **Wallet cards.** Blocked on microG TapAndPay tokenization (see `GmsCore/WALLET_TOKENIZATION_RESUME.md`).
   The identity side already works: the watch Wallet passes microG's first-party checks.

## Rebuilding the emulator rig

The rig (`petal_2in1_phone`, Android 15 google_apis x86_64) was built like this:

1. Create the AVD with no `-read-only` flag, boot it with `-writable-system`, then run `adb root` and `adb remount` and reboot.
2. Push `rig/services.patched.jar` to `/system/framework/services.jar` and delete `/system/framework/oat/x86_64/services.*`.
   That jar is the stock jar with a new **first** `classes.dex` holding a patched `ComputerEngine` plus
   `PetalSigSpoof`. Don't round-trip the whole dex through smali, because it breaks `invoke-custom`.
3. Remove `/product/priv-app/PrebuiltGmsCore`, `/system_ext/priv-app/GoogleServicesFramework`,
   `/product/app/LicenseChecker` and `/product/etc/permissions/split-permissions-google.xml`.
4. Push `rig/gms-stub.apk` to `/product/app/PetalMicroG/PetalMicroG.apk` (it has to be a system app for
   forceQueryable), reboot, then `rig/deploy-microg.sh SERIAL` (installs the full microG as an update).
   Install the companion (vending) the same way.
5. Optional ROM-like bits: `rig/PetalWatchProfileOverlay.apk` goes to `/product/overlay`, the wear lib jar and xml from
   `out/petal-wear-compat.zip` go in too, and the Watch app goes to `/product/priv-app/PetalWatch` with its privapp xml.
6. On the rig, `INTERACT_ACROSS_USERS` must be granted per user to microG (`pm grant --user N`).

Run the probe with `am start --user N -n org.petalos.wearprobe/.ProbeActivity --es op all` and grep `PROBE_RESULT`.
