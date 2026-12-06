package netchat.common;

/** Thrown by the RMI admin login when the password is wrong or too many attempts were made. */
public class AuthException extends Exception {
    private static final long serialVersionUID = 1L;

    public AuthException(String message) {
        super(message);
    }
}