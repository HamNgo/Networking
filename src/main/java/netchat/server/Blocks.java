package netchat.server;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Who has blocked whom. A person who blocks somebody no longer gets that person's public messages, private
 * messages, typing signals and file offers. The blocked person is not told (they can only see that private
 * messages and files to that person are refused).
 *
 * The lists are saved in the database ({@code blocks}) and kept in memory; every method is synchronized.
 */
final class Blocks {
    static final int MAX_PER_USER = 100;

    private final Database db;
    // owner (lower case) -> blocked people (lower case -> name as registered)
    private final Map<String, Map<String, String>> byOwner = new HashMap<>();

    Blocks(Database db) throws SQLException {
        this.db = db;
        for (String[] b : db.loadBlocks()) {
            byOwner.computeIfAbsent(b[0].toLowerCase(Locale.ROOT), k -> new TreeMap<>()).put(b[1].toLowerCase(Locale.ROOT), b[1]);
        }
    }

    /** True when {@code owner} has blocked {@code who}. */
    synchronized boolean isBlocked(String owner, String who) {
        Map<String, String> list = byOwner.get(owner.toLowerCase(Locale.ROOT));
        return list != null && list.containsKey(who.toLowerCase(Locale.ROOT));
    }

    /** The names {@code owner} has blocked, sorted. */
    synchronized List<String> list(String owner) {
        Map<String, String> list = byOwner.get(owner.toLowerCase(Locale.ROOT));
        return list == null ? List.of() : new ArrayList<>(list.values());
    }

    /** Blocks {@code who} (an account name as registered). Returns an error text, or null on success. */
    synchronized String add(String owner, String who) {
        if (owner.equalsIgnoreCase(who)) return "You cannot block yourself";
        Map<String, String> list = byOwner.computeIfAbsent(owner.toLowerCase(Locale.ROOT), k -> new TreeMap<>());
        if (list.containsKey(who.toLowerCase(Locale.ROOT))) return who + " is already blocked";
        if (list.size() >= MAX_PER_USER) return "You can block at most " + MAX_PER_USER + " people";
        list.put(who.toLowerCase(Locale.ROOT), who);
        db.addBlock(owner, who);
        return null;
    }

    /** Unblocks {@code who}. Returns the name as it was stored, or null when that person was not blocked. */
    synchronized String remove(String owner, String who) {
        Map<String, String> list = byOwner.get(owner.toLowerCase(Locale.ROOT));
        String name = list == null ? null : list.remove(who.toLowerCase(Locale.ROOT));
        if (name != null) db.removeBlock(owner, name);
        return name;
    }

    /** The account was deleted: its list and every block of it disappear. */
    synchronized void forget(String account) {
        String key = account.toLowerCase(Locale.ROOT);
        byOwner.remove(key);
        for (Map<String, String> list : byOwner.values()) list.remove(key);
        db.deleteBlocksOf(account);
    }
}