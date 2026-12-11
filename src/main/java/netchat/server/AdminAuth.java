package netchat.server;

import netchat.common.AuthException;
import netchat.common.NetUtil;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The single admin password, shared by the RMI admin console and the HTTPS dashboard.
 *
 * Where it comes from:
 *  1. the environment variable NETCHAT_ADMIN_PASSWORD, if set (at least 8 characters), otherwise
 *  2. the hash stored in the database. On the very first start a random password is generated,
 *     printed ONCE, and only its salted PBKDF2 hash is stored. Start the server with
 *     --reset-admin-password to get a new one.
 *
 * Wrong passwords are throttled per client address: 5 failures block that address for a minute.
 */
final class AdminAuth {
    enum Result { OK, NO_CREDENTIALS, BAD_CREDENTIALS, BLOCKED }

    static final String USER = "admin";
    static final String ENV_VAR = "NETCHAT_ADMIN_PASSWORD";

    private static final String SETTING = "admin_password_hash";
    private static final String ALPHABET = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no look-alikes (0/O, 1/l/I)
    private static final int GENERATED_LENGTH = 14;
    private static final int MAX_PASSWORD_LENGTH = 200;
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_FAILURES = 5;
    private static final long BLOCK_MS = 60_000;
    private static final long FORGET_FAILURES_MS = 10 * 60_000;
    private static final long ACCEPTED_HEADER_MS = 5 * 60_000;

    private static final class Failures {
        int count;
        long since;
        long blockedUntil;
    }

    /** The password as a salted hash. Replaced as a whole when the password is changed. */
    private record Credentials(byte[] salt, byte[] hash, int iterations) {
    }

    private volatile Credentials credentials;
    private final Database db;
    private final boolean fromEnvironment;
    private final ConcurrentHashMap<String, Failures> failures = new ConcurrentHashMap<>();
    // Checking a password takes about 0.3 s on purpose. The dashboard sends the same header with every
    // request, so a header that was just verified is remembered for a few minutes (only its SHA-256).
    private final ConcurrentHashMap<String, Long> acceptedHeaders = new ConcurrentHashMap<>();

    AdminAuth(Database db, boolean reset) throws SQLException {
        this.db = db;
        String fromEnv = System.getenv(ENV_VAR);
        if (fromEnv != null && !fromEnv.isEmpty()) {
            if (fromEnv.length() < 8) {
                throw new IllegalArgumentException(ENV_VAR + " must have at least 8 characters");
            }
            fromEnvironment = true;
            byte[] salt = PasswordHasher.newSalt();
            credentials = new Credentials(salt, PasswordHasher.hash(fromEnv, salt, PasswordHasher.ITERATIONS), PasswordHasher.ITERATIONS);
            NetUtil.log("Admin password: taken from the " + ENV_VAR + " environment variable");
            return;
        }

        fromEnvironment = false;
        String stored = reset ? null : db.getSetting(SETTING);
        if (stored != null) {
            String[] p = stored.split(":");
            credentials = new Credentials(HexFormat.of().parseHex(p[1]), HexFormat.of().parseHex(p[2]), Integer.parseInt(p[0]));
            NetUtil.log("Admin password: loaded from the database (user name: " + USER + ")");
        } else {
            String generated = generatePassword();
            credentials = store(generated);
            NetUtil.log("==============================================================");
            NetUtil.log("ADMIN PASSWORD (shown only this once): " + generated);
            NetUtil.log("User name for the web dashboard: " + USER);
            NetUtil.log("Write it down. If you lose it, start the server once with --reset-admin-password");
            NetUtil.log("==============================================================");
        }
    }

    /** Hashes the password with a new salt and saves the hash in the database. */
    private Credentials store(String password) throws SQLException {
        byte[] salt = PasswordHasher.newSalt();
        int iterations = PasswordHasher.ITERATIONS;
        byte[] hash = PasswordHasher.hash(password, salt, iterations);
        db.setSetting(SETTING, iterations + ":" + HexFormat.of().formatHex(salt) + ":" + HexFormat.of().formatHex(hash));
        return new Credentials(salt, hash, iterations);
    }

    /**
     * Changes the admin password while the server runs (RMI "passwd"). The old password must be given again
     * and is throttled like a login. The dashboard's remembered headers are forgotten, so the old password
     * stops working there at once. Admin sessions that are already open stay open.
     */
    void changePassword(String host, String oldPassword, String newPassword) throws AuthException {
        if (fromEnvironment) {
            throw new AuthException("The admin password comes from the " + ENV_VAR
                    + " environment variable. Change that variable and restart the server.");
        }
        checkPassword(host, oldPassword);
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new AuthException("The new password needs at least " + MIN_PASSWORD_LENGTH + " characters");
        }
        if (newPassword.length() > MAX_PASSWORD_LENGTH) throw new AuthException("The new password is too long");
        if (newPassword.equals(oldPassword)) throw new AuthException("The new password is the same as the old one");
        try {
            credentials = store(newPassword);
        } catch (SQLException e) {
            NetUtil.log("Admin password could not be saved: " + e.getMessage());
            throw new AuthException("The password could not be saved (database error), it was not changed");
        }
        acceptedHeaders.clear();
        NetUtil.log("Admin password changed from " + host);
    }

    private static String generatePassword() {
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < GENERATED_LENGTH; i++) sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        return sb.toString();
    }

    private boolean verify(String password) {
        if (password == null || password.isEmpty() || password.length() > MAX_PASSWORD_LENGTH) return false;
        Credentials c = credentials;
        return MessageDigest.isEqual(PasswordHasher.hash(password, c.salt(), c.iterations()), c.hash());
    }

    // ---- RMI -------------------------------------------------------------

    void checkPassword(String host, String password) throws AuthException {
        if (isBlocked(host)) throw new AuthException("Too many failed attempts from this address. Try again in a minute.");
        if (!verify(password)) {
            recordFailure(host);
            throw new AuthException("Wrong admin password");
        }
        recordSuccess(host);
    }

    // ---- HTTP Basic ------------------------------------------------------

    Result checkBasic(String authorization, String host) {
        if (isBlocked(host)) return Result.BLOCKED;
        if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) return Result.NO_CREDENTIALS;

        long now = System.currentTimeMillis();
        String key = sha256Hex(authorization);
        Long validUntil = acceptedHeaders.get(key);
        if (validUntil != null && validUntil > now) return Result.OK;

        String decoded;
        try {
            decoded = new String(Base64.getDecoder().decode(authorization.substring(6).strip()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            recordFailure(host);
            return Result.BAD_CREDENTIALS;
        }
        int colon = decoded.indexOf(':');
        String user = colon < 0 ? decoded : decoded.substring(0, colon);
        String password = colon < 0 ? "" : decoded.substring(colon + 1);
        if (!user.equals(USER) || !verify(password)) {
            recordFailure(host);
            return Result.BAD_CREDENTIALS;
        }
        recordSuccess(host);
        if (acceptedHeaders.size() > 100) acceptedHeaders.values().removeIf(t -> t < now);
        acceptedHeaders.put(key, now + ACCEPTED_HEADER_MS);
        return Result.OK;
    }

    // ---- throttling ------------------------------------------------------

    private boolean isBlocked(String host) {
        Failures f = failures.get(host);
        return f != null && System.currentTimeMillis() < f.blockedUntil;
    }

    private void recordFailure(String host) {
        long now = System.currentTimeMillis();
        if (failures.size() > 1000) failures.values().removeIf(f -> now > f.blockedUntil && now - f.since > FORGET_FAILURES_MS);
        failures.compute(host, (h, f) -> {
            if (f == null || now - f.since > FORGET_FAILURES_MS) {
                f = new Failures();
                f.since = now;
            }
            if (++f.count >= MAX_FAILURES) {
                f.blockedUntil = now + BLOCK_MS;
                f.count = 0;
                NetUtil.log("Admin login: too many wrong passwords from " + h + ", blocked for " + (BLOCK_MS / 1000) + " s");
            }
            return f;
        });
    }

    private void recordSuccess(String host) {
        failures.remove(host);
    }

    private static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}