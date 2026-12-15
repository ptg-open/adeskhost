package dev.adeskhost;

import android.os.IBinder;
import android.view.Surface;

interface IDesktopAccess {
    const int DESKTOP_UNAVAILABLE = -1;
    const int LAUNCHER_UNAVAILABLE = -2;
    const int LAUNCHER_WRONG_DISPLAY = -3;
    const int LAUNCHER_TIMEOUT = -4;

    int open(in Surface staging, IBinder owner, int width, int height) = 0;
    int startNativeDesktop(in Surface stream) = 1;
    boolean isNativeDesktop(int displayId) = 2;
    void pointer(int x, int y, int buttons, int scroll) = 3;
    void key(int keyCode, boolean down, int modifiers) = 4;
    void closeDisplay() = 5;
    void destroy() = 16777114;
}
