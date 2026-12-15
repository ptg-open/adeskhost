# Desktop resolution

The Android host offers **720p (1280 × 720)** and **1080p (1920 × 1080)** for browser and native VNC sessions. The phone saves one choice for both viewers and defaults to 720p.

ADeskHost reads the setting after approval or a remembered match, when it creates the desktop. To apply a different preset, reconnect the viewer. Either listener can keep running. Both presets use 160 dpi and a 16:9 aspect ratio.

If Android cannot start the display at the selected size, the session reports the startup error and frees the viewer slot. The phone keeps the chosen preset so the host can retry or select the other size.

## Verify on Android

- With both listeners running, switch from 720p to 1080p and back. Reconnect in Chrome and TigerVNC and check the reported desktop size each time.
- At both sizes, verify clicks and drags at the right and bottom edges. Test browser fit, pan, and zoom and test pointer tracking in TigerVNC.
- Open two resizable apps from the Android launcher. Scroll, move, and resize the windows at each resolution and check that both desktops stay responsive.
