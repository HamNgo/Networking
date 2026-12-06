package netchat.server;

/**
 * Somebody who is online. Two kinds exist: a {@link ClientHandler} (a TCP connection that speaks the
 * line protocol) and an {@link ApiSession} (a program that logged in through the REST API).
 * The server sends both the same protocol lines ("MSG alice hello", "PM bob hi", "SYS ..."), so rooms,
 * private messages and kicking work the same way for both. Each kind turns the lines into what its
 * client understands: ClientHandler writes them to the socket, ApiSession turns them into events.
 */
interface ChatUser {
    String name();

    String room();

    void setRoom(String room);

    /** Thread-safe: many threads may send to the same user. */
    void send(String line);

    /** Tells the user they were removed and ends their session. */
    void kick(String reason);

    /** Where the user connected from. */
    String remoteHost();
}