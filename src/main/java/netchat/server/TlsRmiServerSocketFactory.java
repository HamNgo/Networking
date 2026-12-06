package netchat.server;

import netchat.common.TlsSupport;

import javax.net.ssl.SSLServerSocket;
import java.io.IOException;
import java.net.ServerSocket;
import java.rmi.server.RMIServerSocketFactory;
import java.security.GeneralSecurityException;

/** RMI server sockets that speak TLS, using the same certificate as the chat connection. */
final class TlsRmiServerSocketFactory implements RMIServerSocketFactory {
    @Override
    public ServerSocket createServerSocket(int port) throws IOException {
        try {
            SSLServerSocket socket = (SSLServerSocket) TlsSupport.serverSocketFactory().createServerSocket(port);
            socket.setEnabledProtocols(TlsSupport.PROTOCOLS);
            return socket;
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot set up TLS: " + e.getMessage(), e);
        }
    }

    // RMI shares one listening socket between all objects exported on the same port, if the factories are equal.
    @Override
    public boolean equals(Object o) {
        return o != null && getClass() == o.getClass();
    }

    @Override
    public int hashCode() {
        return TlsRmiServerSocketFactory.class.hashCode();
    }
}