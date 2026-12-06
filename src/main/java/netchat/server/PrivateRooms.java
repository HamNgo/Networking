package netchat.server;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The private (invite-only) rooms: who owns them and who is a member.
 *
 * A member stays a member until they leave on purpose or the owner removes them, also while offline and
 * after a restart: everything is written to the database and kept in memory for fast checks.
 * Every method is synchronized, so the owner, the members and the checks never see half a change.
 */
final class PrivateRooms {
    static final int MAX_MEMBERS = 50;

    /** What happened when somebody left a room. */
    record Left(boolean wasMember, String newOwner, boolean roomDeleted) {}

    private static final class Room {
        String owner;
        final Map<String, String> members = new LinkedHashMap<>(); // lower case -> name as registered, in joining order
    }

    private final Map<String, Room> rooms = new HashMap<>();
    private final Database db;

    PrivateRooms(Database db) throws SQLException {
        this.db = db;
        for (Database.StoredRoom r : db.loadRooms()) {
            Room room = new Room();
            room.owner = r.owner();
            for (String m : r.members()) room.members.put(m.toLowerCase(), m);
            rooms.put(r.name(), room);
        }
    }

    synchronized boolean exists(String room) {
        return rooms.containsKey(room);
    }

    synchronized int count() {
        return rooms.size();
    }

    synchronized boolean isMember(String room, String user) {
        Room r = rooms.get(room);
        return r != null && r.members.containsKey(user.toLowerCase());
    }

    synchronized boolean isOwner(String room, String user) {
        Room r = rooms.get(room);
        return r != null && r.owner.equalsIgnoreCase(user);
    }

    synchronized String owner(String room) {
        Room r = rooms.get(room);
        return r == null ? null : r.owner;
    }

    /** The members in the order they joined (the owner is one of them). */
    synchronized List<String> members(String room) {
        Room r = rooms.get(room);
        return r == null ? List.of() : new ArrayList<>(r.members.values());
    }

    /** The name of a member as registered, or null if that user is not a member. */
    synchronized String memberName(String room, String user) {
        Room r = rooms.get(room);
        return r == null ? null : r.members.get(user.toLowerCase());
    }

    synchronized List<String> roomsOf(String user) {
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, Room> e : rooms.entrySet()) {
            if (e.getValue().members.containsKey(user.toLowerCase())) result.add(e.getKey());
        }
        result.sort(null);
        return result;
    }

    /** Creates the room; the owner is its first member. The caller has checked that the name is free. */
    synchronized void create(String room, String owner) {
        Room r = new Room();
        r.owner = owner;
        r.members.put(owner.toLowerCase(), owner);
        rooms.put(room, r);
        db.createRoom(room, owner);
    }

    /** Deletes the room with everything in it. */
    synchronized List<String> delete(String room) {
        Room r = rooms.remove(room);
        if (r == null) return List.of();
        db.deleteRoom(room);
        return new ArrayList<>(r.members.values());
    }

    /** Adds a member. Returns an error text, or null on success. */
    synchronized String add(String room, String user) {
        Room r = rooms.get(room);
        if (r == null) return "No such private room";
        if (r.members.containsKey(user.toLowerCase())) return user + " is already a member";
        if (r.members.size() >= MAX_MEMBERS) return "A room can have at most " + MAX_MEMBERS + " members";
        r.members.put(user.toLowerCase(), user);
        db.addMember(room, user);
        return null;
    }

    /** Removes a member, whether they leave or were removed. The owner role passes to the longest-standing member; an empty room is deleted. */
    synchronized Left leave(String room, String user) {
        Room r = rooms.get(room);
        if (r == null || r.members.remove(user.toLowerCase()) == null) return new Left(false, null, false);
        db.removeMember(room, user);
        if (r.members.isEmpty()) {
            rooms.remove(room);
            db.deleteRoom(room);
            return new Left(true, null, true);
        }
        String newOwner = null;
        if (r.owner.equalsIgnoreCase(user)) {
            newOwner = r.members.values().iterator().next();
            r.owner = newOwner;
            db.setRoomOwner(room, newOwner);
        }
        return new Left(true, newOwner, false);
    }
}