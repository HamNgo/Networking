package netchat.client;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * The encrypted stream used for direct (peer to peer) file transfer.
 *
 * The two clients share a random 256-bit key for this one transfer. The recipient makes it up and
 * hands it to the sender through the TLS chat connection. Nobody else on the network can read or
 * change the stream, and nobody who does not know the key can inject data.
 *
 * Everything on the wire is a sequence of frames:
 * <pre>
 *   4 bytes   length of the encrypted part
 *   n bytes   AES-256-GCM( 1 byte type + payload )
 *             nonce = 4 zero bytes + 8 byte frame counter (0, 1, 2, ...), authenticated extra data = transfer id
 * </pre>
 * Types: HELLO (the transfer id, always the first frame), DATA (a piece of the file, at most 16 KB),
 * END (the SHA-256 of the whole file). Because the nonce is the frame counter, a frame that is
 * dropped, repeated or reordered fails authentication, and a stream that stops before END is an error.
 */
final class DirectChannel {
    static final int KEY_BYTES = 32;
    static final int MAX_PLAIN = 16 * 1024;
    private static final int TAG_BITS = 128;
    private static final int TAG_BYTES = TAG_BITS / 8;
    private static final byte HELLO = 'H';
    private static final byte DATA = 'D';
    private static final byte END = 'E';

    /** What a finished receive produced: the bytes that arrived and the checksum the sender announced. */
    record Result(long received, String sha256) {}

    private final SecretKeySpec key;
    private final long transferId;
    private long counter; // frames sent or received so far (this object is used in one direction only)

    DirectChannel(byte[] keyBytes, long transferId) {
        this.key = new SecretKeySpec(keyBytes, "AES");
        this.transferId = transferId;
    }

    static byte[] newKey() {
        byte[] k = new byte[KEY_BYTES];
        new SecureRandom().nextBytes(k);
        return k;
    }

    static String keyToHex(byte[] key) {
        return HexFormat.of().formatHex(key);
    }

    static byte[] keyFromHex(String hex) {
        byte[] k = HexFormat.of().parseHex(hex);
        if (k.length != KEY_BYTES) throw new IllegalArgumentException("wrong key length");
        return k;
    }

    // ---- sending ---------------------------------------------------------

    /**
     * Sends the file. Throws if the file does not have exactly {@code size} bytes.
     * {@code progress} gets the number of bytes sent so far.
     */
    void sendFile(OutputStream raw, Path file, long size, BooleanSupplier cancelled, LongConsumer progress) throws IOException {
        DataOutputStream out = new DataOutputStream(raw);
        out.flush();
        writeFrame(out, HELLO, ByteBuffer.allocate(8).putLong(transferId).array(), 8);
        MessageDigest digest = sha256();
        byte[] buffer = new byte[MAX_PLAIN];
        long sent = 0;
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while (!cancelled.getAsBoolean() && (n = in.readNBytes(buffer, 0, buffer.length)) > 0) {
                digest.update(buffer, 0, n);
                writeFrame(out, DATA, buffer, n);
                sent += n;
                progress.accept(sent);
                if (sent > size) break; // the file grew while we were reading it
            }
        }
        if (cancelled.getAsBoolean()) return;
        if (sent != size) throw new IOException("the file changed while it was being sent");
        byte[] hash = digest.digest();
        writeFrame(out, END, hash, hash.length);
        out.flush();
    }

    private void writeFrame(DataOutputStream out, byte type, byte[] payload, int length) throws IOException {
        byte[] plain = new byte[1 + length];
        plain[0] = type;
        System.arraycopy(payload, 0, plain, 1, length);
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, plain);
        out.writeInt(encrypted.length);
        out.write(encrypted);
    }

    // ---- receiving -------------------------------------------------------

    /** Reads the first frame. True only if it is a valid HELLO for this transfer, so strangers are turned away. */
    boolean readHello(DataInputStream in) {
        try {
            byte[] plain = readFrame(in);
            return plain.length == 9 && plain[0] == HELLO && ByteBuffer.wrap(plain, 1, 8).getLong() == transferId;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Copies the data frames into {@code sink} until the END frame. Throws on any damaged,
     * missing or surplus data. The caller compares the returned checksum with its own.
     */
    Result readBody(DataInputStream in, OutputStream sink, MessageDigest digest, long expectedSize,
                    BooleanSupplier cancelled, LongConsumer progress) throws IOException {
        long received = 0;
        while (!cancelled.getAsBoolean()) {
            byte[] plain = readFrame(in);
            if (plain.length == 0) throw new IOException("empty frame");
            if (plain[0] == DATA) {
                received += plain.length - 1;
                if (received > expectedSize) throw new IOException("more data arrived than announced");
                sink.write(plain, 1, plain.length - 1);
                digest.update(plain, 1, plain.length - 1);
                progress.accept(received);
            } else if (plain[0] == END && plain.length == 1 + 32) {
                return new Result(received, HexFormat.of().formatHex(plain, 1, plain.length));
            } else {
                throw new IOException("unexpected frame");
            }
        }
        throw new IOException("cancelled");
    }

    private byte[] readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 1 + TAG_BYTES || length > 1 + MAX_PLAIN + TAG_BYTES) throw new IOException("bad frame size");
        byte[] encrypted = new byte[length];
        in.readFully(encrypted);
        return crypt(Cipher.DECRYPT_MODE, encrypted);
    }

    // ---- crypto ----------------------------------------------------------

    private byte[] crypt(int mode, byte[] input) throws IOException {
        try {
            byte[] nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter++).array();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(ByteBuffer.allocate(8).putLong(transferId).array());
            return cipher.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IOException("the data failed its security check (wrong key or tampered)", e);
        }
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has SHA-256
        }
    }
}