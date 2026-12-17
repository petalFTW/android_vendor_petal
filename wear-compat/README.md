# petalOS Wear Compat: phone + watch 2-in-1

Wear OS apps run on the phone, and their Data Layer calls to the "phone companion" are answered by the
real phone app on the same device. The watch is a **profile** on the phone whose microG acts as the watch
node; the phone user's microG is the phone node. They speak the normal Wear wire protocol over a
same-app cross-user Binder pipe, so no sockets are involved and no other app can pose as the watch.

## Pieces

| Piece | Where | Job |
| --- | --- | --- |
| microG wearable | `~/Desktop/GmsCore/play-services-wearable` (+ 3 hooks in base/core/auth) | node link, request/reply, capabilities, channels, aliasing |
| Watch app (`org.petalos.wearcompat.launcher`) | `app/` | creates the watch profile, repacks + installs wear apps, watch home |
| Watch profile type `org.petalos.profile.WATCH` | `overlay-profile/` (static RRO) | starts with the phone, shares its lock, badged |
| `com.google.android.wearable` stub lib | `runtime/`, `rom/` | lets wear apps that require it install |
| Repacker (host) | `repack/petal_wear_repack.py` | same rewrite the app does on-device |
| Probe | `probe/` | 8-step Data Layer test, Google's real client lib |

**Why repack:** a wear apk and its phone twin share one package name, and Android keeps one APK per package
device-wide. The watch copy becomes `<pkg>.petalwear`; microG treats it as `<pkg>` on the wire and as the
original developer for signature, Google first-party checks and token requests. That alias is trusted only
if the Watch app installed it; the Watch app first checks that the wear apk is signed by the same key as the
installed phone app, then stores the original signer inside the re-signed apk.

## Status (2026-12-03, emulator rig, A15)

- Probe 16/16 in both directions: nodes, capabilities, `sendRequest`, failure propagation, messages, data
  items, 300 KB assets, 200 KB ChannelClient streams.
- Simple Time Tracker 1.62 (unmodified phone app plus wear app installed through the Watch app): the watch lists the phone's
  activities, starting an activity on the watch starts tracking on the phone, and the phone pushes updates back.
- Google Wallet (wear): installs, pairs by signature, now passes microG first-party checks, and asks to
  "add a Google account to your watch". Adding cards needs microG TapAndPay tokenization, which isn't done yet.
  This is the same blocker as phone Wallet on microG (`WALLET_TOKENIZATION_RESUME.md`).
- Works without the ROM pieces as well: the Watch app falls back to a managed profile named "Watch", and the repacker
  marks the wear lib optional when the device lacks it (verified on the rig).
- Bugs fixed in microG along the way: the node protocol jar was dead at runtime (Wire 1.6 vs 6.4.6),
  messages were never delivered to path-filtered listener services (`//` URI), app listeners leaked across
  packages, connected nodes had `isNearby=false`, a null payload crashed Kotlin apps, the freezer stalled
  replies, and capabilities for apps installed after boot were never published.

## Install on macanc today (no ROM build)

`out/macanc/` is signed with the petal platform key, the same key as the installed microG:

```sh
adb install -r out/macanc/PetalMicroG-wear.apk
adb install out/macanc/PetalWatch.apk
```

On a build without the ROM pieces, Watch is adb-installed and Android 15+ gives it no privileged
permissions, so run `rig/phone-setup.sh SERIAL` once (it creates the watch profile and grants what shell
can grant; `--undo` removes it). App installs then show the system install prompt instead of being silent.
After that, open **Watch**, then **Add watch app** and pick a wear APK or a
`.apks`/`.apkm`/`.xapk` bundle. The phone app with the same package must already be installed for the two to pair.

## ROM

`device/oneplus/macanc/petal_macanc.mk` inherits `wear-compat.mk` (PetalWatch, PetalWatchProfileOverlay,
petal-wear-compat). `vendor/petal/apps/PetalServices/prebuilt/microg/gms.apk` holds the new unsigned microG
(the old one is backed up in `~/petal-backups/microg-prebuilt-2026-11-12`). Not built yet. The profile-type
RRO crashes system_server at boot if its badge labels or colors go missing. Don't drop the type once watch users exist.

## Rig

The `petal_2in1_phone` AVD (port 5560) has a patched `services.jar` signature spoof, microG and the companion as stub
system apps updated from data, and a privileged Watch app. Redeploy microG with `rig/deploy-microg.sh SERIAL`. The probe runs from
`am start --user N -n org.petalos.wearprobe/.ProbeActivity --es op all` and logs `PROBE_RESULT` lines.
