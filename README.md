# ShiftLedger Focus — Android Companion APK

Works directly with **ShiftLedger.exe v2.0.0** over your local Wi-Fi (`http://<PC-IP>:45792/phone-focus?token=...`).

## How it solves Screen Lock vs. Unlock
- **Locking the phone screen:** Keeps running via an Android Foreground Service (`FocusGuardService`) + `PARTIAL_WAKE_LOCK`, sending heartbeats every 4 seconds so your PC shift stays **active**.
- **Unlocking the phone (`ACTION_USER_PRESENT`)** or **leaving the app while unlocked:** Immediately sends a violation to `ShiftLedger.exe`, pausing/clocking out the PC shift and requiring a **fresh QR scan**.

## How to build the `.apk`
Option A (No local SDK needed — GitHub Actions):
1. Upload this `android-focus-companion` folder to a GitHub repo.
2. Open the **Actions** tab and run **Build ShiftLedger Focus APK**.
3. Download `ShiftLedgerFocus-apk` (`app-debug.apk`) and install on your Android phones.

Option B (Android Studio on Windows):
1. Open `android-focus-companion` in Android Studio.
2. Click **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**.
