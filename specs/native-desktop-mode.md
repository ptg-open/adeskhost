# Native Android desktop mode

This follow-up supersedes the launcher and display behavior in the [external Android desktop spec](external-android-desktop.md). The [base spec](../SPEC.md) remains the original baseline.

## Viewer experience

After approval on the Android device, a browser or VNC viewer opens the same Android extended desktop experience as a wired monitor in desktop mode. Android supplies the secondary home, taskbar, installed app launches, and window controls. The phone retains its own display and focus while the viewer uses the desktop. The existing username and source IP approval choices, viewer slot, and separate listener controls apply to both transports.

## Desktop startup and teardown

- The Shizuku service creates a trusted secondary display using Android 17 content-mode switching. A disposable staging surface receives and discards all startup frames.
- The service checks that the display can host tasks and that Android’s Window Manager recognizes it as eligible for desktop mode. It accepts an already visible system secondary home or requests the resolved system launcher in the verified package on that display. The launcher must be visible in the secondary home task on that exact display before the service attaches the live surface.
- The viewer completes authentication only once that live surface produces its first eligible frame. Startup failures distinguish unavailable desktop mode, a missing system launcher, a launcher on another display, and a launcher timeout. The host reports the reason and releases the slot.
- Live capture and remote input target the allocated desktop. Display removal, loss of native desktop eligibility, or a switch to mirroring ends the viewer session and releases the display. Disconnecting the viewer, stopping hosting, or losing Shizuku also releases the display.

Android controls eligibility, desktop decoration, and app windowing. ADeskHost requires a device build that supports native desktop mode on virtual displays. [AOSP desktop windowing](https://source.android.com/docs/core/display/desktop-windowing)

## Hardware acceptance

Record the Pixel model and Android build number. Compare the browser and VNC desktops with ADeskCast in **Native desktop** mode or the phone’s extended desktop on a wired monitor.

1. Connect through each transport after local approval. Verify that the first visible content belongs to the secondary desktop and that the system launcher, taskbar, and window controls match the reference.
2. Use the taskbar to open two window-capable apps. Move, resize, and switch between their windows. Verify pointer and keyboard input, then use a separate app on the phone while the remote windows and focus stay on the desktop.
3. Turn on screen mirroring or revoke desktop access and verify the session closes without displaying the phone. Restore desktop mode and reconnect. Disconnect the viewer and verify the desktop and its windows close.
