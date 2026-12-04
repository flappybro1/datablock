# App Blocker

A no-root Android firewall. Pick apps (e.g. games) and cut them off from **Wi-Fi**, **mobile data**, or both.
Blocked apps behave as if the phone is offline (so they can't load ads); every other app is unaffected.

## How it works
Uses Android's `VpnService` as a local firewall — nothing is sent to any server.
Only the apps you block are routed into the VPN (`addAllowedApplication`); every packet they send is
immediately refused (TCP reset / ICMP unreachable, DNS included), so they fail fast instead of hanging.
Apps you don't block never touch the VPN. Rules switch automatically when you move between Wi-Fi and mobile.

## Build & install
**Android Studio:** open this folder → *Build › Build APK(s)* → install `app/build/outputs/apk/…` on your phone.

**Command line** (Android SDK installed, `ANDROID_HOME` set): `./gradlew assembleRelease`
→ `app/build/outputs/apk/release/app-release.apk` (signed with the debug key, ready to sideload).

**No computer setup:** push this folder to a GitHub repo; the included workflow builds the APK — download it from the
run's *Artifacts*.

## Use
1. Open App Blocker, tick **Block Wi-Fi** / **Block Mobile** for each game (tap a row to toggle both).
2. Flip the switch at the top and accept Android's VPN prompt.
3. Optional: ⋮ → *Always-on VPN settings* → enable App Blocker so it survives reboots.

Notes: Android allows only one VPN at a time, so this can't run alongside another VPN app.
Games that require being online to start at all won't launch while blocked — untick them to play online.
