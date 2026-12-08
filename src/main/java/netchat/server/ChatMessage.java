package netchat.server;

/**
 * A public chat message. {@code id} is the database id (stable, unique over all rooms), {@code replyTo} is the id
 * of the message this one answers (0 = none) and {@code edited} tells that the text was changed after sending.
 */
public record ChatMessage(long id, long time, String from, String text, long replyTo, boolean edited) {
    public ChatMessage withText(String newText) {
        return new ChatMessage(id, time, from, newText, replyTo, true);
    }
}