package netchat.common;

import java.util.Set;

/**
 * Makes a file name safe to use as a plain file name on Windows, Linux and macOS.
 * The server and the receiving client both apply it, because neither should trust the other.
 */
public final class FileNames {
    private FileNames() {}

    private static final int MAX_LENGTH = 100;
    private static final String FORBIDDEN = "<>:\"|?*";
    private static final Set<String> WINDOWS_RESERVED = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    /** Returns a safe plain file name (no folders), or null if nothing usable is left. */
    public static String sanitize(String raw) {
        if (raw == null) return null;

        // Keep only what follows the last slash or backslash, so "..\..\x.txt" becomes "x.txt".
        String name = raw.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);

        StringBuilder sb = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (c < 0x20 || c == 0x7f || FORBIDDEN.indexOf(c) >= 0) continue;
            sb.append(c);
        }
        String s = sb.toString().strip();
        while (s.endsWith(".") || s.endsWith(" ")) s = s.substring(0, s.length() - 1); // Windows drops these
        if (s.isEmpty()) return null;

        if (s.length() > MAX_LENGTH) {
            int dot = s.lastIndexOf('.');
            String ext = dot > 0 && s.length() - dot <= 10 ? s.substring(dot) : "";
            s = s.substring(0, MAX_LENGTH - ext.length()) + ext;
        }

        int firstDot = s.indexOf('.');
        String base = firstDot >= 0 ? s.substring(0, firstDot) : s;
        if (WINDOWS_RESERVED.contains(base.toUpperCase())) s = "_" + s;
        return s;
    }
}