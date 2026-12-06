package netchat.client;

import java.util.List;
import java.util.Map;

/**
 * Everything the server can tell a client, as method calls. The console client and the JavaFX
 * client both implement this, so neither has to know the text protocol.
 *
 * The methods are called from the connection's reader thread (and, for file transfers, from
 * transfer threads), so a user interface must hand the work over to its own thread.
 * Every method does nothing by default.
 */
public interface ChatEvents {
    // ---- chat ------------------------------------------------------------

    /** The server accepted the login or the new account. */
    default void loggedIn(String name) {}

    /** The login or registration was refused (the server then closes the connection). */
    default void loginFailed(String reason) {}

    /** The server refused something after login, for example a private message to an unknown user. */
    default void error(String text) {}

    /** A public message in the room you are in. */
    default void message(String from, String text) {}

    /** A message from before you came into the room. */
    default void history(String from, String text) {}

    /** A private message. {@code sentAt} is the time in milliseconds, or 0 if it is arriving live. */
    default void privateMessage(String from, String text, long sentAt) {}

    /** "bob joined the chat", "alice was removed by an admin", ... */
    default void system(String text) {}

    /** The names of everybody online (all rooms). */
    default void users(List<String> names) {}

    /** One person who is online: where they are, and whether it is a program (a bot) rather than a person. */
    record Presence(String name, String room, boolean bot) {}

    /** Everybody online with their room (answer to presence()). */
    default void presence(List<Presence> people) {}

    /** Somebody in your room is typing. Arrives at most every 2 seconds per person; forget it after a few seconds. */
    default void typing(String name) {}

    /** You are now in this room. */
    default void room(String name) {}

    /** Every room with the number of users in it. */
    default void rooms(Map<String, Integer> usersPerRoom) {}

    /** A room you can see: how many are in it, whether it is private (invite-only), and whether you own it. */
    record RoomInfo(String name, int users, boolean isPrivate, boolean owner) {}

    /** The same list as rooms(), with the private rooms you are a member of marked. */
    default void roomList(List<RoomInfo> rooms) {}

    /** An account that is not online, with the time (milliseconds) it was last online, 0 = never. */
    record Account(String name, long lastSeen) {}

    /** Every account that is offline right now (answer to accounts()). */
    default void accounts(List<Account> offline) {}

    /** The members of a private room and its owner (answer to members()). A public room has owner "-" and no members. */
    default void members(String room, String owner, List<String> names) {}

    /** There is a new message in another room you can see (use it for an unread badge); mention = it contains @yourname. */
    default void activity(String room, boolean mention) {}

    /** Your private message was stored because the user is offline. */
    default void queued(String user) {}

    /** A server announcement (multicast). */
    default void announcement(String text) {}

    /** An admin removed you. */
    default void kicked(String reason) {}

    /** The server said goodbye after QUIT. */
    default void bye() {}

    /** The connection ended without a goodbye. */
    default void closed() {}

    /** A line this client does not know. */
    default void other(String line) {}

    // ---- file transfer ---------------------------------------------------

    /** A status line about a file transfer, already worded for the user: "* ..." is information, "! ..." a problem. */
    default void notice(String text) {}

    /** Somebody wants to send you a file. Answer with acceptFile or rejectFile. */
    default void fileOffer(long id, String from, String name, long size) {}

    /** The server accepted your offer to send a file; waiting for the other user. */
    default void outgoingOffer(long id, String to, String name, long size) {}

    /** Bytes moved so far, for a progress bar. {@code sending} is true when you are the sender. */
    default void fileProgress(long id, boolean sending, String peer, String name, long done, long total) {}

    /** A file arrived, passed the checksum and was saved. {@code file} is where it is now. */
    default void fileReceived(String from, String name, long size, java.nio.file.Path file) {}

    /** The transfer (or offer) with this id is over, successfully or not. */
    default void transferEnded(long id) {}
}