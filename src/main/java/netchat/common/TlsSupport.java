package netchat.common;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;

/**
 * TLS setup for the chat connection (JSSE).
 *
 * Server: on first start it creates a self-signed certificate with the JDK's keytool.
 *         The private key stays in netchat.p12 and the public certificate is exported to netchat.cer.
 * Client: trusts exactly one certificate, the netchat.cer file copied from the server
 *         ("certificate pinning"), so nobody else can impersonate the server.
 *         Because of this, the hostname in the certificate is not checked.
 */
public final class TlsSupport {
    private TlsSupport() {}

    public static final String KEYSTORE_FILE = "netchat.p12";
    public static final String CERT_FILE = "netchat.cer";
    public static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

    private static final String ALIAS = "netchat";
    private static final String PASSWORD_ENV = "NETCHAT_KEYSTORE_PASSWORD";
    private static final int CERT_VALIDITY_DAYS = 3650;

    private static SSLServerSocketFactory serverFactory; // created once, shared by chat, HTTPS and RMI

    // ---- server side -----------------------------------------------------

    /** Loads the server key (creating it on first start) and returns a factory for TLS server sockets. */
    public static synchronized SSLServerSocketFactory serverSocketFactory() throws IOException, GeneralSecurityException {
        if (serverFactory == null) serverFactory = loadServerSocketFactory();
        return serverFactory;
    }

    private static SSLServerSocketFactory loadServerSocketFactory() throws IOException, GeneralSecurityException {
        char[] password = keystorePassword().toCharArray();
        Path keystore = Path.of(KEYSTORE_FILE);
        Path cert = Path.of(CERT_FILE);

        boolean newKey = !Files.exists(keystore);
        if (newKey) {
            NetUtil.log("No certificate yet, creating a self-signed one with keytool...");
            runKeytool("-genkeypair", "-alias", ALIAS, "-keyalg", "RSA", "-keysize", "2048",
                    "-validity", String.valueOf(CERT_VALIDITY_DAYS),
                    "-dname", "CN=NetChat",
                    "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                    "-keystore", KEYSTORE_FILE, "-storetype", "PKCS12",
                    "-storepass:env", PASSWORD_ENV, "-keypass:env", PASSWORD_ENV);
        }
        if (newKey || !Files.exists(cert)) {
            Files.deleteIfExists(cert); // a new key must never be paired with an old certificate file
            runKeytool("-exportcert", "-rfc", "-alias", ALIAS, "-file", CERT_FILE,
                    "-keystore", KEYSTORE_FILE, "-storetype", "PKCS12", "-storepass:env", PASSWORD_ENV);
        }

        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, password);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        return context.getServerSocketFactory();
    }

    /** Where clients can find the public certificate to copy. */
    public static Path certificatePath() {
        return Path.of(CERT_FILE).toAbsolutePath();
    }

    /**
     * The keystore password only protects the private key file on disk. Set the environment
     * variable NETCHAT_KEYSTORE_PASSWORD to use your own; the default is fine for a class project.
     */
    private static String keystorePassword() {
        String fromEnv = System.getenv(PASSWORD_ENV);
        return fromEnv != null && !fromEnv.isEmpty() ? fromEnv : "changeit";
    }

    private static void runKeytool(String... args) throws IOException {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", windows ? "keytool.exe" : "keytool");
        if (!Files.exists(keytool)) {
            throw new IOException("keytool not found at " + keytool + ". Run the server with a JDK (not a JRE).");
        }
        String[] command = new String[args.length + 1];
        command[0] = keytool.toString();
        System.arraycopy(args, 0, command, 1, args.length);

        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
        pb.environment().put(PASSWORD_ENV, keystorePassword()); // passed by environment, not on the command line
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes());
        try {
            if (process.waitFor() != 0) throw new IOException("keytool failed: " + output.strip());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while running keytool", e);
        }
    }

    // ---- client side -----------------------------------------------------

    /** Returns a socket factory that trusts only the certificate in {@code certFile}. */
    public static SSLSocketFactory clientSocketFactory(Path certFile) throws IOException, GeneralSecurityException {
        Certificate certificate;
        try (InputStream in = Files.newInputStream(certFile)) {
            certificate = CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry(ALIAS, certificate);

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context.getSocketFactory();
    }
}