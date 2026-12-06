package netchat.common;

import java.rmi.Remote;
import java.rmi.RemoteException;

/**
 * The only object registered in the RMI registry. It has one method: log in with the admin
 * password. On success it returns a personal {@link AdminService} session object, which is the
 * only way to reach the admin functions (the "factory" pattern).
 */
public interface AdminLogin extends Remote {
    AdminService login(String password) throws RemoteException, AuthException;
}