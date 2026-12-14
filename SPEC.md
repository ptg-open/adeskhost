# ADeskHost Base Spec

## Goal

ADeskHost runs on an Android device and serves a separate, interactive desktop over VNC. After the person at the Android device approves a connection, the remote user can see the workspace and control it with a mouse and keyboard while the phone remains independently usable.

## First release

- **Workspace.** Show an app-owned desktop with a launcher grid and a shortcut row inspired by A Desk Cast. Include a built-in panel that opens from a tile and accepts typed text, so the first release demonstrates display, pointer, and keyboard behavior end to end. Reserve additional workspace tools and protocols for follow-up specs. [A Desk Cast launcher](../adeskcast/app/src/main/java/dev/adeskcast/DesktopActivity.kt)
- **Hosting.** The Android user explicitly starts hosting on a trusted Wi-Fi LAN. Show the connection address, pending request, and active viewer on the phone. Support one viewer at a time. Provide **Disconnect** for the current viewer and **Stop hosting** to close the connection and listener.
- **VNC.** Use TigerVNC Viewer as the first compatibility target, with VeNCrypt `X509Plain` and TLS server verification. The viewer sends a username. If it requires a password, any placeholder is accepted and discarded without storing or logging it. Require approval before sending workspace pixels or accepting input. [TigerVNC viewer documentation](https://tigervnc.org/doc/vncviewer.html) · [RFB protocol specification](https://github.com/rfbproto/rfbproto/blob/master/rfbproto.rst#vencrypt)
- **Approval.** Display the self-reported username and the IP address observed by the host. The Android user can deny the request or approve it with **Never remember**, **One hour**, or **One day**. Default to **Never remember**. Unanswered requests expire after 60 seconds.
- **Reconnects.** Automatically allow the exact username and IP pair during the chosen period. Measure expiry from the original approval. Reconnecting leaves the expiry unchanged, and expiry affects future connections. Store active approvals privately and let the Android user forget them. A changed, expired, or forgotten pair requires fresh approval. The pair is a convenience match. Another device can share or inherit the same IP address.

## Implementation defaults

- Use a sideloaded Kotlin Android app and validate first on the Pixel 8 running Android 17, the reference device for A Desk Cast. Request Android’s local network permission when the user starts hosting. Run the active host in a foreground service with a visible notification and a stop action. [A Desk Cast target](../adeskcast/SPEC.md) · [Android local network permission](https://developer.android.com/privacy-and-security/local-network-permission)
- Render the workspace into an app-owned 1280 × 720 framebuffer. RFB sends framebuffer updates and routes pointer and key events to the workspace. The framebuffer has no access to the phone screen, and remote events stay inside the workspace. This keeps the first release independent of Shizuku, root, and Android’s system desktop mode.
- Listen on the selected Wi-Fi IPv4 address on TCP port 5900. Document how to trust the host certificate in TigerVNC. If Wi-Fi or its address changes, stop hosting and ask the user to start it again. Deliver a debug APK and a short guide for connecting from TigerVNC.

## Acceptance

- From TigerVNC, connect with a username and an arbitrary placeholder password. Confirm the desktop appears only after approval. Use the viewer’s pointer to open the panel and type into it while another app is open on the phone.
- Verify denial, timeout, untrusted certificate rejection, and a second viewer attempting to connect while the host is busy.
- Verify all three remember choices, a matching reconnect before and after expiration, changed username or IP, and forgetting a saved approval. Confirm passwords are absent from storage and logs.
- Verify that **Disconnect** ends the viewer session, **Stop hosting** closes the listener, and Wi-Fi loss tears down the session. Record the Pixel and TigerVNC versions used for validation.

## Spec lifecycle

This accepted baseline stays fixed. Put later additions or changes in separate Markdown specs under `specs/`. Each follow-up identifies what it adds or supersedes and can be revised independently.
