package netchat.common;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.Serializable;
import java.net.Socket;
import java.nio.file.Path;
import java.rmi.server.RMIClientSocketFactory;
import java.security.GeneralSecurityException;

/**
 * Makes RMI connections use TLS and trust only the server certificate (netchat.cer).
 *
 * The server hands an instance of this class to the client inside every RMI stub. The instance
 * carries no data: the client builds its sockets from the certificate file it has locally.
 * Use {@link #useCertificate(Path)} to choose that file (default: netchat.cer in the working folder).
 */
public final class PinnedRmiClientSocketFactory implements RMIClientSocketFactory, Serializable {
    private static final long serialVersionUID = 1L;

    private static Path certFile = Path.of(TlsSupport.CERT_FILE);
    private static SSLSocketFactory cached;

    public static synchronized void useCertificate(Path file) {
        certFile = file;
        cached = null;
    }

    private static synchronized SSLSocketFactory factory() throws IOException, GeneralSecurityException {
        if (cached == null) cached = TlsSupport.clientSocketFactory(certFile);
        return cached;
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        try {
            SSLSocket socket = (SSLSocket) factory().createSocket(host, port);
            socket.setEnabledProtocols(TlsSupport.PROTOCOLS);
            return socket;
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot set up TLS: " + e.getMessage(), e);
        }
    }

    // RMI compares factories to decide whether connections can be shared, so all instances must be equal.
    @Override
    public boolean equals(Object o) {
        return o != null && getClass() == o.getClass();
    }

    @Override
    public int hashCode() {
        return PinnedRmiClientSocketFactory.class.hashCode();
    }
}