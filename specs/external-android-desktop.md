# ADeskHost external Android desktop

## Desktop and setup

- Replace the app-owned test panel from the base spec with an ADeskHost launcher on its own 1280 × 720 Android display. Show installed apps from the current Android user’s launcher. Open supported apps in Android-managed freeform windows. Leave protected content under Android’s capture rules.
- Target the Pixel 8 on Android 17. Use Shizuku started with wireless debugging and grant ADeskHost access on the phone. Report missing setup, display or launcher failures, and apps that Android cannot open on the secondary display. [Shizuku setup guide](https://shizuku.rikka.app/guide/setup/)
- Start a fresh display after each viewer is approved or matches a remembered approval. Send the first frame after Android has drawn the launcher on the selected secondary display. Capture only that display and route remote keyboard and pointer input to its display ID.

## Viewer behavior

- Keep the browser and native VNC listeners and their shared single-viewer limit. Either listener can serve the Android desktop with the other listener off.
- Release the display and held input when the viewer disconnects, its listener stops, Wi-Fi changes, the display is removed, or the Shizuku helper disconnects. Record lifecycle outcomes in the Android logs without including app names, typed text, or screen data.

## Acceptance

- Keep the existing VNC and browser tests passing. Verify first-frame gating, rejection of non-session display IDs, launcher startup failure, and cleanup when the viewer or helper disconnects.
- On a Pixel 8 running Android 17, test both the browser and TigerVNC. Launch two installed apps, such as Files and Chrome. Move and resize both windows, switch focus, and type in an app. Use another app on the phone throughout the session and confirm that remote input and captured frames belong only to the separate desktop.
- Verify that Shizuku loss, closing the viewer, and stopping a listener leave the phone usable and allow a new session after the cause is resolved.

This follow-up supersedes the test workspace and its setup from the [base spec](../SPEC.md). The [browser viewer and logs spec](web-viewer-and-logs.md) defines the existing transports and approval flow.
