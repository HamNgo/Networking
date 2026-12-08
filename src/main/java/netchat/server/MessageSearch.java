package netchat.server;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Searching stored messages. The match ignores upper and lower case and accents, so "hoc" finds "Học" and "dong"
 * finds "Đồng" (SQLite's own LIKE only ignores the case of plain English letters, which is not enough here).
 * A search reads the messages of one room or one conversation from the newest backwards and stops after one page of
 * hits; the {@code cursor} says where it stopped, so the next page continues from there.
 */
public final class MessageSearch {
    /** One found message. {@code to} is "-" for a room message. */
    public record Hit(long id, long time, String from, String to, long replyTo, boolean edited, String text) {}

    /** A page of hits, oldest first. {@code more}: the search stopped early, ask again with {@code before = cursor}. */
    public record Result(List<Hit> hits, boolean more, long cursor) {}

    public static final int PAGE = 50;
    public static final int MAX_QUERY = 100;
    /** Most messages one request looks at, so a search in a huge room cannot hold the database for long. */
    public static final int SCAN_LIMIT = 200_000;

    private static final Pattern MARKS = Pattern.compile("\\p{M}+");

    private MessageSearch() {}

    /** Lower case, no accents, "đ" as "d": what two texts are compared by. */
    public static String fold(String s) {
        String t = Normalizer.normalize(s, Normalizer.Form.NFD);
        t = MARKS.matcher(t).replaceAll("");
        return t.replace('đ', 'd').replace('Đ', 'D').toLowerCase(Locale.ROOT);
    }

    /** True if the folded needle is in the message text or in the sender's name. */
    static boolean matches(String foldedNeedle, String text, String sender) {
        return fold(text).contains(foldedNeedle) || fold(sender).contains(foldedNeedle);
    }
}