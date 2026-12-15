# Viewer responsiveness

This follow-up covers mouse response and screen refresh for the browser and native VNC viewers at the full 1280 × 720 desktop resolution.

- Use the latest available capture when handling a framebuffer request. Keep one writer and coalesce requests that arrive while it is busy.
- For incremental updates, send small groups of changed pixels when they cost fewer bytes than one Raw rectangle. Use lossless ZRLE for large updates when the viewer advertises support and uses a compatible pixel format. Continue to support Raw for other requests.
- For native VNC clients that advertise RFB Cursor before their first update, send the arrow shape and its hotspot in that update. The viewer draws the arrow locally. Browser and older VNC clients receive the arrow in the desktop image.

## Measure on Android

On a debug build, enable the timing tag before starting ADeskHost. Restart the app if the host service is already running.

```sh
adb shell setprop log.tag.ADeskHostTiming DEBUG
adb logcat -s ADeskHostTiming:D
```

The timing tag records input delivery, capture wait and conversion, and the framebuffer writer’s work through flush. The writer also logs bytes in each RFB update before TLS or WebSocket overhead. These measurements describe host stages. A camera recording measures the delay the viewer actually sees.

Compare the previous build and the current build on the same Android 17 device, network, and client. Run Chrome and TigerVNC at fit view. Record the median and 95th percentile for mouse movement and click-to-visible response. Include opening an app and scrolling or dragging a window. Check that mouse clicks and drags still land correctly and that the picture stays sharp.

In TigerVNC, verify that a single arrow tracks the mouse and that clicks land at its tip, including near the display edges. Test dragging, scrolling, and reconnecting. When filming a drag, compare the local pointer and the remote window separately.
