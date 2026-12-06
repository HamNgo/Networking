package netchat.server;

import netchat.common.AdminLogin;
import netchat.common.AdminService;
import netchat.common.AuthException;
import netchat.common.NetUtil;
import netchat.common.Protocol;

import java.rmi.RemoteException;
import java.rmi.server.RMIClientSocketFactory;
import java.rmi.server.RMIServerSocketFactory;
import java.rmi.server.RemoteServer;
import java.rmi.server.ServerNotActiveException;
import java.rmi.server.UnicastRemoteObject;

/** Checks the admin password and, if it is right, creates a session for that client. */
final class AdminLoginImpl extends UnicastRemoteObject implements AdminLogin {
    private static final long serialVersionUID = 1L;

    private final transient ChatServer server;
    private final transient AdminAuth auth;
    private final transient RMIClientSocketFactory csf;
    private final transient RMIServerSocketFactory ssf;

    AdminLoginImpl(ChatServer server, AdminAuth auth, RMIClientSocketFactory csf, RMIServerSocketFactory ssf)
            throws RemoteException {
        super(Protocol.RMI_PORT, csf, ssf);
        this.server = server;
        this.auth = auth;
        this.csf = csf;
        this.ssf = ssf;
    }

    @Override
    public AdminService login(String password) throws RemoteException, AuthException {
        String host;
        try {
            host = RemoteServer.getClientHost();
        } catch (ServerNotActiveException e) {
            throw new RemoteException("Not a remote call");
        }
        try {
            auth.checkPassword(host, password);
        } catch (AuthException e) {
            NetUtil.log("Admin login from " + host + " refused: " + e.getMessage());
            throw e;
        }
        NetUtil.log("Admin logged in from " + host);
        return new AdminServiceImpl(server, host, csf, ssf);
    }
}