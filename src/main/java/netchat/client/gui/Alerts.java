package netchat.client.gui;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.LineEvent;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;

/**
 * Ways to get the user's attention when a message arrives while the window is in the background:
 * a short sound, and (on Windows) a desktop notification from the system tray.
 * Everything here is optional and fails quietly: no sound card, no tray, a headless machine.
 */
final class Alerts {
    private Alerts() {}

    private static long lastSound;
    private static byte[] ding;
    private static TrayIcon tray;
    private static volatile Runnable onActivate;

    /** What to do when the user clicks a desktop notification. */
    static void onActivate(Runnable action) {
        onActivate = action;
    }

    /**
     * Makes the taskbar button of the NetChat window flash (Windows only; it stops by itself when the window gets
     * the focus). Uses JNA; if that is missing or fails, nothing happens.
     */
    static void flash() {
        if (onWindows()) WindowsFlash.flash(true);
    }

    static void stopFlash() {
        if (onWindows()) WindowsFlash.flash(false);
    }

    /** A soft two-note "ding", made once from sine waves so no sound file is needed. At most once every 1.5 seconds. */
    static void sound() {
        long now = System.currentTimeMillis();
        synchronized (Alerts.class) {
            if (now - lastSound < 1500) return;
            lastSound = now;
        }
        Thread t = new Thread(() -> {
            try {
                float rate = 22050f;
                if (ding == null) ding = makeDing(rate);
                AudioFormat format = new AudioFormat(rate, 16, 1, true, false);
                Clip clip = AudioSystem.getClip();
                clip.addLineListener(e -> {
                    if (e.getType() == LineEvent.Type.STOP) clip.close();
                });
                clip.open(format, ding, 0, ding.length);
                clip.start();
            } catch (Exception | LinkageError e) {
                // no audio device: silence is fine
            }
        }, "alert-sound");
        t.setDaemon(true);
        t.start();
    }

    private static byte[] makeDing(float rate) {
        double[] freqs = {880, 1318.5};
        int perNote = (int) (rate * 0.11);
        byte[] out = new byte[perNote * freqs.length * 2];
        for (int n = 0; n < freqs.length; n++) {
            for (int i = 0; i < perNote; i++) {
                double fade = Math.min(1, Math.min(i / 200.0, (perNote - i) / (rate * 0.05)));
                double v = Math.sin(2 * Math.PI * freqs[n] * i / rate) * 0.25 * Math.max(0, fade);
                short s = (short) (v * Short.MAX_VALUE);
                int at = (n * perNote + i) * 2;
                out[at] = (byte) s;
                out[at + 1] = (byte) (s >> 8);
            }
        }
        return out;
    }

    private static boolean onWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /**
     * Puts the program's icon in the Windows system tray, ahead of the first notification. A tray icon that is
     * added and used in the same moment often shows nothing, because Windows has not registered it yet.
     */
    static void prepare() {
        if (!onWindows()) return;
        Thread t = new Thread(() -> {
            try {
                ensureTray();
            } catch (Exception | LinkageError e) {
                System.err.println("NetChat: no tray icon (" + e + ")");
            }
        }, "alert-tray");
        t.setDaemon(true);
        t.start();
    }

    /** Adds the tray icon if it is not there yet. Returns true when it was just created. */
    private static boolean ensureTray() throws java.awt.AWTException {
        synchronized (Alerts.class) {
            if (tray != null) return false;
            System.setProperty("java.awt.headless", "false");
            if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) throw new IllegalStateException("the system tray is not available");
            TrayIcon icon = new TrayIcon(icon(), "NetChat");
            icon.setImageAutoSize(true);
            // Windows fires this when the notification balloon is clicked, and on a double-click on the icon
            icon.addActionListener(e -> {
                Runnable r = onActivate;
                if (r != null) r.run();
            });
            SystemTray.getSystemTray().add(icon);
            tray = icon;
            return true;
        }
    }

    static void toast(String title, String text) {
        toast(title, text, null);
    }

    /**
     * A notification bubble from the system tray (Windows only: elsewhere AWT and JavaFX do not mix well).
     * {@code report} (may be null) is told what happened, in words a user can act on; failures are also printed.
     */
    static void toast(String title, String text, java.util.function.Consumer<String> report) {
        if (!onWindows()) {
            if (report != null) report.accept("Desktop notifications only work on Windows.");
            return;
        }
        Thread t = new Thread(() -> {
            try {
                boolean fresh = ensureTray();
                if (fresh) Thread.sleep(800); // give Windows time to show the new icon
                synchronized (Alerts.class) {
                    tray.displayMessage(title, text.length() > 120 ? text.substring(0, 117) + "..." : text, TrayIcon.MessageType.INFO);
                }
                if (report != null) {
                    report.accept("Sent. If you saw nothing: open Windows Settings > System > Notifications, turn off Do not disturb / "
                            + "Focus assist, and check that notifications are allowed (Java may appear as \"Java(TM) Platform SE binary\").");
                }
            } catch (Exception | LinkageError e) {
                System.err.println("NetChat: notification failed: " + e);
                if (report != null) report.accept("Could not show a notification: " + e.getMessage());
            }
        }, "alert-toast");
        t.setDaemon(true);
        t.start();
    }

    /** Removes the tray icon when the program ends. */
    static void shutdown() {
        synchronized (Alerts.class) {
            try {
                if (tray != null) SystemTray.getSystemTray().remove(tray);
            } catch (Exception | LinkageError ignored) {
                // nothing to do
            }
            tray = null;
        }
    }

    private static BufferedImage icon() {
        BufferedImage img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new java.awt.Color(0x4f6bed));
        g.fillOval(0, 0, 32, 32);
        g.setColor(java.awt.Color.WHITE);
        g.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 20));
        g.drawString("N", 8, 24);
        g.dispose();
        return img;
    }
}