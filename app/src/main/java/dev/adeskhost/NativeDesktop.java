package dev.adeskhost;

import static dev.adeskhost.IDesktopAccess.DESKTOP_UNAVAILABLE;
import static dev.adeskhost.IDesktopAccess.LAUNCHER_TIMEOUT;
import static dev.adeskhost.IDesktopAccess.LAUNCHER_UNAVAILABLE;
import static dev.adeskhost.IDesktopAccess.LAUNCHER_WRONG_DISPLAY;

import android.app.TaskInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.Display;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Checks Android 17 system state from the shell process that owns the display. */
final class NativeDesktop {
    private static final int FLAG_ALLOWS_CONTENT_MODE_SWITCH = 1 << 15;
    private static final int ACTIVITY_TYPE_HOME = 2;
    private static final int WINDOWING_MODE_UNDEFINED = 0;
    private static final long AUTO_HOME_GRACE_MS = 1_500;
    private static final long START_TIMEOUT_MS = 9_000;

    private final Context shell;
    private final Object windows;
    private final Class<?> windowManager;
    private final Method canHostTasks;
    private final Method eligible;
    private final Object tasks;
    private final Method homeOnDisplay;
    private final Method allRootTasks;
    private final Field taskDisplay;
    private final Field taskVisible;

    NativeDesktop(Context shell) throws ReflectiveOperationException {
        this.shell = shell;
        var services = Class.forName("android.os.ServiceManager");
        var binder = (IBinder) services.getMethod("getService", String.class).invoke(null, "window");
        if (binder == null) throw new IllegalStateException("Window service unavailable");
        var stub = Class.forName("android.view.IWindowManager$Stub");
        windows = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        windowManager = Class.forName("android.view.IWindowManager");
        canHostTasks = Display.class.getMethod("canHostTasks");
        eligible = windowManager.getMethod("isEligibleForDesktopMode", int.class);

        tasks = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        var activityTaskManager = Class.forName("android.app.IActivityTaskManager");
        homeOnDisplay = activityTaskManager.getMethod("getRootTaskInfoOnDisplay",
                int.class, int.class, int.class);
        allRootTasks = activityTaskManager.getMethod("getAllRootTaskInfos");
        taskDisplay = TaskInfo.class.getField("displayId");
        taskVisible = TaskInfo.class.getField("isVisible");
    }

    void hideDesktopIme(int id) throws ReflectiveOperationException {
        windowManager.getMethod("setDisplayImePolicy", int.class, int.class)
                .invoke(windows, id, 2); // DISPLAY_IME_POLICY_HIDE
    }

    boolean isExtended(Display display) throws ReflectiveOperationException {
        return supportsContentMode(display)
                && Boolean.TRUE.equals(canHostTasks.invoke(display))
                && Boolean.TRUE.equals(eligible.invoke(windows, display.getDisplayId()));
    }

    int awaitLauncher(Display display) throws ReflectiveOperationException {
        if (!supportsContentMode(display)) return DESKTOP_UNAVAILABLE;
        var homeIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_SECONDARY_HOME);
        var packages = shell.getPackageManager();
        var systemOnly = PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY);
        Set<ComponentName> homes = new HashSet<>();
        for (var candidate : packages.queryIntentActivities(homeIntent, systemOnly)) {
            var info = candidate.activityInfo;
            if (info != null && info.enabled && info.exported && !"android".equals(info.packageName)) {
                homes.add(new ComponentName(info.packageName, info.name));
            }
        }
        if (homes.isEmpty()) return LAUNCHER_UNAVAILABLE;

        var resolved = packages.resolveActivity(homeIntent, systemOnly);
        var info = resolved == null ? null : resolved.activityInfo;
        var fallback = info == null ? null : new ComponentName(info.packageName, info.name);
        String fallbackPackage = homes.contains(fallback) ? fallback.getPackageName() : null;
        // Keep the launch package-scoped with an unambiguous component. Android classifies this
        // intent as a real HOME task, which it does not do for a shell launch using an explicit -n.
        if (fallbackPackage != null && homes.stream()
                .filter(home -> home.getPackageName().equals(fallback.getPackageName())).count() != 1) {
            fallbackPackage = null;
        }

        int id = display.getDisplayId();
        long start = SystemClock.uptimeMillis();
        boolean launchRequested = false;
        java.lang.Process launch = null;
        try {
            while (SystemClock.uptimeMillis() - start < START_TIMEOUT_MS) {
                if (!supportsContentMode(display)) return DESKTOP_UNAVAILABLE;
                if (isExtended(display)) {
                    var home = (TaskInfo) homeOnDisplay.invoke(tasks, WINDOWING_MODE_UNDEFINED,
                            ACTIVITY_TYPE_HOME, id);
                    if (isVisibleHome(home, homes) && taskDisplay.getInt(home) == id) return id;
                    if (!launchRequested && fallbackPackage != null
                            && SystemClock.uptimeMillis() - start >= AUTO_HOME_GRACE_MS) {
                        launchRequested = true;
                        launch = requestHome(id, fallbackPackage);
                    }
                }
                SystemClock.sleep(100);
            }
            if (!isExtended(display)) return DESKTOP_UNAVAILABLE;
            for (var entry : (List<?>) allRootTasks.invoke(tasks)) {
                var home = (TaskInfo) entry;
                if (isVisibleHome(home, homes) && taskDisplay.getInt(home) != id) {
                    return LAUNCHER_WRONG_DISPLAY;
                }
            }
            return LAUNCHER_TIMEOUT;
        } finally {
            if (launch != null && launch.isAlive()) launch.destroyForcibly();
        }
    }

    private boolean isVisibleHome(TaskInfo task, Set<ComponentName> homes) throws IllegalAccessException {
        return task != null && homes.contains(task.topActivity) && task.baseIntent != null
                && Intent.ACTION_MAIN.equals(task.baseIntent.getAction())
                && task.baseIntent.hasCategory(Intent.CATEGORY_SECONDARY_HOME)
                && taskVisible.getBoolean(task);
    }

    private static boolean supportsContentMode(Display display) {
        return display != null && display.getDisplayId() > Display.DEFAULT_DISPLAY && display.isValid()
                && (display.getFlags() & FLAG_ALLOWS_CONTENT_MODE_SWITCH) != 0;
    }

    private static java.lang.Process requestHome(int id, String packageName) {
        try {
            return new ProcessBuilder("/system/bin/am", "start", "-W", "--user", "current",
                    "--display", Integer.toString(id), "-a", Intent.ACTION_MAIN,
                    "-c", Intent.CATEGORY_SECONDARY_HOME, "-p", packageName)
                    .redirectErrorStream(true).redirectOutput(new File("/dev/null")).start();
        } catch (IOException unavailable) {
            // Android can still finish starting its own home within the same deadline.
            return null;
        }
    }
}
