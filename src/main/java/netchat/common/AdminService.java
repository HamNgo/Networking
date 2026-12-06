package netchat.common;

import java.rmi.Remote;
import java.rmi.RemoteException;
import java.util.List;

/** Admin functions of the server. Obtained from {@link AdminLogin#login}, never directly. */
public interface AdminService extends Remote {
    List<String> listUsers() throws RemoteException;

    /** Disconnects a user. Returns false if the user is not online. */
    boolean kick(String user, String reason) throws RemoteException;

    /** Deletes a user's account and disconnects them if they are online. Returns false if there is no such account. */
    boolean deleteUser(String user) throws RemoteException;

    /** Deletes a room with its messages (not the lobby); people in it go to the lobby. Returns false if there is no such room. */
    boolean deleteRoom(String room) throws RemoteException;

    /** Sends a server-wide announcement (UDP multicast, with TCP fallback). */
    void broadcast(String text) throws RemoteException;

    String stats() throws RemoteException;

    /** Ends this admin session. */
    void logout() throws RemoteException;
}