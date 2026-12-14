# ADeskHost browser viewer and Android logs

## Browser viewer

- Add a separate **Start web server** button. When active, show **Copy viewer URL** and **Stop web server**. Serve the viewer at `https://<phone-wifi-ip>:8443/vnc` on the selected Wi-Fi network. The web viewer works with the native VNC listener off. Stopping either listener ends only its own connections. Wi-Fi loss or an address change stops both.
- Bundle noVNC with the APK and serve it locally. The page asks for a username and connects to this phone’s ADeskHost workspace through a same-origin WebSocket at `/vnc/ws`. It shows when the viewer is waiting for approval, connected, denied, busy, or disconnected. [noVNC documentation](https://novnc.com/noVNC/)
- Show Pan, Zoom out, Zoom in, and Fit beside Keyboard and Disconnect. The viewer starts fitted and zooms up to 300% in 25-point steps. At higher zoom, Pan lets the viewer drag or use the arrow keys to move around the desktop locally. Escape exits Pan. Fit resets zoom and pan.
- Serve HTTPS and secure WebSockets through an embedded Netty listener using the existing ADeskHost certificate authority and a certificate for the phone’s current IP. Document how to trust the exported CA on the viewer device. Limit access to the local subnet and accept WebSocket upgrades only from the viewer page’s origin.
- Share the existing framebuffer, input handling, and approval rules across both listeners. Browser and native clients compete for the same single viewer slot. Use VeNCrypt Plain inside the encrypted WebSocket for the browser’s username, and keep `X509Plain` on native port `5900`. Browser requests use the actual peer IP for the existing one-hour and one-day reconnect rules. Both paths require approval or a valid remembered match before sending frames or accepting input.

## Android logs

- Add a **Logs** screen that keeps the latest 200 timestamped events in memory. Include listener starts and stops, connection attempts, approval outcomes, remembered reconnects, disconnects, and network, TLS, or startup failures. Label connection events **Web** or **VNC**.
- Provide **Clear logs**. Keep logs inside the Android app and omit passwords, usernames, IP addresses, typed text, and raw network data.

## Acceptance

- Build the APK, run Android lint, and keep the existing native VNC tests passing. Add coverage for browser approval, denial, timeout, remembered reconnects, cross-transport contention, listener shutdown, and log redaction.
- On Android 17, open `/vnc` in Chrome on another device on the same Wi-Fi network. Verify certificate trust, approval on the host phone, and remote pointer and keyboard input with native VNC off. Then enable native VNC and confirm that a second viewer sees **Busy** and that stopping either listener leaves the other available.

The accepted [base spec](../SPEC.md) remains the baseline. This follow-up adds a browser transport to the existing desktop, and the one-viewer limit applies across both transports.
