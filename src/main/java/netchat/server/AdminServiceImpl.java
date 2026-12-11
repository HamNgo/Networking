package netchat.server;

import netchat.common.AdminService;
import netchat.common.NetUtil;
import netchat.common.Protocol;

import java.rmi.NoSuchObjectException;
import java.rmi.RemoteException;
import java.rmi.server.RMIClientSocketFactory;
import java.rmi.server.RMIServerSocketFactory;
import java.rmi.server.RemoteServer;
import java.rmi.server.ServerNotActiveException;
import java.rmi.server.UnicastRemoteObject;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * One admin session. A new object is created for every successful login and only that client gets
 * its stub. As a second safeguard, every call is checked against the address that logged in, and a
 * session that is unused for 30 minutes ends by itself.
 */
public class AdminServiceImpl extends UnicastRemoteObject implements AdminService {
    private static final long serialVersionUID = 1L;
    // The property exists so the expiry can be tested without waiting half an hour.
    private static final long IDLE_MS = Long.getLong("netchat.admin.sessionIdleMs", 30 * 60_000L);

    private final transient ChatServer server;
    private final String loginHost;
    private volatile long lastUse = System.currentTimeMillis();
    private volatile boolean ended;

    AdminServiceImpl(ChatServer server, String loginHost, RMIClientSocketFactory csf, RMIServerSocketFactory ssf)
            throws RemoteException {
        super(Protocol.RMI_PORT, csf, ssf);
        this.server = server;
        this.loginHost = loginHost;
    }

    /** Called at the start of every remote method. */
    private void check() throws RemoteException {
        String caller;
        try {
            caller = RemoteServer.getClientHost();
        } catch (ServerNotActiveException e) {
            throw new RemoteException("Not a remote call");
        }
        long now = System.currentTimeMillis();
        if (ended || now - lastUse > IDLE_MS) {
            end();
            throw new RemoteException("Admin session ended, log in again");
        }
        if (!caller.equals(loginHost)) throw new RemoteException("Not authorized");
        lastUse = now;
    }

    private void end() {
        ended = true;
        try {
            UnicastRemoteObject.unexportObject(this, true);
        } catch (NoSuchObjectException ignored) {
            // already unexported
        }
    }

    @Override
    public List<String> listUsers() throws RemoteException {
        check();
        return new ArrayList<>(server.onlineUsers());
    }

    @Override
    public boolean kick(String user, String reason) throws RemoteException {
        check();
        return server.kick(user, reason == null || reason.isBlank() ? "removed by admin" : reason);
    }

    @Override
    public boolean deleteUser(String user) throws RemoteException {
        check();
        try {
            return server.deleteUser(user);
        } catch (SQLException e) {
            NetUtil.log("Database error while deleting " + user + ": " + e.getMessage());
            throw new RemoteException("Database error, see the server log");
        }
    }

    @Override
    public boolean deleteRoom(String room) throws RemoteException {
        check();
        return server.deleteRoomAsAdmin(room);
    }

    @Override
    public void broadcast(String text) throws RemoteException {
        check();
        server.announce(text);
    }

    @Override
    public String stats() throws RemoteException {
        check();
        return server.stats();
    }

    @Override
    public void changePassword(String oldPassword, String newPassword) throws RemoteException, netchat.common.AuthException {
        check();
        server.adminAuth().changePassword(loginHost, oldPassword, newPassword);
    }

    @Override
    public void logout() throws RemoteException {
        check();
        NetUtil.log("Admin logged out (" + loginHost + ")");
        end();
    }
}