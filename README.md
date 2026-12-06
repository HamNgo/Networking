# NetChat: a Java network programming project

A LAN chat system that uses most of the protocols from the Network Programming syllabus (VKU, Lập trình mạng).
Maven project. Needs JDK 17 or newer and Maven 3.6+. Dependencies: the SQLite JDBC driver and JavaFX (for the graphical client).

## Project layout

```
netchat/
  pom.xml
  src/main/resources/netchat/client/gui/chat.css      the look of the graphical client
  src/main/java/netchat/
    common/   Protocol, NetUtil, TlsSupport, FileNames, Json,
              AdminLogin, AdminService, AuthException, PinnedRmiClientSocketFactory
    server/   ChatServer, ClientHandler, ChatMessage, UdpDiscoveryService,
              MulticastAnnouncer, HttpDashboard, Database, PasswordHasher,
              FileTransferManager, AdminAuth, AdminLoginImpl, AdminServiceImpl,
              TlsRmiServerSocketFactory,
              ChatUser, ApiService, ApiSession, RateWindow                  (REST API)
    client/   ChatConnection, ChatEvents, FileTransfers, DirectChannel   (shared by both clients)
              ChatClient (console), AdminConsole,
              ApiClient, Bot                                              (REST API client and example bot)
    client/gui/  GuiLauncher, ChatApp, LoginView, ChatView, Alerts          (JavaFX client)
```

## Build and run

```
mvn package        # builds target/netchat-1.0-all.jar (your classes + the SQLite driver + JavaFX)

java -cp target/netchat-1.0-all.jar netchat.server.ChatServer                # start the server
java -cp target/netchat-1.0-all.jar netchat.client.ChatClient --register alice   # create an account and log in
java -cp target/netchat-1.0-all.jar netchat.client.ChatClient alice              # log in later (finds the server via UDP discovery)
java -cp target/netchat-1.0-all.jar netchat.client.ChatClient alice 192.168.1.10 # explicit host (or host:port)
java -cp target/netchat-1.0-all.jar netchat.client.AdminConsole [--cert file] [host]   # RMI admin console (asks for the admin password)

java -cp target/netchat-1.0-all.jar netchat.client.gui.GuiLauncher               # graphical client (JavaFX)
mvn javafx:run                                                                    # same, straight from the project
```

`ChatServer` takes optional arguments: `[--reset-admin-password] [tcpPort] [databaseFile]` (defaults: 5000 and `netchat.db` in the current folder).

**On the very first start the server prints a generated admin password, once.** Write it down (see "Admin password and remote administration").

The chat connection is encrypted. The first time the server starts it creates `netchat.cer`, and every client needs a copy of that file in its working folder (see "TLS" below). On the same machine, running the client from the same folder as the server is enough.

In an IDE (IntelliJ, Eclipse, VS Code), open the folder as a Maven project and run the `main` method of each class. The IDE gets the SQLite driver from Maven by itself.
Run the server from the same folder each time, or pass the database file path, otherwise you get a new empty database.

Dashboard: <https://localhost:8080/> (HTTPS, user name `admin`, the admin password). The browser warns that the certificate is not trusted, because it is self-signed: continue anyway, or import `netchat.cer`.

Client commands: plain text = public message to your current room, `/w <user> <text>` = private message,
`/who [room]`, `/rooms`, `/join <room>`, `/leave`, `/private <room>`, `/invite <user> [room]`, `/remove <user> [room]`, `/leaveroom [room]`, `/delroom [room]`, `/members [room]`, `/offline`, `/quit` (see "Rooms and offline messages"),
and for files `/send <user> <file>`, `/accept <id>`, `/reject <id>`, `/cancel <id>` (see "File transfer").
Admin commands: `users`, `kick <user> [reason]`, `deluser <user>`, `say <text>`, `stats`, `quit`.

## Graphical client (JavaFX)

Start it with `mvn javafx:run`, or `java -cp target/netchat-1.0-all.jar netchat.client.gui.GuiLauncher`. It does everything the console client does, with the same server and the same protocol.

- **Login screen:** the server address (empty = find the server on the LAN with UDP discovery, or `host` / `host:port`), the certificate file (`netchat.cer`, with a Browse button), user name and password. The screen is split: a simple brand panel (logo, name, tagline) on the left, the form on the right with *Sign in* / *Create account* tabs. The server address and certificate sit under *Server settings*, which is folded away once the certificate file exists (and opens by itself when connecting fails). The server, certificate path and user name are remembered (never the password). Errors such as a wrong password or a missing certificate appear on the same screen.
- **Chat screen:** rooms on the left (click one to join it, *+ New room* makes another) with the number of people in each, and the list of people online below. Messages are bubbles: yours on the right, others on the left with a coloured avatar, private messages in yellow, system lines in grey. A history line is a little faded. Several messages in a row from the same person (within 3 minutes) are grouped under one name and time; hover over a bubble for the full date. A divider with "Today", "Yesterday" or the date appears when the day changes. Web addresses (`http://` and `https://`) in messages are clickable and open in your browser. *Copy text* is in the right-click menu of a message.
- **Writing:** the ☺ button opens an emoji picker. Up and Down in the message box bring back what you sent earlier. Escape leaves a private chat. (The protocol is one line per message, so there is no multi-line message.)
- **People:** the sidebar has an *Online* and an *Offline* list. Offline people are greyed out; the tooltip says when they were last online, and a double-click writes them a message that is delivered when they log in. The online list shows the room of everybody who is not in your room (*private room* if it is a private room you are not in), and a *BOT* tag for programs using the REST API. Like in Discord, a line just above the message box shows who is typing (animated dots and the name in bold, e.g. **tom** is typing…; sent with the `TYPING` command while you write, at most every 3 seconds). Its space is always reserved, so nothing jumps. A message that contains `@yourname` gets a blue outline and is announced like any new message.
- **Search:** *Search* in the header (or Ctrl+F) shows only the messages of the current conversation that contain the text.
- **Notifications:** when a message, a private message, an announcement or a file offer arrives while the window is not in the front, the title shows the number of unread messages (for example `(3) NetChat — alice`), a short sound plays, and on Windows a desktop notification can appear. By default the desktop notification appears only when somebody mentions you (`@yourname`); *Settings* can change it to every new message or never. A red number next to a name in the list shows unread private messages from that person. Each of these can be switched off in *Settings*, which also holds the *Use dark mode* switch.
- **Reconnecting:** if the connection is lost after you logged in (server restarted, Wi-Fi gone), an orange bar says so and the client tries again after 2, 4, 8 and 16 seconds, then every 30 seconds, with *Retry now* to skip the wait. When it works you are logged in again and back in the room you were in; messages typed meanwhile are not queued (the message box is disabled). For this the password is kept in memory while the window is open (it is never written to disk). If the server refuses the login (for example the account was deleted) the window goes back to the login screen.
- **Private messages:** double-click a name, or right-click it and choose *Message*. A yellow bar shows that you are writing privately; *Cancel* goes back to the room. Messages to people who are offline are kept by the server (see "Rooms and offline messages").
- **Files:** *Send file...* (it sends to the person selected in the list, or to the private chat), or right-click a name and choose *Send a file*. An incoming file appears as a card above the message box with *Accept* and *Decline* (the arrow next to Accept offers *through the server*, the relay), and every running transfer has a progress bar and a *Cancel* button. When a file has arrived, a *FILE* card appears in the conversation with *Open* and *Show in folder* (files downloaded go to the `downloads` folder next to where the GUI was started). *Open* is switched off for file types that can run programs (`.exe`, `.bat`, `.jar`, `.ps1`, `.js`, ...); use *Show in folder* for those. Direct and relay transfers work as described in "File transfer".
- **Private rooms:** *+ New room* has a *Private* checkbox. A private room (padlock in the list) is invite-only. In it the lists show only its members (online and offline) with an *OWNER* tag, the header shows the owner and the member count, the owner gets *+ Invite* (pick anybody with an account, even offline; they get a note at their next login) and can right-click a member to remove them. Everybody in a private room has *Leave room* (also in the right-click menu of the room). With the window in the background, a new message in a room you *follow* plays the sound and adds to the title count like a message in your current room, and a mention can show the Windows notification. You follow the lobby, your private rooms and every public room you have opened at least once (remembered between sessions, per user name). A mention (`@yourname`) gets through from any room, followed or not. In the room list a blue number means new messages you have not seen (rooms you follow, see above); the grey person icon with a number is how many people are in the room right now (hover for a tooltip).
- **Mute:** the *Mute* button in the header (or right-click a room > *Mute this room*) silences a room: no sound, no desktop notification, no title count, no badge. A mention of you (`@yourname`) still comes through. Muted rooms are greyed with a *muted* tag, and the choice is remembered per user name.
- **Reply:** right-click a message > *Reply* starts your message with `@author (re: "the first words…") ` so that everybody sees what you answer (and the author gets a mention). Replying to a private message answers privately. (Messages are one line and have no ids, so this is a quote, not a link to the message.)
- **Download folder:** *Settings > Folder for received files* chooses where accepted files are saved (default: `downloads` next to the program). It applies to the next download.
- **Typing commands still works:** `/join room`, `/leave`, `/w user text`, `/private room`, `/invite user`, `/remove user`, `/leaveroom` and `/delroom`.
- **Light and dark theme** (switch at the top), and *Settings* for the notification and reconnect options (remembered). The look is in one CSS file, `chat.css`: colours are defined once at the top.
- If an admin removes you, the window goes back to the login screen and says why.

How it is built (this is what to explain in the defense): the network code is in `ChatConnection`, which has no user interface at all. It reads the server's lines on a thread of its own and turns each into a method call on the interface `ChatEvents` (`message(from, text)`, `users(list)`, `fileProgress(...)`, ...). The console client and the JavaFX client are two implementations of `ChatEvents`. JavaFX may only be touched from its own thread, so `ChatView` hands every event to `Platform.runLater(...)`. Both clients send with the same methods (`sendPublic`, `join`, `sendFile`, `acceptFile`, ...).

Starting a JavaFX class straight from a jar on the class path fails with "JavaFX runtime components are missing", which is why the jar is started through `GuiLauncher`, a plain class that calls `Application.launch`. Java may print a warning that JavaFX was loaded from the unnamed module; that is harmless. The fat jar contains the JavaFX files for the operating system it was built on, so build it on the system that will run it (Windows here).

## Accounts and storage

- Accounts are stored in SQLite (`netchat.db`). Passwords are never stored: only a random 16-byte salt and a PBKDF2-HMAC-SHA256 hash (600,000 iterations, the count is stored per user so it can be raised later).
- Names are case-insensitive (`Alice` and `alice` are the same account). Names `web`, `admin`, `server`, `system` and `root` are reserved.
- Passwords must be 6-64 characters. A connection is closed after 5 wrong passwords. Login failures do not say whether the name or the password was wrong.
- Public messages are saved per room. The last 100 of a room are kept in memory, and the last 10 are shown to a user after they log in or join the room. Private messages are only saved while the recipient is offline (see below).
- Tables: `users(username, salt, hash, iterations, created_at)`, `messages(id, time, sender, body, room)`, `offline_messages(id, time, sender, recipient, body)`, `settings(key, value)`, `rooms(name, owner, created_at)` and `room_members(room, member, joined_at)` for private rooms. `users` also has `last_seen`. A database made before rooms existed is upgraded automatically: its old messages go to the lobby.

## Rooms and offline messages

**Private rooms**
- `/private <room>` creates an invite-only room that you own and moves you into it. The owner adds people with `/invite <user> [room]` (also people who are offline: they find the room in their list and a note at their next login) and removes them with `/remove <user> [room]`. Membership lasts until the person leaves with `/leaveroom [room]` or the owner removes them, also across logouts and server restarts. If the owner leaves, the member who has been in the room longest becomes the owner; when the last member leaves, the room and its messages are deleted. Account deletion by an admin removes the person from all rooms in the same way.
- Only members can `/join` a private room, see it in `/rooms`, read its history (also over the REST API: `404` for others), or see who is in it (`/who`, `PRESENCE` shows somebody in a private room you are not in as room `-`). `/members [room]` lists owner and members. `/offline` lists the accounts that are offline with their last seen time. At most 50 members per room.

**Rooms**
- Everybody starts in the room `lobby`. `/join <room>` moves you to another room (created the first time anyone joins it), `/leave` takes you back to the lobby, `/rooms` lists the rooms with the number of users in each, and `/who [room]` lists everybody online, or only the users of a room.
- A public message is seen only by the users in the same room. Each room has its own history: the last 10 messages are shown when you join.
- Room names are 2-24 characters: letters of any language (for example `tiếng_việt`), digits and `. _ - + ! ~ ( )`, starting with a letter or digit, not case-sensitive (`Dev` and `dev` are one room). No spaces, commas or colons: the protocol uses them to separate things. (User names are still 2-16 letters, digits or `_`.)
- **Deleting a room:** whoever opens a new public room (or creates a private one) owns it. The owner sees a *Delete room* button in the header (and *Delete this room…* in the room's right-click menu), or types `/delroom [room]`. The room and all its messages are removed, and people in it go back to the lobby. The lobby cannot be deleted. Public rooms that existed before owners were recorded have no owner: only an admin can delete them with `delroom <room>` in the admin console. If an owner's account is deleted, their public rooms become ownerless. Empty public rooms with an owner stay until deleted. There can be at most 100 rooms, so nobody can fill the database with room names.
- The web API and the dashboard work in the lobby. The admin `say` command is an announcement to everyone, in every room.

**Messages to offline users**
- `/w <user> <text>` to a user who exists but is not online is saved. The sender is told (`QUEUED`), and the message is shown when the user next logs in, with the date and time it was sent. If the sender is online at that moment they are told that the messages arrived.
- A user can have at most 50 waiting messages; after that the sender gets an error. A message to a name with no account is refused.
- Waiting messages are removed when they are handed over, and when an admin deletes the account (so a new user of the same name never gets them).

## TLS (encrypted connection)

The TCP chat connection uses TLS (`SSLServerSocket` / `SSLSocket`, TLS 1.3 with TLS 1.2 as fallback). A client that does not speak TLS is refused.

- **Server:** on first start it runs the JDK's `keytool` to create a self-signed certificate (valid 10 years). The private key is stored in `netchat.p12`, the public certificate is exported to `netchat.cer`. Both are created in the folder you start the server from, and reused on later starts. This needs a JDK, not just a JRE.
- **Client:** trusts exactly one certificate, `netchat.cer` from the server ("certificate pinning"). Copy that file to the client's working folder, or give its path: `ChatClient --cert C:\path\to\netchat.cer alice 192.168.1.10`. A different or outdated certificate is refused with an error message, so nobody else can pretend to be the server. Because the certificate is pinned, the hostname is not checked, so it works with any IP address or name.
- **`netchat.p12` is the private key. Never share or commit it.** Only `netchat.cer` is copied to other machines. The key file is protected by the password `changeit`; to use your own, set the environment variable `NETCHAT_KEYSTORE_PASSWORD` before the first start (and again on every later start).
- **If you delete `netchat.p12`:** the server creates a new key and a new `netchat.cer`, and all clients must copy the new certificate.
- **Same certificate everywhere:** the chat (5000), the HTTPS dashboard (8080) and the RMI admin console (1099) all use this one certificate.
- **Not encrypted:** only the UDP discovery replies and the multicast announcements. They carry no secrets (server ports and announcement text), but anyone on the network can read or forge them.
- Windows PowerShell: the commands are the same. If the server prints `keytool not found`, run it with a JDK whose `bin` folder contains `keytool.exe` (check with `java -version` and `where java`).

## Admin password and remote administration

One admin password protects the RMI admin console and the web dashboard and API.

- **Where it comes from:** the first time the server starts it generates a random 14-character password and prints it once in the server window. Only a salted PBKDF2 hash is stored (in the `settings` table of `netchat.db`), so it cannot be shown again. Lost it? Start the server once with `--reset-admin-password` to get a new one (the old one stops working). Or set the environment variable `NETCHAT_ADMIN_PASSWORD` (at least 8 characters), which is used instead.
- **RMI console:** `AdminConsole [--cert netchat.cer] [host]` asks for the password. The registry holds only an `AdminLogin` object with one method, `login(password)`. A correct password returns a personal `AdminService` session object, and that is the only way to reach the admin functions. A session is tied to the address that logged in and ends after 30 minutes without use. Everything runs over TLS and trusts only `netchat.cer`. All RMI objects use port 1099, so one firewall rule is enough.
- **Web dashboard and API:** HTTPS with HTTP Basic authentication (user `admin`). Nothing is served, not even the page, without the password. The browser asks for it by itself.
- **Wrong passwords:** after 5 wrong attempts an address is blocked for 60 seconds, for the console and the web together (HTTP answers `429`). Checking a password takes about 0.3 s on purpose.
- **`deluser <user>`** (in the console, asks for confirmation) deletes an account and disconnects the user if they are online. Their old public messages stay in the history. The name can be registered again.
- **Admin names are not case-sensitive:** `kick BOB` finds `bob`.

## File transfer

Send a file to another online user, up to 10 MB (`Protocol.MAX_FILE_SIZE`):

```
alice> /send bob C:\Users\alice\Documents\report.pdf     (a path with spaces may be written in "quotes")
bob  > * alice wants to send you "report.pdf" (1.2 MB). Type /accept 1 or /reject 1
bob  > /accept 1
alice> * bob received "report.pdf" (1.2 MB, sent directly, checksum verified, 0.3 s)
```

**Two ways to move the bytes**

| | Direct (default) | Relay |
|---|---|---|
| Path of the file | straight from sender to recipient, the server never sees it | through the server over the chat connection, as Base64 lines |
| When | the recipient accepts normally: `/accept 1` | the recipient types `/accept 1 relay`, or the direct connection fails |
| Encryption | AES-256-GCM with a key that is new for every transfer | the TLS chat connection |
| Speed (10 MB, one machine) | about 1 second | about 1.4 seconds, and Base64 adds one third to what is sent |

How a direct transfer starts: the recipient opens a listening port (any free port) and makes up a random 256-bit key, and sends the port and the key in `FILE_ACCEPT`. The server adds the recipient's address, which it knows from the chat connection (the recipient cannot choose it, so nobody can make the sender connect to a third computer), and passes `FILE_DIRECT <id> <host> <port> <key>` to the sender. The sender connects within 5 seconds. If it cannot (a firewall, another network), it says `FILE_VIA <id> relay` and sends through the server instead, without the user doing anything. The recipient's port stays open at most 30 seconds, and only for this one transfer.

The direct stream is a series of frames (see `DirectChannel`): a 4 byte length, then `AES-GCM(type byte + data)`. The nonce is the frame counter and the transfer id is authenticated as extra data, so a frame that is changed, dropped, repeated or reordered fails the check, and a stream that ends before the final checksum frame is an error. A first frame that does not decrypt (a stranger, or a wrong key) is ignored and the recipient keeps waiting for the real sender. The key travels through the TLS chat connection, so the server could in principle know it: the server is trusted, as it is for the relay. The file never passes through it.

**Windows firewall:** the first time you receive a file, Windows may ask whether Java may accept connections on the network. Choose *Private networks*. If you decline, nothing breaks: the sender cannot connect, waits 5 seconds and uses the relay.

- The recipient must accept first. Received files go into a `downloads` folder in the client's working folder. An existing name is never overwritten (`report (1).pdf`).
- `/cancel <id>` stops a transfer from either side. A disconnect, an offer nobody answers within 60 seconds, or 60 seconds without data cancels it automatically. A half-received file is deleted.
- In relay mode the file is sent over the same TLS connection as the chat, as lines of Base64 text (1 KB per line), so chat keeps working while a file is sent. The server only relays: it never stores the file. In direct mode a separate thread and connection carry the file, so chat keeps working too.
- At the end the sender sends a SHA-256 checksum. The receiver compares it with its own, and a damaged or incomplete file is discarded and reported to both sides.
- Safety rules on the server: only the two users of a transfer can act on it, at most 2 transfers per sender and 5 pending offers per recipient, the size is enforced while data arrives (not just announced), and file names are cleaned on the server and again on the receiver (no folders, no `..`, no Windows device names such as `CON`).
- Over a real LAN or Wi-Fi the speed depends on the network. A direct transfer is not limited by the server at all.
- With direct transfers the server's file counter and log still show every transfer (`OK, direct` or `OK, relay`), but it does not see the data, so it cannot check the size while the data arrives. The receiver does this itself and aborts a transfer that sends more than announced.

Messages (each is one line; `tag` is chosen by the sender to match the reply to its request):

| Direction | Message | Meaning |
|---|---|---|
| sender to server | `SENDFILE <tag> <user> <size> <name>` | Offer a file |
| server to sender | `FILE_PENDING <tag> <id> <user>` or `FILE_ERR <tag> <reason>` | Offer delivered, or refused |
| server to recipient | `FILE_OFFER <id> <from> <size> <name>` | Someone wants to send you a file |
| recipient to server | `FILE_ACCEPT <id>` or `FILE_REJECT <id>` | Answer the offer (relay) |
| recipient to server | `FILE_ACCEPT <id> <port> <key>` | Accept, and offer a direct connection: listening on `<port>`, 64 hex digits key |
| server to sender | `FILE_GO <id>` or `FILE_DENIED <id> <user>` | Start sending through the server, or declined |
| server to sender | `FILE_DIRECT <id> <host> <port> <key>` | Connect to the recipient and send the file there |
| sender to server | `FILE_VIA <id> direct\|relay` | After trying to connect: sending directly, or fall back to the relay |
| sender to server, forwarded | `FILE_DATA <id> <base64>` | One chunk |
| sender to server, forwarded | `FILE_END <id> <sha256>` | All data sent, with checksum |
| recipient to server | `FILE_DONE <id> OK\|FAILED` | Result of the checksum check (in direct mode this ends the transfer) |
| server to sender | `FILE_RESULT <id> <user> OK\|FAILED` | Final result |
| either side | `FILE_CANCEL <id>` / server: `FILE_CANCELLED <id> <reason>` | Stop the transfer |

Known limits: both users must be online (offers are not stored), transfers cannot be resumed, direct transfers need the recipient's computer to be reachable from the sender's (same LAN, no blocking firewall; otherwise the relay is used), the sender learns the recipient's IP address in direct mode, and the server has no send queue per client, so a recipient that stops reading from its connection can slow down the server's writes to that user.

## How it maps to the syllabus

| Layer | Syllabus topic | Port | Source |
|---|---|---|---|
| Multithreaded TCP chat server, line-based text protocol | Bài 4: TCP, Client/Server | 5000/tcp | `ChatServer`, `ClientHandler`, `ChatClient` |
| Server discovery (client broadcasts, server replies with its ports) | Bài 5: UDP | 5001/udp | `UdpDiscoveryService`, `ChatClient.discover` |
| Server-wide announcements to every client at once | Bài 6: Multicast | 230.0.0.1:5002/udp | `MulticastAnnouncer`, `ChatClient.startMulticastListener` |
| HTTP/1.1 server written on raw sockets, over TLS (HTTPS) with Basic authentication, dashboard and JSON API | Bài 7: HTTP, Web server | 8080/tcp | `HttpDashboard`, `AdminAuth` |
| Remote admin console: login object returning a session object, RMI over TLS (custom socket factories) | Bài 8: RMI | 1099/tcp | `AdminLogin`, `AdminLoginImpl`, `AdminService`, `AdminServiceImpl`, `AdminConsole`, `PinnedRmiClientSocketFactory`, `TlsRmiServerSocketFactory` |
| Rooms: per-room broadcast, history and membership shared by many threads | Bài 4: TCP, multithreading | 5000/tcp | `ChatServer`, `ClientHandler` |
| Accounts, password hashing, database | Thực hành 8: security | n/a | `Database`, `PasswordHasher` |
| TLS-encrypted chat connection, certificate pinning | Thực hành 8: security | 5000/tcp | `TlsSupport`, `ChatServer`, `ClientHandler`, `ChatClient` |
| File transfer: offer/accept protocol, streaming, checksum, multithreading | Bài 4: TCP, streams | 5000/tcp | `FileTransferManager`, `FileTransfers`, `FileNames` |
| Graphical client: one connection class and an events interface shared by two user interfaces, background reader thread, UI thread hand-over | Bài 4: multithreading, TCP clients | 5000/tcp | `ChatConnection`, `ChatEvents`, `gui/*` |
| REST API for programs: per-user login tokens, JSON written and parsed by hand, long polling for live events, example bot. The same chat functions as the TCP protocol, as a third front door | Bài 7: HTTP; service-oriented architecture (one service, several interfaces) | 8080/tcp | `ApiService`, `ApiSession`, `ChatUser`, `Json`, `ApiClient`, `Bot` |
| Direct file transfer between two clients (the client is a server too), encrypted frames, fallback to the relay | Bài 4: TCP (ServerSocket and Socket on both sides), Thực hành 8: security | any free port/tcp | `FileTransfers`, `DirectChannel` |

Announcements fall back to TCP if multicast is unavailable on the network.

## Chat protocol (TCP inside TLS, one UTF-8 line per message)

| Client to server | Meaning |
|---|---|
| `REGISTER <name> <password>` | Create an account and log in. Name: 2-16 letters, digits or `_` |
| `LOGIN <name> <password>` | Log in. The password may contain spaces |
| `MSG <text>` | Public message |
| `PM <user> <text>` | Private message (stored if the user is offline) |
| `WHO [room]` | List online users, or the users of one room |
| `PRESENCE` | Everybody online with room and kind: `PRESENCE alice:lobby:u,robo:lobby:b` (`u` = person, `b` = program using the REST API) |
| `TYPING` | Tell the others in your room that you are typing. They get `TYPING <name>`. At most one per 2 seconds is passed on; nothing is stored |
| `JOIN <room>` / `LEAVE` / `ROOMS` | Change room, go back to the lobby, list the rooms you can see |
| `PRIVATE <room>` | Create a private room you own and move into it |
| `INVITE <user> [room]` / `REMOVE <user> [room]` | Owner only: add or remove a member (invite works for offline users too) |
| `LEAVEROOM [room]` | Leave a private room for good |
| `DELROOM [room]` | Owner only: delete a room (public or private) with its messages |
| `MEMBERS [room]` | Reply `MEMBERS <room> <owner> a,b,c` (public room: owner `-`) |
| `ACCOUNTS` | Reply `ACCOUNTS name:lastSeenMillis,...` for everybody who is offline (0 = never) |
| `QUIT` | Disconnect |

Server replies: `OK <name>`, `ERR <reason>`, `MSG <from> <text>`, `PM <from> <text>`, `SYS <text>`, `HIST <from> <text>` (earlier message of the room, sent after login or joining), `USERS a,b,c`, `PRESENCE ...`, `TYPING <name>`, `ROOM <name>` (you are now in this room), `ROOMS lobby:2,dev:1,secret:1:po` (third part: `p` private, `o` you own it, also for public rooms), `ACTIVITY <room> [m]` (a message in another room you can see, for unread badges and sounds; `m` = it mentions you with `@yourname`), `MEMBERS ...`, `ACCOUNTS ...`, `QUEUED <user>` (the private message was stored), `OFFLINE <from> <millis> <text>` (a stored private message, sent after login), `KICKED <reason>`, `BYE`.

## HTTP API (admin dashboard)

These paths are for the administrator. (Programs and bots use the REST API below.) All requests use HTTPS and need Basic authentication (user `admin`, the admin password). Without it the answer is `401`.

| Request | Result |
|---|---|
| `GET /` | HTML dashboard (refreshes every 2 s) |
| `GET /api/users` | `{"users":["alice","bob"]}` |
| `GET /api/messages` | Last 50 public messages |
| `GET /api/stats` | Uptime, online users, totals |
| `POST /api/send` | Body is plain text, posted to the chat as user `web` |

```
curl.exe --cacert netchat.cer -u admin:YOUR_ADMIN_PASSWORD https://localhost:8080/api/users
curl.exe --cacert netchat.cer -u admin:YOUR_ADMIN_PASSWORD -X POST -d "hello from curl" https://localhost:8080/api/send
```

(`curl.exe` is for PowerShell, use `curl` on Linux/macOS. `--cacert netchat.cer` makes curl trust the server certificate. curl also checks the host name, which is `localhost` or `127.0.0.1` in the certificate, so from another machine use `-k` for a quick test.) Plain `http://` no longer works on this port.

## REST API for programs and bots

The same chat, reachable by a normal HTTPS request, so a script or a bot can take part without speaking the TCP protocol. Paths start with `/api/v1`, bodies and answers are JSON. Unlike the admin dashboard above, it uses **per-user tokens**: a program logs in with its own account and then sends `Authorization: Bearer <token>`. It cannot use the admin endpoints, and the admin password does not work here.

| Request | Meaning |
|---|---|
| `POST /api/v1/login` `{"name","password"}` | Answer: `{"token","name","room","expiresInSeconds"}` |
| `POST /api/v1/register` `{"name","password"}` | Create the account and log in (`201`) |
| `POST /api/v1/logout` | End the session, the token stops working |
| `GET /api/v1/me` | Your name and room |
| `GET /api/v1/users[?room=dev]` | Online users: `{"users":[names],"details":[{"name","room","bot"}]}` |
| `GET /api/v1/rooms` | `{"rooms":[{"name":"lobby","users":2,"private":false}]}` (private rooms you belong to are included; programs cannot create them) |
| `GET /api/v1/rooms/{room}/messages[?limit=50]` | Recent messages of a room (1-100) |
| `POST /api/v1/rooms/{room}/messages` `{"text"}` | Say something. You must be in that room (`409` otherwise) |
| `POST /api/v1/rooms/{room}/join` | Move to a room (`/rooms/lobby/join` goes back) |
| `POST /api/v1/users/{name}/messages` `{"text"}` | Private message: `200 delivered`, or `202 queued` if the user is offline |
| `GET /api/v1/events?after=N&wait=25` | New events, see below |

**Live updates (long polling).** `GET /events?after=N&wait=25` answers at once if there are events with an id above `N`; otherwise the server holds the request open for up to `wait` seconds (maximum 30) and answers the moment something happens. The answer is `{"events":[...],"next":17,"missed":0}`. Call again with `after=<next>`. Events up to `after` are forgotten by the server, so if an answer is lost, asking again with the old number returns the same events. `missed` counts events dropped because more than 500 were waiting. Event types:

| `type` | Fields | Meaning |
|---|---|---|
| `message` | `room`, `from`, `text` | A public message in your room (including your own) |
| `private` | `from`, `text`, `offline`, `sentAt` (only if offline) | A private message. Messages stored while you were away arrive right after login with `offline:true` |
| `system` | `text` | "bob joined the chat", "bob left the room", ... |
| `room` | `room` | You moved to this room |
| `kicked` | `text` | An admin removed you; the token stops working after this |

Every event has `id` and `time` (milliseconds). A bot should ignore its own messages (they come back as events, like in the TCP client) and anything that is not `message` or `private`.

**Behaviour and limits**
- A logged-in program is online like any user: it shows in the user list and in rooms, other users see "bot joined the chat", and one account can only be online once (login over the API while logged in elsewhere gives `409`).
- Tokens are 256 random bits. The server keeps only their SHA-256 hash, in memory: a restart ends all sessions. A token that is not used for 30 minutes (a waiting long poll counts as use) or is older than 12 hours stops working (`401`).
- 5 wrong passwords from one address block logins from that address for 60 seconds (`429`, `Retry-After`), checked before the slow password hash is computed. Also at most 30 login attempts per minute and 10 new accounts per 10 minutes per address.
- Messages: at most 1000 characters, line breaks and other control characters become spaces (a line break would otherwise let a program forge protocol lines for TCP users). At most 20 messages, private messages and room changes per 10 seconds per user (`429`). The TCP clients have no such rate limit yet.
- Request bodies are limited to 4096 bytes. At most 500 sessions and 200 simultaneous waiting requests.
- API users cannot send or receive files (`FILE_ERR ... is a program using the REST API`).
- Only over HTTPS, with the same certificate as everything else. There is no CORS, so web pages from other sites cannot call it.

**Try it with curl** (PowerShell quoting of JSON is awkward, so put the JSON in files):

```
# login.json:  {"name":"alice","password":"secret1"}
curl.exe --cacert netchat.cer -X POST -d "@login.json" https://localhost:8080/api/v1/register
# the answer contains "token":"..."
$t = "PASTE_THE_TOKEN_HERE"
curl.exe --cacert netchat.cer -H "Authorization: Bearer $t" https://localhost:8080/api/v1/rooms
# say.json:  {"text":"hello from curl"}
curl.exe --cacert netchat.cer -H "Authorization: Bearer $t" -X POST -d "@say.json" https://localhost:8080/api/v1/rooms/lobby/messages
curl.exe --cacert netchat.cer -H "Authorization: Bearer $t" "https://localhost:8080/api/v1/events?after=0&wait=10"
```

**The example bot.** `Bot` logs in through the API, waits with long polling and answers commands starting with `!`, in the room where they were written (or privately, if sent as a private message): `!help`, `!roll [NdM]` (for example `!roll 2d6`), `!time`, `!echo text`, `!remind seconds text` (a private reminder later, at most 1 hour and 20 waiting). It logs in again by itself if the connection drops.

```
copy netchat.cer next to where you run it, then (PowerShell):
$env:NETCHAT_BOT_PASSWORD = "botpass1"
java -cp target/netchat-1.0-all.jar netchat.client.Bot --register robo localhost
java -cp target/netchat-1.0-all.jar netchat.client.Bot robo localhost        # next times
```

Then, in a normal client, type `!roll 2d6` in the lobby. `ApiClient` is a small reusable class (login, say, join, events, ...) for writing your own bot: read `Bot.java` as the example.

**REST and the TCP connection compared.** Both reach the same server functions (`broadcast`, `privateMessage`, `moveToRoom`, ...) through the interface `ChatUser`: a TCP user is a `ClientHandler` with a socket, an API user is an `ApiSession` whose incoming protocol lines are turned into queued events. The difference for the client is the state: a TCP connection *is* the session (login once, the server pushes lines), while every REST request stands alone and carries its identity in the token. The server still remembers the token's session (room, queued events), so REST is stateless for the connection, not for the chat.

## Not done yet (planned layers)

- UDP heartbeat for online/offline presence
- Webhooks (the server calling a bot's URL) as an alternative to long polling; a bot that serves files
- Rate limiting of chat logins per IP address (the 5-attempt limit for user passwords is per connection only; the admin password is limited per address)
- Changing the admin password without restarting the server

## Notes

- Windows: the first time you run the server, Windows Defender Firewall asks whether to allow Java. Allow it on private networks, otherwise other machines cannot connect. In PowerShell, use `curl.exe` instead of `curl` (which is an alias for a different command).
- Windows: if you have VPN, VirtualBox, VMware, Hyper-V or WSL adapters, Java may pick one of them for multicast, and announcements will not reach other machines. Disable those adapters while testing, or make the interface configurable.
- If the server has several network interfaces, start it with `-Djava.rmi.server.hostname=<server-ip>` so RMI clients on other machines can connect (for example `java -Djava.rmi.server.hostname=192.168.1.10 -cp target/netchat-1.0-all.jar netchat.server.ChatServer`).
- The admin console can be started on another machine: copy `netchat.cer` next to it and run `AdminConsole 192.168.1.10`.
- Multicast and broadcast may be blocked on some Wi-Fi networks (for example campus guest networks); the explicit `host` argument and the TCP fallback still work.
- In an IDE console the password is typed in visible text (Java cannot hide it there). In a real terminal (cmd, PowerShell) it is hidden.
- To start over with no accounts or history, stop the server and delete `netchat.db`.
