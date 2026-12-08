package netchat.client.gui;

import com.sun.jna.Callback;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

/**
 * Flashes the taskbar button of the NetChat window with the Windows function FlashWindowEx, called through JNA.
 * JavaFX has no way to do this itself. The window is found by its fixed title (see {@link ChatApp#TITLE}) among the
 * windows of this process. Nothing here ever throws: if JNA or the function is not available the call does nothing.
 */
final class WindowsFlash {
    private static final int FLASHW_STOP = 0;
    private static final int FLASHW_TRAY = 2;
    private static final int FLASHW_TIMERNOFG = 12; // keep flashing until the window comes to the front

    private static boolean failed;
    private static User32 user32;

    private WindowsFlash() {}

    interface User32 extends StdCallLibrary {
        interface EnumProc extends Callback {
            int callback(Pointer hwnd, Pointer data);
        }

        int EnumWindows(EnumProc proc, Pointer data);

        int GetWindowThreadProcessId(Pointer hwnd, IntByReference pid);

        int IsWindowVisible(Pointer hwnd);

        int GetWindowTextW(Pointer hwnd, char[] text, int max);

        int FlashWindowEx(FlashInfo info);
    }

    interface Kernel32 extends StdCallLibrary {
        int GetCurrentProcessId();
    }

    @Structure.FieldOrder({"cbSize", "hwnd", "dwFlags", "uCount", "dwTimeout"})
    public static class FlashInfo extends Structure {
        public int cbSize;
        public Pointer hwnd;
        public int dwFlags;
        public int uCount;
        public int dwTimeout;
    }

    static synchronized void flash(boolean on) {
        if (failed) return;
        try {
            if (user32 == null) user32 = Native.load("user32", User32.class);
            int pid = Native.load("kernel32", Kernel32.class).GetCurrentProcessId();
            Pointer[] found = {null};
            User32.EnumProc proc = (hwnd, data) -> {
                if (user32.IsWindowVisible(hwnd) == 0) return 1;
                IntByReference owner = new IntByReference();
                user32.GetWindowThreadProcessId(hwnd, owner);
                if (owner.getValue() != pid) return 1;
                char[] title = new char[256];
                int n = user32.GetWindowTextW(hwnd, title, title.length);
                if (n > 0 && ChatApp.TITLE.equals(new String(title, 0, n))) {
                    found[0] = hwnd;
                    return 0; // stop searching
                }
                return 1;
            };
            user32.EnumWindows(proc, null);
            if (found[0] == null) return;
            FlashInfo info = new FlashInfo();
            info.cbSize = info.size();
            info.hwnd = found[0];
            info.dwFlags = on ? FLASHW_TRAY | FLASHW_TIMERNOFG : FLASHW_STOP;
            info.uCount = on ? Integer.MAX_VALUE : 0;
            info.dwTimeout = 0;
            user32.FlashWindowEx(info);
        } catch (Throwable t) { // JNA missing, not Windows after all, ...: flashing is a nicety, never a problem
            failed = true;
            System.err.println("Taskbar flashing is not available: " + t);
        }
    }
}