package dev.adeskhost;

import android.annotation.SuppressLint;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import androidx.annotation.Keep;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/** Shizuku UserService. The application supplies a surface and owns the one disposable display. */
@Keep
public final class DesktopAccess extends IDesktopAccess.Stub {
    private static final int SHELL_UID = 2000;
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int DESKTOP_FLAGS =
            (1 << 6)   // supports touch
            | (1 << 8) // destroy content on removal
            | (1 << 10) // trusted display
            | (1 << 11) // own display group
            | (1 << 13) // disable touch feedback
            | (1 << 14) // own focus
            | (1 << 15) // device display group
            | (1 << 16) // retain independent focus while the phone is in use
            | (1 << 17); // allow Android 17 to provide native desktop mode

    private final Context shell;
    private final int appUid;
    private final IBinder.DeathRecipient ownerDied = this::release;
    private final Map<Integer, HeldKey> keys = new HashMap<>();
    private IBinder owner;
    private VirtualDisplay desktop;
    private int width;
    private int height;
    private Surface surface;
    private NativeDesktop nativeDesktop;
    private boolean streaming;
    private Injector injector;
    private long mouseDownTime;
    private int mouseButtons;
    private int mouseX;
    private int mouseY;

    @Keep
    public DesktopAccess(Context applicationContext) {
        appUid = applicationContext.getApplicationInfo().uid;
        shell = new ContextWrapper(applicationContext) {
            @Override public String getPackageName() { return SHELL_PACKAGE; }
            @Override public String getOpPackageName() { return SHELL_PACKAGE; }
            @Override public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build();
            }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    @Override
    @SuppressLint("WrongConstant") // Display flags available to Android's shell on the Android 17 pilot.
    public synchronized int open(Surface staging, IBinder sessionOwner, int width, int height) {
        requireApp();
        if (Process.myUid() != SHELL_UID) throw new IllegalStateException("Start Shizuku with wireless debugging");
        if (desktop != null || owner != null) throw new IllegalStateException("Desktop already open");
        if (staging == null || !staging.isValid() || sessionOwner == null) {
            throw new IllegalArgumentException("Desktop surface or owner unavailable");
        }
        if (!DesktopResolution.isSupported(width, height)) {
            throw new IllegalArgumentException("Unsupported desktop resolution");
        }

        long identity = Binder.clearCallingIdentity();
        try {
            surface = staging;
            nativeDesktop = new NativeDesktop(shell);
            owner = sessionOwner;
            owner.linkToDeath(ownerDied, 0);
            injector = new Injector();
            var constructor = DisplayManager.class.getDeclaredConstructor(Context.class);
            constructor.setAccessible(true);
            var displays = constructor.newInstance(shell);
            desktop = displays.createVirtualDisplay("ADeskHost", width, height, 160, surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                    | DESKTOP_FLAGS);
            int id = displayId();
            nativeDesktop.hideDesktopIme(id);
            this.width = width;
            this.height = height;
            mouseX = width / 2;
            mouseY = height / 2;
            return id;
        } catch (Exception error) {
            release();
            throw new IllegalStateException("Android could not open the external display", error);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public synchronized int startNativeDesktop(Surface stream) {
        requireApp();
        long identity = Binder.clearCallingIdentity();
        try {
            if (stream == null || !stream.isValid() || streaming || nativeDesktop == null) {
                return DESKTOP_UNAVAILABLE;
            }
            int id = displayId();
            int result = nativeDesktop.awaitLauncher(desktop.getDisplay());
            if (result != id) return result;
            if (!nativeDesktop.isExtended(desktop.getDisplay())) return DESKTOP_UNAVAILABLE;

            desktop.setSurface(stream);
            surface.release();
            surface = stream;
            streaming = true;
            return id;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return DESKTOP_UNAVAILABLE;
        } finally {
            if (stream != null && stream != surface) stream.release();
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public synchronized boolean isNativeDesktop(int id) {
        requireApp();
        long identity = Binder.clearCallingIdentity();
        try {
            return nativeDisplayIsActive(id);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private boolean nativeDisplayIsActive(int id) {
        try {
            return streaming && id > Display.DEFAULT_DISPLAY && id == displayId()
                    && nativeDesktop.isExtended(desktop.getDisplay());
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return false;
        }
    }

    private void requireNativeInput() {
        if (!nativeDisplayIsActive(displayId())) throw new IllegalStateException("Native desktop unavailable");
    }

    @Override
    public synchronized void pointer(int x, int y, int buttons, int scroll) {
        requireApp();
        if (x < 0 || x >= width || y < 0 || y >= height || (buttons & ~7) != 0 || Math.abs((long) scroll) > 1) {
            throw new IllegalArgumentException("Invalid pointer input");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            requireNativeInput();
            sendPointer(x, y, buttons, scroll);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void sendPointer(int x, int y, int buttons, int scroll) {
        int id = displayId();
        int changed = mouseButtons ^ buttons;
        long time = SystemClock.uptimeMillis();
        mouseX = x;
        mouseY = y;

        if (changed == 0) {
            sendMotion(id, time, buttons == 0 ? MotionEvent.ACTION_HOVER_MOVE : MotionEvent.ACTION_MOVE,
                    buttons, 0, 0);
        } else {
            if (mouseButtons == 0) {
                mouseDownTime = time;
                sendMotion(id, time, MotionEvent.ACTION_DOWN, buttons, 0, 0);
            }
            int state = mouseButtons;
            for (int button = 1; button <= 4; button <<= 1) {
                if ((changed & button) == 0) continue;
                state ^= button;
                int action = (state & button) != 0 ? MotionEvent.ACTION_BUTTON_PRESS : MotionEvent.ACTION_BUTTON_RELEASE;
                sendMotion(id, time, action, state, button, 0);
            }
            if (buttons == 0) sendMotion(id, time, MotionEvent.ACTION_UP, 0, 0, 0);
        }

        mouseButtons = buttons;
        if (scroll != 0) sendMotion(id, time, MotionEvent.ACTION_SCROLL, buttons, 0, scroll);
    }

    private void sendMotion(int id, long time, int action, int buttons, int actionButton, int scroll) {
        var property = new MotionEvent.PointerProperties();
        property.id = 0;
        property.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        var point = new MotionEvent.PointerCoords();
        point.x = mouseX;
        point.y = mouseY;
        point.pressure = buttons == 0 ? 0 : 1;
        if (scroll != 0) point.setAxisValue(MotionEvent.AXIS_VSCROLL, scroll);
        var event = MotionEvent.obtain(mouseDownTime == 0 ? time : mouseDownTime, time, action, 1,
                new MotionEvent.PointerProperties[]{property}, new MotionEvent.PointerCoords[]{point},
                0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        try {
            if (actionButton != 0) injector.actionButton.invoke(event, actionButton);
            boolean motion = action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE;
            injector.send(event, id, motion);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Android could not deliver desktop pointer input", error);
        } finally {
            event.recycle();
        }
    }

    @Override
    public synchronized void key(int keyCode, boolean down, int modifiers) {
        requireApp();
        if (!DesktopKeys.INSTANCE.allowed(keyCode) || (modifiers & ~DesktopKeys.META_MASK) != 0) {
            throw new IllegalArgumentException("Unsupported desktop key");
        }
        long identity = Binder.clearCallingIdentity();
        try {
            requireNativeInput();
            sendKey(keyCode, down, modifiers);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void sendKey(int code, boolean down, int modifiers) {
        int id = displayId();
        long now = SystemClock.uptimeMillis();
        HeldKey previous = keys.get(code);
        if (!down && previous == null) return;
        HeldKey next = previous == null ? new HeldKey(now, 0) : new HeldKey(previous.since, previous.repeats + 1);
        var event = new KeyEvent(next.since, now, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP,
                code, down ? next.repeats : 0, KeyEvent.normalizeMetaState(modifiers),
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        try {
            injector.send(event, id, false);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Android could not deliver desktop keyboard input", error);
        }
        if (down) keys.put(code, next);
        else keys.remove(code);
    }

    @Override
    public void closeDisplay() {
        requireApp();
        release();
    }

    @Override
    public void destroy() {
        if (Binder.getCallingUid() != Process.myUid()) requireApp();
        release();
        System.exit(0);
    }

    private synchronized void release() {
        long identity = Binder.clearCallingIdentity();
        try {
            streaming = false;
            if (desktop != null) {
                for (int code : new java.util.ArrayList<>(keys.keySet())) {
                    try { sendKey(code, false, 0); } catch (RuntimeException ignored) { }
                }
                if (mouseButtons != 0) {
                    try { sendPointer(mouseX, mouseY, 0, 0); } catch (RuntimeException ignored) { }
                }
                try { desktop.release(); } catch (RuntimeException ignored) { }
                desktop = null;
            }
            keys.clear();
            mouseButtons = 0;
            mouseDownTime = 0;
            width = 0;
            height = 0;
            injector = null;
            nativeDesktop = null;
            if (surface != null) {
                surface.release();
                surface = null;
            }
            if (owner != null) {
                owner.unlinkToDeath(ownerDied, 0);
                owner = null;
            }
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private int displayId() {
        Display target = desktop == null ? null : desktop.getDisplay();
        if (target == null || !target.isValid() || target.getDisplayId() <= Display.DEFAULT_DISPLAY) {
            throw new IllegalStateException("A separate desktop display is required");
        }
        return target.getDisplayId();
    }

    private void requireApp() {
        if (Binder.getCallingUid() != appUid) throw new SecurityException("Desktop service is private");
    }

    private record HeldKey(long since, int repeats) { }

    private static final class Injector {
        private final Object receiver;
        private final Method send;
        private final Method target;
        private final Method actionButton;

        Injector() throws ReflectiveOperationException {
            var type = Class.forName("android.hardware.input.InputManagerGlobal");
            receiver = type.getMethod("getInstance").invoke(null);
            send = type.getMethod("injectInputEvent", InputEvent.class, int.class);
            target = InputEvent.class.getMethod("setDisplayId", int.class);
            actionButton = MotionEvent.class.getMethod("setActionButton", int.class);
        }

        void send(InputEvent event, int id, boolean motion) throws ReflectiveOperationException {
            if (id <= Display.DEFAULT_DISPLAY) throw new IllegalArgumentException("Cannot target the phone display");
            target.invoke(event, id);
            if (!Boolean.TRUE.equals(send.invoke(receiver, event, motion ? 0 : 1))) {
                throw new IllegalStateException("Android rejected desktop input");
            }
        }
    }
}
