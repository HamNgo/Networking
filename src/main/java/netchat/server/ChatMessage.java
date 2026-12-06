package netchat.server;

/** A public chat message kept in the server's in-memory history. */
public record ChatMessage(long time, String from, String text) {}