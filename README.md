# ADeskHost

ADeskHost serves Android’s native extended desktop over VNC or a browser. On a supported Android 17 device, the viewer shows the system launcher, taskbar, and window controls you get with a wired external monitor. The phone remains available for other apps.

## Build and install

Use JDK 21, Android SDK Platform 37, and Build Tools 37.0.0. Set `ANDROID_HOME` or configure the SDK in `local.properties`.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The APK is a debug build for sideloading. The first hardware target is a Pixel 8 running Android 17.

## Set up the external desktop

1. Install [Shizuku](https://shizuku.rikka.app/download/) on the host phone. Enable Developer options and follow Shizuku’s [wireless debugging setup](https://shizuku.rikka.app/guide/setup/#start-via-wireless-debugging). Start Shizuku again after a reboot.
2. Open ADeskHost and start the viewer you want. When prompted, grant ADeskHost access in Shizuku and allow local network and notification access.
3. Connect and approve the viewer from the unlocked phone. When Android’s desktop appears, use its taskbar to open apps and its window controls to move, resize, or close them. Disconnecting closes that desktop and its windows.

On the phone, choose **Desktop resolution** for the next browser or VNC connection. **720p (1280 × 720)** is the default. **1080p (1920 × 1080)** gives more desktop space. To apply a new choice, disconnect and reconnect the viewer.

If desktop startup fails, check that Shizuku is running in wireless debugging mode with access granted to ADeskHost. Your Android 17 build must support desktop mode on virtual displays. Enable desktop windowing if your build offers that option and turn off **Mirror built-in display** if it is on. Android controls which apps can open and resize on an external display. The **Logs** screen shows startup and teardown events.

## Connect from a browser

1. On the host phone, select **Start web server**. Grant local network and notification access if prompted. Connect the viewer device to the same Wi-Fi network.
2. Select **Export certificate** on the host phone and transfer `ADeskHost-ca.pem` to the viewer device using a trusted method. Import it as a trusted CA in the browser or the device’s certificate settings, according to the platform. On Android, look for **Install a certificate** and choose **CA certificate**. The CA is specific to this ADeskHost installation. Remove it from the viewer’s trust settings when you no longer use the host.
3. Select **Copy viewer URL** on the host phone and open that exact HTTPS URL in the viewer’s browser. It ends in `:8443/vnc`. Enter a username, select **Connect**, and approve the request on the host phone. In the browser viewer on Android, **Keyboard** shows a field for sending text from the on-screen keyboard.

The web and native VNC listeners have separate Start and Stop controls and share one viewer slot. Select **Logs** on the host phone for up to 200 recent events. The log clears when the app process ends or when you select **Clear logs**. [Browser viewer and logs spec](specs/web-viewer-and-logs.md)

## Connect from TigerVNC

1. Connect both devices to the same trusted Wi-Fi network. Open **ADeskHost**, select **Start hosting**, and grant local network and notification access. Copy the address displayed under **VNC**.
2. Select **Export certificate** on the phone. Transfer `ADeskHost-ca.pem` to the viewer computer using a trusted method. This file is the host’s public trust certificate and can be reused when the phone’s address changes.
3. Start [TigerVNC Viewer](https://tigervnc.org/) with the exported certificate and the address from the phone. Replace the example address below. If your installation uses a different executable path, use that path in place of `vncviewer`.

   ```sh
   vncviewer -SecurityTypes X509Plain -X509CA ./ADeskHost-ca.pem \
     -AutoSelect=0 -FullColor=1 -PreferredEncoding ZRLE 192.168.1.42::5900
   ```

   The exact address matters because the server certificate identifies the phone by its current IPv4 address. If TigerVNC reports a certificate problem, check the address and use the export from that phone. Reject unexpected certificates.
4. Enter a username and any placeholder password, such as `unused`. Choose **Approve** on the Android device within 60 seconds. Open an installed app from the Android desktop taskbar and type into a field in that app.

TigerVNC draws the pointer locally as of ADeskHost 0.4.3. You can remove temporary `-AlwaysCursor` and `-CursorType` flags from your command.

The Android approval screen defaults to **Never remember**. **One hour** and **One day** let a matching username and source IP reconnect automatically until the original approval expires. The username is self-reported, and another device can share or inherit an IP address. Use **Forget** to remove a remembered pair and **Disconnect** to end the active viewer session. **Stop hosting** closes the listener and any session. Start again if the phone changes Wi-Fi or its IPv4 address.

The [native Android desktop spec](specs/native-desktop-mode.md) describes the display behavior and hardware acceptance checks. The [base spec](SPEC.md) records the original baseline. Save amendments under `specs/` and leave the accepted baseline fixed.

Use the [viewer responsiveness spec](specs/viewer-responsiveness.md) to collect timing logs and compare viewer latency on Android.
