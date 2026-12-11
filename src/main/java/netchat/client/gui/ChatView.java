package netchat.client.gui;

import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.beans.binding.Bindings;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Side;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.CustomMenuItem;
import javafx.scene.control.Dialog;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.SplitMenuButton;
import javafx.scene.control.TextField;
import javafx.scene.control.TextFormatter;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.Cursor;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.SVGPath;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.stage.FileChooser;
import javafx.util.Duration;
import netchat.client.ChatConnection;
import netchat.client.ChatEvents;

import java.io.File;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The chat screen: rooms and people on the left, the conversation in the middle, running file
 * transfers above the message box. It implements {@link ChatEvents}: the connection's reader thread
 * calls these methods, and each one hands its work to the JavaFX thread.
 *
 * When the connection drops after a successful login it reconnects by itself (2, 4, 8, 16, then every
 * 30 seconds), logs in again with a resume token (kept in memory only, never the password), and goes back to the room it was in.
 */
final class ChatView extends BorderPane implements ChatEvents {
    /** How to open a connection to the server. Kept by the chat screen so it can reconnect. */
    interface Connector {
        ChatConnection open(ChatEvents events, Consumer<String> status) throws Exception;
    }

    private static final String LOBBY = "lobby";
    private static final String TOAST_MENTION = "Only when someone mentions me (@name)";
    private static final String TOAST_ALL = "For every new message";
    private static final String TOAST_OFF = "Never";
    private static final int MAX_ITEMS = 1000;
    private static final int MAX_INPUT = 1000;
    private static final long SAME_SENDER_MS = 3 * 60_000L;
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"']+");
    /** Files like these can run programs, so the Open button is not offered for them. */
    private static final Set<String> RISKY = Set.of("exe", "bat", "cmd", "com", "msi", "scr", "ps1", "vbs", "vbe", "js",
            "jse", "jar", "lnk", "hta", "reg", "sh", "app", "dll", "cpl", "wsf", "msc", "apk", "pif");
    private static final String[] EMOJI = {"😀", "😂", "😊", "😍", "😎", "🤔", "😢", "😡", "👍", "👎", "👏", "🙏",
            "🎉", "🔥", "✅", "❌", "👋", "💯", "🚀", "😅", "🙌", "😴", "🤝", "👀"};
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter FULL = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH).withZone(ZoneId.systemDefault());

    private enum Kind { MINE, OTHER, PRIVATE_IN, PRIVATE_OUT, SYSTEM, ERROR, ANNOUNCE, DIVIDER, FILE, LOADMORE }

    /** One line of the conversation. {@code file} is only set for a received file. */
    private record Item(Kind kind, String author, String text, long time, boolean history, Path file, boolean mention,
                        long id, long replyTo, boolean edited, String peer) {
        Item(Kind kind, String author, String text, long time, boolean history, Path file, boolean mention,
             long id, long replyTo, boolean edited) {
            this(kind, author, text, time, history, file, mention, id, replyTo, edited, null);
        }

        Item(Kind kind, String author, String text, long time, boolean history) {
            this(kind, author, text, time, history, null, false, 0, 0, false, null);
        }

        Item(Kind kind, String author, String text, long time, boolean history, Path file) {
            this(kind, author, text, time, history, file, false, 0, 0, false, null);
        }

        Item(Kind kind, String author, String text, long time, boolean history, Path file, boolean mention) {
            this(kind, author, text, time, history, file, mention, 0, 0, false, null);
        }
    }

    private record RoomEntry(String name, int users, boolean isPrivate, boolean owner) {}

    private final ChatApp app;
    private final String me;
    private ChatConnection connection;
    private Connector connector;
    private volatile String resumeToken; // from the server after logging in; lets us log in again without the password
    private Consumer<String> loginFailedHandler = reason -> { };
    private boolean connected;     // logged in on a live connection
    private boolean everLoggedIn;
    private boolean reconnecting;  // the connection was lost and we are trying to get it back
    private boolean finished;
    private int attempt;
    private boolean reconnectNote;
    private String lostRoom = LOBBY;
    private String currentRoom = LOBBY;
    private String privateTarget; // null: the window shows the room; otherwise the private conversation with this person
    private final List<Item> stash = new ArrayList<>(); // the room's messages while a private conversation is shown
    private boolean pmMore; // older messages of the open conversation exist
    private boolean roomMore; // older messages of the current room are stored on the server
    private LocalDate lastDay;    // the day of the last message in the list, for date dividers
    private final List<String> sent = new ArrayList<>();
    private int sentIndex;

    private final ObservableList<Item> items = FXCollections.observableArrayList();
    private final FilteredList<Item> shown = new FilteredList<>(items, i -> true);
    private final ListView<Item> chatList = new ListView<>(shown);
    // database search: the hits replace the list while they are shown (the room or conversation is kept in items)
    private final ObservableList<Item> results = FXCollections.observableArrayList();
    private boolean showingResults;
    private long searchToken;
    private long searchCursor;
    private static final String SEARCH_PROMPT = "Search in this conversation";
    private boolean jumpMode;   // the list shows the surroundings of one message (a clicked reply quote)
    private long jumpToken;
    private long jumpTarget;
    private long highlightId;  // the message row that is lit up for a while after a jump
    private final PauseTransition highlightTimer = new PauseTransition(javafx.util.Duration.millis(1000));
    private final Map<Long, QuoteInfo> quoteCache = new HashMap<>(); // replied-to messages that are not loaded
    private final Map<Long, String> quotePending = new HashMap<>(); // id -> scope the question was asked in
    private record QuoteInfo(String from, String text) {}
    private boolean searchPaging; // the request in flight asks for an older page
    private final PauseTransition searchDelay = new PauseTransition(javafx.util.Duration.millis(350));
    private final ObservableList<String> userNames = FXCollections.observableArrayList();
    private final ListView<String> userList = new ListView<>(userNames);
    private final ObservableList<String> offlineNames = FXCollections.observableArrayList();
    private final ListView<String> offlineList = new ListView<>(offlineNames);
    private final Map<String, Long> lastSeen = new HashMap<>();   // offline people: when they were last online
    private List<Account> offlineAccounts = List.of();
    private Set<String> members;     // lower-case names of the members of the current room if it is private, else null
    private String roomOwner;        // owner of the current private room
    private final Map<String, Integer> unreadRooms = new HashMap<>(); // new messages in rooms you are not looking at
    private final Set<String> visitedRooms = new HashSet<>();
    // Leave/Delete room live in the "..." menu of the header (shown only when one of them applies)
    private final MenuItem leaveRoomItem = new MenuItem("Leave room");
    private final MenuItem deleteRoomItem = new MenuItem("Delete room");
    private final MenuButton roomMenu = new MenuButton();
    private final ToggleButton muteButton = new ToggleButton();
    private final Set<String> mutedRooms = new HashSet<>(); // rooms you silenced (remembered per user name)
    private boolean mutedLoaded;
    private final Button inviteButton = new Button("+ Invite");
    private final ObservableList<RoomEntry> roomEntries = FXCollections.observableArrayList();
    private final ListView<RoomEntry> roomList = new ListView<>(roomEntries);
    private final Map<String, Integer> unreadPrivate = new HashMap<>();
    private final Map<String, Presence> presenceByName = new HashMap<>();
    private final Map<String, Long> typingUntil = new HashMap<>(); // who is typing in this room, and until when
    private long lastTypingSent;
    private final Pattern mention;
    private final Label titleLabel = new Label("# " + LOBBY);
    private final Label subtitleLabel = new Label();
    private final TextField input = new TextField();
    private final Button sendButton = new Button("Send");
    private final Button attachButton = new Button("Send file…");
    private final Button emojiButton = new Button("☺");
    private final HBox privateChip = new HBox(8);
    private final HBox replyChip = new HBox(8);
    private final Label replyChipLabel = new Label();
    private long replyId;   // the message being answered, or 0
    private long editId;    // the own message being changed, or 0
    private final Label privateChipLabel = new Label();
    private final HBox searchBar = new HBox(8);
    private final TextField searchField = new TextField();
    private final ToggleButton searchToggle = new ToggleButton();
    private final HBox banner = new HBox(10);
    private final Label bannerLabel = new Label();
    private final Button retryButton = new Button("Retry now");
    private final FlowPane transfersBox = new FlowPane(10, 10);
    private final ScrollPane transfersPane = new ScrollPane(transfersBox);
    private final Map<Long, TransferCard> cards = new HashMap<>();
    private final Timeline refresh = new Timeline(new KeyFrame(Duration.seconds(3), e -> refreshLists()));
    private Timeline countdown;
    private final HBox typingBar = new HBox(8);
    private final TextFlow typingText = new TextFlow();
    private final Circle[] dots = {new Circle(2.5), new Circle(2.5), new Circle(2.5)};
    private final Timeline typingDots = new Timeline(
            new KeyFrame(Duration.millis(0), e -> pulse(0)),
            new KeyFrame(Duration.millis(300), e -> pulse(1)),
            new KeyFrame(Duration.millis(600), e -> pulse(2)),
            new KeyFrame(Duration.millis(900)));
    private final Timeline typingClock = new Timeline(new KeyFrame(Duration.seconds(1), e -> {
        long now = System.currentTimeMillis();
        if (typingUntil.values().removeIf(until -> until < now)) updateTypingBar();
    }));

    ChatView(ChatApp app, String me) {
        this.app = app;
        this.me = me;
        this.mention = Pattern.compile("(?i)(^|\\W)@" + Pattern.quote(me) + "(\\W|$)");
        getStyleClass().add("chat-root");
        setTop(buildHeader());
        setLeft(buildSidebar());
        setCenter(buildConversation());
        refresh.setCycleCount(Timeline.INDEFINITE);
        typingDots.setCycleCount(Timeline.INDEFINITE);
        typingClock.setCycleCount(Timeline.INDEFINITE);
        typingClock.play();
        addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.isShortcutDown() && e.getCode() == KeyCode.F) {
                searchToggle.setSelected(!searchToggle.isSelected());
                toggleSearch();
                e.consume();
            }
        });
        updateSubtitle();
        updateComposer();
    }

    /** Called by the login screen: what to do when the server refuses the login. */
    void onLoginFailed(Consumer<String> handler) {
        this.loginFailedHandler = handler;
    }

    void attach(ChatConnection connection) {
        this.connection = connection;
        applyDownloadFolder();
    }

    /** The folder for received files from the settings (empty = "downloads" next to the program). */
    private void applyDownloadFolder() {
        if (connection == null) return;
        String folder = app.pref("downloadDir", "");
        connection.setDownloadFolder(folder.isBlank() ? null : Path.of(folder));
    }

    // ---- muted rooms -------------------------------------------------------

    private String mutedKey() {
        return "muted." + me.toLowerCase(Locale.ROOT);
    }

    private void loadMuted() {
        if (mutedLoaded) return;
        mutedLoaded = true;
        for (String r : app.pref(mutedKey(), "").split(",")) if (!r.isBlank()) mutedRooms.add(r);
    }

    private boolean isMuted(String room) {
        loadMuted();
        return mutedRooms.contains(room);
    }

    private void setMuted(String room, boolean muted) {
        loadMuted();
        if (muted) mutedRooms.add(room);
        else mutedRooms.remove(room);
        app.prefs(mutedKey(), String.join(",", mutedRooms));
        updateMuteButton();
        roomList.refresh();
    }

    private void updateMuteButton() {
        boolean muted = isMuted(currentRoom);
        muteButton.setSelected(muted);
        muteButton.setAccessibleText(muted ? "Muted" : "Mute"); // the button shows only a bell (slashed when muted)
        muteButton.setGraphic(icon(muted ? "icon-bell-off" : "icon-bell"));
        muteButton.getTooltip().setText(muted ? "This room is muted: no sound, no desktop notification, no title count. Mentions of you still come through. Click to unmute."
                : "Mute this room: no sound, no desktop notification, no title count. Mentions of you still come through.");
    }

    /** What is needed to reconnect: how to reach the server (the password is not kept, see resumeToken). */
    void rememberLogin(Connector connector) {
        this.connector = connector;
    }

    @Override
    public void resumeToken(String token) {
        resumeToken = token;
    }

    /** Called when the window gains or loses the keyboard focus. */
    void windowFocusChanged(boolean focused) {
        if (focused) {
            Alerts.stopFlash();
            if (privateTarget != null && connection != null && connected && unreadPrivate.remove(privateTarget) != null) {
                connection.markPrivateRead(privateTarget); // what came in while the window was in the background is read now
                userList.refresh();
            }
            input.requestFocus();
        }
    }

    /** Ends the connection (closing the window, or going back to the login screen). */
    void shutdown() {
        finished = true;
        refresh.stop();
        typingClock.stop();
        typingDots.stop();
        if (countdown != null) countdown.stop();
        ChatConnection c = connection;
        if (c != null) {
            boolean wasConnected = connected;
            Thread t = new Thread(() -> {
                if (wasConnected) c.send("QUIT");
                c.close();
            }, "gui-disconnect");
            t.setDaemon(true);
            t.start();
        }
    }

    // ---- building the window ----------------------------------------------

    /** A small shape (drawn with CSS, so it follows the theme) used as the picture of a header button. */
    private static Node icon(String shape) {
        Region r = new Region();
        r.getStyleClass().addAll("icon", shape);
        r.setMinSize(18, 18);
        r.setPrefSize(18, 18);
        r.setMaxSize(18, 18);
        return r;
    }

    /** A header button that shows only a picture; the tooltip says what it does. */
    private static void iconButton(javafx.scene.control.ButtonBase b, String shape, String tip) {
        b.getStyleClass().add("icon-button");
        if (shape != null) b.setGraphic(icon(shape));
        if (!tip.isEmpty()) b.setTooltip(new Tooltip(tip));
        b.setAccessibleText(tip);
    }

    private Node buildHeader() {
        titleLabel.setId("roomTitle");
        titleLabel.getStyleClass().add("room-title");
        subtitleLabel.getStyleClass().add("room-subtitle");
        subtitleLabel.setId("roomSubtitle");
        VBox titles = new VBox(1, titleLabel, subtitleLabel);

        Circle dot = new Circle(4);
        dot.getStyleClass().add("secure-dot");
        Label secure = new Label("Encrypted");
        secure.setId("secureLabel");
        secure.setGraphic(dot);
        secure.setGraphicTextGap(6);
        secure.getStyleClass().add("secure-label");
        secure.setTooltip(new Tooltip("The connection is encrypted with TLS and checked against the pinned server certificate."));

        searchToggle.setId("searchToggle");
        iconButton(searchToggle, "icon-search", "Search the stored messages of this room or conversation (Ctrl+F)");
        searchToggle.setOnAction(e -> toggleSearch());

        muteButton.setId("muteButton");
        iconButton(muteButton, "icon-bell", "");
        muteButton.setTooltip(new Tooltip());
        muteButton.setOnAction(e -> setMuted(currentRoom, muteButton.isSelected()));

        Button settings = new Button();
        settings.setId("settingsButton");
        iconButton(settings, "icon-gear", "Settings");
        settings.setOnAction(e -> showSettings());

        roomMenu.setId("roomMenu");
        roomMenu.setGraphic(icon("icon-more"));
        iconButton(roomMenu, null, "Room actions");
        roomMenu.getItems().addAll(leaveRoomItem, deleteRoomItem);
        leaveRoomItem.setId("leaveRoomItem");
        deleteRoomItem.setId("deleteRoomItem");
        leaveRoomItem.setOnAction(e -> confirmLeaveRoom(currentRoom));
        deleteRoomItem.setOnAction(e -> confirmDeleteRoom(currentRoom));
        leaveRoomItem.setVisible(false);
        deleteRoomItem.setVisible(false);
        roomMenu.setVisible(false);
        roomMenu.setManaged(false);

        Button leave = new Button();
        leave.setId("disconnectButton");
        iconButton(leave, "icon-power", "Disconnect and go back to the sign-in screen");
        leave.setOnAction(e -> app.showLogin(null));

        HBox header = new HBox(4, titles, spacer(), secure, searchToggle, muteButton, settings, roomMenu, leave);
        HBox.setMargin(secure, new Insets(0, 10, 0, 0));
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("header");
        return header;
    }

    private Node buildSidebar() {
        Label roomsTitle = new Label("ROOMS");
        roomsTitle.getStyleClass().add("section-title");
        roomList.setId("roomList");
        roomList.getStyleClass().add("side-list");
        roomList.setCellFactory(lv -> new RoomCell());
        // As tall as its rooms (at most 6 rows), so no empty gap opens up between rooms and people.
        roomList.prefHeightProperty().bind(Bindings.createDoubleBinding(
                () -> Math.min(6, Math.max(1, roomEntries.size())) * 34.0 + 6, roomEntries));
        roomList.minHeightProperty().bind(roomList.prefHeightProperty()); // never squeezed by the people lists
        Button newRoom = new Button("+ New room");
        newRoom.setId("newRoomButton");
        newRoom.getStyleClass().add("link-button");
        newRoom.setOnAction(e -> askForRoom());
        HBox roomsHeader = new HBox(roomsTitle, spacer(), newRoom);
        roomsHeader.setAlignment(Pos.CENTER_LEFT);

        Label usersTitle = new Label("ONLINE");
        usersTitle.getStyleClass().add("section-title");
        inviteButton.setId("inviteButton");
        inviteButton.getStyleClass().add("link-button");
        inviteButton.setVisible(false);
        inviteButton.setManaged(false);
        inviteButton.setOnAction(e -> askInvite());
        HBox usersHeader = new HBox(usersTitle, spacer(), inviteButton);
        usersHeader.setAlignment(Pos.CENTER_LEFT);
        userList.setId("userList");
        userList.getStyleClass().add("side-list");
        userList.setCellFactory(lv -> new UserCell(false));
        userList.setPlaceholder(new Label("Nobody else is online"));
        userList.setPrefHeight(60); // the two people lists share what is left
        VBox.setVgrow(userList, Priority.ALWAYS);

        Label offlineTitle = new Label("OFFLINE");
        offlineTitle.getStyleClass().add("section-title");
        offlineList.setId("offlineList");
        offlineList.getStyleClass().add("side-list");
        offlineList.setCellFactory(lv -> new UserCell(true));
        offlineList.setPlaceholder(new Label("Everybody is online"));
        offlineList.setPrefHeight(60);
        VBox.setVgrow(offlineList, Priority.ALWAYS);

        VBox side = new VBox(8, roomsHeader, roomList, spacerV(6), usersHeader, userList, offlineTitle, offlineList);
        side.getStyleClass().add("sidebar");
        side.setPrefWidth(250);
        side.setMinWidth(220);
        return side;
    }

    private Node buildConversation() {
        // reconnect banner
        bannerLabel.setId("bannerLabel");
        bannerLabel.getStyleClass().add("banner-text");
        retryButton.setId("retryButton");
        retryButton.setOnAction(e -> {
            if (countdown != null) countdown.stop();
            attemptReconnect();
        });
        banner.setId("banner");
        banner.getStyleClass().add("banner");
        banner.getChildren().addAll(bannerLabel, spacer(), retryButton);
        banner.setAlignment(Pos.CENTER_LEFT);
        banner.setVisible(false);
        banner.setManaged(false);

        // search bar
        searchField.setId("searchField");
        searchField.setPromptText(SEARCH_PROMPT);
        HBox.setHgrow(searchField, Priority.ALWAYS);
        searchField.textProperty().addListener((o, a, b) -> applySearch());
        searchDelay.setOnFinished(e -> runSearch());
        highlightTimer.setOnFinished(e -> {
            highlightId = 0;
            chatList.refresh();
        });
        searchField.setOnAction(e -> {
            searchDelay.stop();
            runSearch();
        });
        searchField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                searchToggle.setSelected(false);
                toggleSearch();
            }
        });
        Button closeSearch = new Button("Close");
        closeSearch.getStyleClass().add("link-button");
        closeSearch.setOnAction(e -> {
            searchToggle.setSelected(false);
            toggleSearch();
        });
        searchBar.getChildren().addAll(searchField, closeSearch);
        searchBar.setAlignment(Pos.CENTER_LEFT);
        searchBar.getStyleClass().add("search-bar");
        searchBar.setVisible(false);
        searchBar.setManaged(false);

        chatList.setId("chatList");
        chatList.getStyleClass().add("chat-list");
        chatList.setFocusTraversable(false);
        chatList.setCellFactory(lv -> new MessageCell());
        chatList.setPlaceholder(new Label("No messages yet. Say hello!"));
        VBox.setVgrow(chatList, Priority.ALWAYS);

        privateChip.setId("privateChip");
        privateChip.getStyleClass().add("private-chip");
        Button clear = new Button("Cancel");
        clear.setId("privateCancel");
        clear.getStyleClass().add("link-button");
        clear.setOnAction(e -> setPrivateTarget(null));
        privateChip.getChildren().addAll(privateChipLabel, clear);
        privateChip.setAlignment(Pos.CENTER_LEFT);

        attachButton.setId("attachButton");
        attachButton.setOnAction(e -> chooseFile(null));
        emojiButton.setId("emojiButton");
        emojiButton.setTooltip(new Tooltip("Emoji"));
        emojiButton.setOnAction(e -> showEmoji());

        input.setId("input");
        input.setTextFormatter(new TextFormatter<String>(c -> c.getControlNewText().length() <= MAX_INPUT ? c : null));
        input.setOnAction(e -> submit());
        input.setOnKeyPressed(this::inputKey);
        input.textProperty().addListener((o, was, text) -> {
            long now = System.currentTimeMillis();
            if (connected && connection != null && privateTarget == null && !text.isBlank() && !text.startsWith("/")
                    && text.length() > was.length() && now - lastTypingSent > 3000) {
                lastTypingSent = now;
                connection.typing();
            }
        });
        replyChip.setId("replyChip");
        replyChip.getStyleClass().add("private-chip");
        Button cancelReply = new Button("Cancel");
        cancelReply.setId("replyCancel");
        cancelReply.getStyleClass().add("link-button");
        cancelReply.setOnAction(e -> cancelCompose(true));
        replyChip.getChildren().addAll(replyChipLabel, cancelReply);
        replyChip.setAlignment(Pos.CENTER_LEFT);
        replyChip.setVisible(false);
        replyChip.setManaged(false);
        HBox.setHgrow(input, Priority.ALWAYS);
        sendButton.setId("sendButton");
        sendButton.getStyleClass().add("primary");
        sendButton.setOnAction(e -> submit());
        HBox composer = new HBox(8, attachButton, emojiButton, input, sendButton);
        composer.setAlignment(Pos.CENTER);
        composer.getStyleClass().add("composer");

        transfersBox.getStyleClass().add("transfers");
        transfersPane.setId("transfersPane");
        transfersPane.setFitToWidth(true);
        transfersPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        transfersPane.getStyleClass().add("transfers-pane");
        transfersPane.prefViewportHeightProperty().bind(transfersBox.heightProperty()); // as tall as its cards
        transfersPane.setMaxHeight(220);
        transfersPane.setVisible(false);
        transfersPane.setManaged(false);

        HBox dotsBox = new HBox(3, dots);
        dotsBox.setAlignment(Pos.CENTER);
        for (Circle c : dots) c.getStyleClass().add("typing-dot");
        typingText.setId("typingText");
        typingBar.getChildren().addAll(dotsBox, typingText);
        typingBar.setId("typingBar");
        typingBar.setAlignment(Pos.CENTER_LEFT);
        typingBar.getStyleClass().add("typing-bar");
        typingBar.setMinHeight(22);
        typingBar.setPrefHeight(22);
        typingBar.setOpacity(0);
        typingBar.setMouseTransparent(true);

        VBox box = new VBox(banner, searchBar, chatList, typingBar, transfersPane, privateChip, replyChip, composer);
        box.getStyleClass().add("conversation");
        return box;
    }

    private static Region spacer() {
        Region r = new Region();
        HBox.setHgrow(r, Priority.ALWAYS);
        return r;
    }

    private static Region spacerV(double h) {
        Region r = new Region();
        r.setMinHeight(h);
        return r;
    }

    /** Gives a dialog the app's look (and dark mode). */
    private void themed(Dialog<?> dialog) {
        dialog.initOwner(app.stage());
        dialog.getDialogPane().getStylesheets().add(ChatApp.STYLESHEET);
        if (app.isDark()) dialog.getDialogPane().getStyleClass().add("dark");
    }

    // ---- what the user does -------------------------------------------------

    private void submit() {
        String text = input.getText().strip();
        if (text.isEmpty() || connection == null || !connected) return;
        input.clear();
        sent.add(text);
        if (sent.size() > 30) sent.remove(0);
        sentIndex = sent.size();
        if (editId > 0 && !text.startsWith("/")) {
            if (privateTarget != null) connection.editPrivate(editId, text);
            else connection.edit(editId, text);
            cancelCompose(false);
        } else if (replyId > 0 && !text.startsWith("/")) {
            if (privateTarget != null) connection.replyPrivate(replyId, text);
            else connection.reply(replyId, text);
            cancelCompose(false);
        } else if (text.startsWith("/")) {
            command(text);
        } else if (privateTarget != null) {
            sendPrivate(privateTarget, text);
        } else {
            connection.sendPublic(text);
        }
    }

    /** Up and Down bring back earlier messages, Escape leaves a private chat. */
    private void inputKey(KeyEvent e) {
        if (e.getCode() == KeyCode.UP && !sent.isEmpty()) {
            sentIndex = Math.max(0, sentIndex - 1);
            input.setText(sent.get(sentIndex));
            input.positionCaret(input.getText().length());
            e.consume();
        } else if (e.getCode() == KeyCode.DOWN && !sent.isEmpty()) {
            sentIndex = Math.min(sent.size(), sentIndex + 1);
            input.setText(sentIndex == sent.size() ? "" : sent.get(sentIndex));
            input.positionCaret(input.getText().length());
            e.consume();
        } else if (e.getCode() == KeyCode.ESCAPE && (replyId > 0 || editId > 0)) {
            cancelCompose(true);
            e.consume();
        } else if (e.getCode() == KeyCode.ESCAPE && privateTarget != null) {
            setPrivateTarget(null);
            e.consume();
        }
    }

    /** A few typed commands still work, for people who prefer the keyboard. */
    private void command(String text) {
        String[] p = text.split("\\s+", 3);
        switch (p[0]) {
            case "/join" -> {
                if (p.length < 2) addSystem("Usage: /join <room>");
                else connection.join(p[1]);
            }
            case "/leave" -> connection.leave();
            case "/private" -> {
                if (p.length < 2) addSystem("Usage: /private <room>");
                else connection.createPrivateRoom(p[1]);
            }
            case "/invite" -> {
                if (p.length < 2) addSystem("Usage: /invite <user>");
                else connection.invite(p[1], null);
            }
            case "/remove" -> {
                if (p.length < 2) addSystem("Usage: /remove <user>");
                else connection.removeMember(p[1], null);
            }
            case "/leaveroom" -> connection.leaveRoom(null);
            case "/delroom" -> connection.deleteRoom(null);
            case "/w" -> {
                if (p.length < 3) addError("Usage: /w <user> <text>");
                else sendPrivate(p[1], p[2]);
            }
            default -> addError("Unknown command. Try /join <room>, /private <room>, /invite <user>, /leave or /w <user> <text>.");
        }
    }

    private void sendPrivate(String user, String text) {
        connection.sendPrivate(user, text); // the server answers with the stored message (and its id)
    }

    /** Opens the private conversation with {@code user} (its stored history is loaded), or null to go back to the room. */
    private void setPrivateTarget(String user) {
        closeSearch();
        quoteCache.clear();
        quotePending.clear();
        cancelCompose(true);
        if (user == null) {
            if (privateTarget == null) return;
            privateTarget = null;
            items.clear();
            lastDay = null;
            List<Item> back = new ArrayList<>(stash);
            stash.clear();
            if (roomMore) items.add(new Item(Kind.LOADMORE, "", "", 0, false));
            for (Item i : back) append(i);
            unreadRooms.remove(currentRoom);
            titleLabel.setText("# " + currentRoom);
            updateSubtitle();
            roomList.refresh();
            scrollToEnd();
        } else {
            if (privateTarget == null) {
                for (Item i : items) if (i.kind() != Kind.DIVIDER && i.kind() != Kind.ERROR && !isPrivateKind(i.kind())) stash.add(i);
            }
            privateTarget = user;
            items.clear();
            lastDay = null;
            pmMore = false;
            unreadPrivate.remove(user);
            titleLabel.setText("@ " + user);
            subtitleLabel.setText("Private conversation · stored on the server");
            if (connection != null && connected) connection.privateHistory(user, 0); // also marks it read
        }
        userList.refresh();
        offlineList.refresh();
        updateComposer();
        input.requestFocus();
    }

    /** "Load earlier messages": the page before the oldest message shown (of the conversation or of the room). */
    private void loadEarlier() {
        if (connection == null || !connected) return;
        for (Item i : items) {
            if (i.id() <= 0) continue;
            if (privateTarget != null && isPrivateKind(i.kind())) {
                connection.privateHistory(privateTarget, i.id());
                return;
            }
            if (privateTarget == null && (i.kind() == Kind.MINE || i.kind() == Kind.OTHER)) {
                connection.roomHistory(currentRoom, i.id());
                return;
            }
        }
    }

    private static String snippet(String text, int max) {
        String s = text.strip().replaceAll("\\s+", " ");
        return s.length() > max ? s.substring(0, max - 1) + "…" : s;
    }

    /** Leaves reply or edit mode. {@code clearText} also empties the input (Cancel, Esc). */
    private void cancelCompose(boolean clearText) {
        boolean was = replyId > 0 || editId > 0;
        replyId = 0;
        editId = 0;
        if (was && clearText) input.clear();
        updateComposer();
    }

    private void startReplyTo(Item item) {
        if (connection == null || !connected || item.id() <= 0) return;
        cancelCompose(true);
        replyId = item.id();
        updateComposer();
        input.requestFocus();
    }

    private void startEditing(Item item) {
        if (connection == null || !connected || item.id() <= 0) return;
        cancelCompose(true);
        editId = item.id();
        input.setText(item.text());
        updateComposer();
        input.requestFocus();
        input.positionCaret(item.text().length());
    }

    private Item findItem(long id) {
        if (id <= 0) return null;
        for (Item i : items) if (i.id() == id && isBubble(i.kind())) return i;
        for (Item i : results) if (i.id() == id && isBubble(i.kind())) return i;
        return null;
    }

    private void updateComposer() {
        boolean composing = replyId > 0 || editId > 0;
        replyChip.setVisible(composing);
        replyChip.setManaged(composing);
        if (editId > 0) {
            replyChipLabel.setText("Editing your message (Enter to save, Esc to cancel)");
        } else if (replyId > 0) {
            Item o = findItem(replyId);
            replyChipLabel.setText(o == null ? "Replying to a message" : "Replying to " + o.author() + ": " + snippet(o.text(), 50));
        }
        boolean priv = privateTarget != null;
        privateChip.setVisible(priv);
        privateChip.setManaged(priv);
        privateChipLabel.setText(priv ? "Private conversation with " + privateTarget : "");
        input.setPromptText(priv ? "Message " + privateTarget + " (only they will see it)" : "Message # " + currentRoom);
    }

    private void setComposerEnabled(boolean enabled) {
        input.setDisable(!enabled);
        sendButton.setDisable(!enabled);
        attachButton.setDisable(!enabled);
        emojiButton.setDisable(!enabled);
    }

    private void askForRoom() {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("New room");
        dialog.setHeaderText("Join or create a room");
        themed(dialog);
        TextField name = new TextField();
        name.setId("newRoomName");
        name.setPromptText("Letters, digits and . _ - + ! ~ ( )");
        CheckBox isPrivate = new CheckBox("Private: only people I invite can join");
        isPrivate.setId("newRoomPrivate");
        Label hint = new Label("If a public room with this name exists, you simply join it.");
        hint.getStyleClass().add("login-subheading");
        hint.setWrapText(true);
        VBox content = new VBox(10, new Label("Name"), name, isPrivate, hint);
        content.setPrefWidth(340);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Platform.runLater(name::requestFocus);
        dialog.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> {
            String room = name.getText().strip();
            if (room.isEmpty() || connection == null || !connected) return;
            if (isPrivate.isSelected()) connection.createPrivateRoom(room);
            else connection.join(room);
        });
    }

    /** Owner of a private room: choose somebody (online or offline) to add. */
    private void askInvite() {
        if (members == null || connection == null || !connected) return;
        Set<String> everybody = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        everybody.addAll(presenceByName.keySet());
        for (Account a : offlineAccounts) everybody.add(a.name());
        everybody.removeIf(n -> members.contains(n.toLowerCase(Locale.ROOT)));
        if (everybody.isEmpty()) {
            Alert alert = new Alert(Alert.AlertType.INFORMATION, "Everybody who has an account is already in this room.");
            alert.setHeaderText("Nobody left to invite");
            themed(alert);
            alert.showAndWait();
            return;
        }
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("Invite to # " + currentRoom);
        dialog.setHeaderText("Who should be added to this private room?");
        themed(dialog);
        ListView<String> choices = new ListView<>(FXCollections.observableArrayList(everybody));
        choices.setId("inviteChoices");
        choices.setPrefSize(300, 220);
        choices.getSelectionModel().selectFirst();
        choices.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2 && choices.getSelectionModel().getSelectedItem() != null) {
                ((Button) dialog.getDialogPane().lookupButton(ButtonType.OK)).fire();
            }
        });
        Label note = new Label("People who are offline can be invited too. They get a note when they log in.");
        note.getStyleClass().add("login-subheading");
        note.setWrapText(true);
        dialog.getDialogPane().setContent(new VBox(8, choices, note));
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> {
            String who = choices.getSelectionModel().getSelectedItem();
            if (who != null && connection != null && connected) connection.invite(who, currentRoom);
        });
    }

    private void confirmLeaveRoom(String room) {
        if (connection == null || !connected) return;
        boolean owner = room.equals(currentRoom) && me.equalsIgnoreCase(roomOwner);
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "You can only come back if the owner invites you again."
                + (owner ? "\nYou are the owner: the role passes to the member who has been in the room longest." : ""),
                ButtonType.OK, ButtonType.CANCEL);
        alert.setHeaderText("Leave # " + room + " for good?");
        themed(alert);
        alert.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> connection.leaveRoom(room));
    }

    /** Starts a message that quotes another one: "@bob (re: "the first words…") ". Messages are one line, so the quote is short. */
    private void confirmDeleteMessage(Item item) {
        if (connection == null || !connected) return;
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, snippet(item.text(), 80), ButtonType.OK, ButtonType.CANCEL);
        alert.setHeaderText(isPrivateKind(item.kind()) ? "Delete this message for both of you?" : "Delete this message for everybody?");
        themed(alert);
        alert.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> {
            if (isPrivateKind(item.kind())) connection.deletePrivate(item.id());
            else connection.deleteMessage(item.id());
        });
    }

    private void confirmDeleteRoom(String room) {
        if (connection == null || !connected) return;
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "All its messages are deleted for everybody and cannot be restored. "
                + "People who are in the room go back to the lobby.", ButtonType.OK, ButtonType.CANCEL);
        alert.setHeaderText("Delete # " + room + "?");
        themed(alert);
        alert.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> connection.deleteRoom(room));
    }

    private void confirmRemove(String user) {
        if (connection == null || !connected) return;
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, user + " will lose access to the room and its messages until you invite them again.",
                ButtonType.OK, ButtonType.CANCEL);
        alert.setHeaderText("Remove " + user + " from # " + currentRoom + "?");
        themed(alert);
        alert.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> connection.removeMember(user, currentRoom));
    }

    /** Chooses a file and offers it to {@code user}, or to the private target / the selected person if null. */
    private void chooseFile(String user) {
        String to = user != null ? user : privateTarget != null ? privateTarget : userList.getSelectionModel().getSelectedItem();
        if (to == null || to.equalsIgnoreCase(me)) {
            Alert alert = new Alert(Alert.AlertType.INFORMATION, "Select the person who should get the file in the Online list first.");
            alert.setHeaderText("Who is it for?");
            themed(alert);
            alert.showAndWait();
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Send a file to " + to + " (up to 10 MB)");
        File file = chooser.showOpenDialog(app.stage());
        if (file != null && connection != null && connected) connection.sendFile(to, file.toPath());
    }

    private void pulse(int active) {
        for (int i = 0; i < dots.length; i++) dots[i].setOpacity(i == active ? 1.0 : 0.35);
    }

    private void showEmoji() {
        GridPane grid = new GridPane();
        grid.setHgap(2);
        grid.setVgap(2);
        grid.setPadding(new Insets(6));
        ContextMenu menu = new ContextMenu();
        for (int i = 0; i < EMOJI.length; i++) {
            String emoji = EMOJI[i];
            Button b = new Button(emoji);
            b.getStyleClass().add("emoji-button");
            b.setOnAction(e -> {
                input.insertText(input.getCaretPosition(), emoji);
                menu.hide();
                input.requestFocus();
            });
            grid.add(b, i % 8, i / 8);
        }
        CustomMenuItem item = new CustomMenuItem(grid, false);
        item.getStyleClass().add("emoji-item");
        menu.getItems().add(item);
        menu.show(emojiButton, Side.TOP, 0, 0);
    }

    private void showSettings() {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("Settings");
        dialog.setHeaderText("Appearance, notifications and connection");
        themed(dialog);
        CheckBox sound = new CheckBox("Play a sound when a message arrives while the window is in the background");
        sound.setSelected(app.setting("sound"));
        CheckBox count = new CheckBox("Flash the taskbar button when a message arrives while the window is in the background (Windows)");
        count.setSelected(app.setting("notify"));
        // radio buttons, not a drop-down: a drop-down opens in its own window, which does not get the theme
        javafx.scene.control.ToggleGroup toastGroup = new javafx.scene.control.ToggleGroup();
        javafx.scene.control.RadioButton toastMention = new javafx.scene.control.RadioButton(TOAST_MENTION);
        javafx.scene.control.RadioButton toastAll = new javafx.scene.control.RadioButton(TOAST_ALL);
        javafx.scene.control.RadioButton toastOff = new javafx.scene.control.RadioButton(TOAST_OFF);
        toastMention.setId("toastMention");
        for (javafx.scene.control.RadioButton r : new javafx.scene.control.RadioButton[] {toastMention, toastAll, toastOff}) r.setToggleGroup(toastGroup);
        switch (app.choice("toastMode", "mention")) {
            case "all" -> toastAll.setSelected(true);
            case "off" -> toastOff.setSelected(true);
            default -> toastMention.setSelected(true);
        }
        Label toastLabel = new Label("Windows desktop notifications");
        toastLabel.getStyleClass().add("field-label");
        VBox toastRow = new VBox(6, toastLabel, toastMention, toastAll, toastOff);
        toastRow.setPadding(new Insets(4, 0, 4, 0));
        CheckBox dark = new CheckBox("Use dark mode");
        dark.setId("darkMode");
        dark.setSelected(app.isDark());
        CheckBox reconnect = new CheckBox("Reconnect automatically when the connection is lost");
        reconnect.setSelected(app.setting("reconnect"));
        Button testToast = new Button("Send a test notification");
        testToast.setId("testNotification");
        Label testResult = new Label();
        testResult.setWrapText(true);
        testResult.setMaxWidth(380);
        testResult.getStyleClass().add("login-subheading");
        testResult.setId("testResult");
        testToast.setOnAction(e -> {
            Alerts.sound();
            Alerts.toast("NetChat", "This is a test notification.", msg -> Platform.runLater(() -> testResult.setText(msg)));
        });
        toastRow.getChildren().addAll(testToast, testResult);
        Label folderLabel = new Label("Folder for received files");
        folderLabel.getStyleClass().add("field-label");
        String[] folder = {app.pref("downloadDir", "")};
        Label folderPath = new Label(folder[0].isBlank() ? "downloads (next to the program)" : folder[0]);
        folderPath.setId("downloadPath");
        folderPath.setWrapText(true);
        folderPath.setMaxWidth(380);
        Button chooseFolder = new Button("Choose…");
        chooseFolder.setId("chooseDownloads");
        chooseFolder.setOnAction(e -> {
            javafx.stage.DirectoryChooser chooser = new javafx.stage.DirectoryChooser();
            chooser.setTitle("Folder for received files");
            java.io.File now = folder[0].isBlank() ? null : new java.io.File(folder[0]);
            if (now != null && now.isDirectory()) chooser.setInitialDirectory(now);
            java.io.File chosen = chooser.showDialog(dialog.getDialogPane().getScene().getWindow());
            if (chosen != null) {
                folder[0] = chosen.getPath();
                folderPath.setText(folder[0]);
            }
        });
        Button defaultFolder = new Button("Use default");
        defaultFolder.setOnAction(e -> {
            folder[0] = "";
            folderPath.setText("downloads (next to the program)");
        });
        VBox folderBox = new VBox(6, folderLabel, folderPath, new HBox(8, chooseFolder, defaultFolder));
        folderBox.setPadding(new Insets(4, 0, 4, 0));
        Button blockedButton = new Button("Blocked people…");
        blockedButton.setId("blockedPeople");
        blockedButton.setOnAction(e -> showBlocked());
        VBox content = new VBox(10, dark, sound, count, toastRow, reconnect, folderBox, blockedButton);
        content.setPadding(new Insets(6, 0, 0, 0));
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> {
            app.setSetting("sound", sound.isSelected());
            app.setSetting("notify", count.isSelected());
            app.setChoice("toastMode", toastAll.isSelected() ? "all" : toastOff.isSelected() ? "off" : "mention");
            app.setSetting("reconnect", reconnect.isSelected());
            if (dark.isSelected() != app.isDark()) app.setDark(dark.isSelected());
            app.prefs("downloadDir", folder[0]);
            applyDownloadFolder();
        });
    }

    private void toggleSearch() {
        boolean on = searchToggle.isSelected();
        searchBar.setVisible(on);
        searchBar.setManaged(on);
        if (on) {
            searchField.requestFocus();
        } else {
            searchField.clear();
            input.requestFocus();
        }
        applySearch();
    }

    private void applySearch() {
        searchDelay.stop();
        boolean on = searchToggle.isSelected();
        String q = on ? searchField.getText().strip() : "";
        if (q.isEmpty()) {
            if (on && jumpMode) return; // the surroundings of a message stay until something is searched or the bar is closed
            leaveResults();
            shown.setPredicate(i -> true);
            scrollToEnd();
        } else if (connection != null && connected) {
            shown.setPredicate(i -> true);
            searchDelay.playFromStart(); // the server searches everything that is stored, a moment after typing stops
        } else { // offline: filter what is in the window
            leaveResults();
            String needle = q.toLowerCase(Locale.ROOT);
            shown.setPredicate(i -> i.kind() != Kind.DIVIDER && (i.text().toLowerCase(Locale.ROOT).contains(needle)
                    || i.author().toLowerCase(Locale.ROOT).contains(needle)));
        }
    }

    private void closeSearch() {
        if (!searchToggle.isSelected() && !showingResults) return;
        searchToggle.setSelected(false);
        toggleSearch();
    }

    private void runSearch() {
        String q = searchField.getText().strip();
        if (!searchToggle.isSelected() || q.isEmpty() || connection == null || !connected) return;
        if (q.length() > 100) q = q.substring(0, 100);
        searchToken++;
        searchPaging = false;
        connection.search(searchToken, privateTarget != null ? "@" + privateTarget : currentRoom, 0, q);
    }

    private void leaveResults() {
        searchToken++; // answers still on their way are ignored
        if (!showingResults) return;
        showingResults = false;
        endJump();
        chatList.setItems(shown);
        results.clear();
    }

    private void searchOlder() {
        String q = searchField.getText().strip();
        if (q.length() > 100) q = q.substring(0, 100);
        if (!showingResults || searchCursor <= 0 || connection == null || !connected || q.isEmpty()) return;
        searchToken++;
        searchPaging = true;
        connection.search(searchToken, privateTarget != null ? "@" + privateTarget : currentRoom, searchCursor, q);
    }

    private Item resultItem(SearchLine l) {
        if (privateTarget != null) {
            boolean own = l.from().equalsIgnoreCase(me);
            return new Item(own ? Kind.PRIVATE_OUT : Kind.PRIVATE_IN, l.from(), l.text(), l.time(), false, null, false,
                    l.id(), l.replyTo(), l.edited(), privateTarget);
        }
        return new Item(l.from().equalsIgnoreCase(me) ? Kind.MINE : Kind.OTHER, l.from(), l.text(), l.time(), false, null, false,
                l.id(), l.replyTo(), l.edited());
    }

    private List<Item> withDividers(List<SearchLine> lines) {
        List<Item> page = new ArrayList<>();
        LocalDate day = null;
        for (SearchLine l : lines) { // oldest first, with a divider whenever the day changes
            if (isBlocked(l.from())) continue;
            LocalDate d = dayOf(l.time());
            if (!d.equals(day)) {
                page.add(new Item(Kind.DIVIDER, "", dayLabel(d), l.time(), false));
                day = d;
            }
            page.add(resultItem(l));
        }
        return page;
    }

    private String currentScope() {
        return privateTarget != null ? "@" + privateTarget : currentRoom;
    }

    private void requestQuote(long id) {
        if (connection == null || !connected || quotePending.containsKey(id)) return;
        quotePending.put(id, currentScope());
        connection.quote(currentScope(), id);
    }

    @Override
    public void quoted(long id, long time, String from, String text) {
        Platform.runLater(() -> {
            if (quotePending.remove(id) == null) return; // the conversation has changed meanwhile
            quoteCache.put(id, new QuoteInfo(from, text));
            chatList.refresh();
        });
    }

    @Override
    public void noQuote(long id) {
        Platform.runLater(() -> {
            if (quotePending.remove(id) != null) {
                quoteCache.put(id, null); // deleted
                chatList.refresh();
            } else if (id == jumpTarget) {
                jumpTarget = 0;
                addError("That message does not exist any more.");
            }
        });
    }

    /** A click on a reply quote: scroll to the original, or fetch its surroundings when it is not loaded. */
    private void jumpTo(long id) {
        for (Item o : chatList.getItems()) {
            if (o.id() == id && isBubble(o.kind())) {
                scrollToAndLight(chatList.getItems().indexOf(o), id, false);
                return;
            }
        }
        if (connection == null || !connected) return;
        jumpToken = ++searchToken;
        jumpTarget = id;
        connection.around(jumpToken, currentScope(), id);
    }

    private void showSurroundings(List<SearchLine> lines) {
        long target = jumpTarget;
        jumpTarget = 0;
        if (!searchToggle.isSelected()) {
            searchToggle.setSelected(true); // opens the search bar; Close brings the conversation back
            toggleSearch();
        }
        searchField.clear();
        searchField.setPromptText("Messages around the one you chose. Type to search, or Close to go back");
        jumpMode = true;
        showingResults = true;
        highlightId = target; // before the list changes: the cells that are created now already know what to light up
        chatList.setItems(results);
        results.setAll(withDividers(lines));
        int index = -1;
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i).id() == target && isBubble(results.get(i).kind())) index = i;
        }
        searchCursor = 0;
        scrollToAndLight(index, target, true);
    }

    private void endJump() {
        if (!jumpMode) return;
        jumpMode = false;
        searchField.setPromptText(SEARCH_PROMPT);
    }

    /**
     * Scrolls to a row and lights it up for a moment. {@code fresh}: the list has just been filled, so its cells are
     * created with the highlight already known; otherwise the cells that exist are refreshed.
     */
    private void scrollToAndLight(int index, long id, boolean fresh) {
        highlightId = id;
        highlightTimer.stop();
        highlightTimer.setDuration(javafx.util.Duration.millis(Long.getLong("netchat.flash.ms", 1000))); // the property is for tests
        highlightTimer.playFromStart();
        if (!fresh) chatList.refresh();
        if (index >= 0) {
            // ListView only estimates where a far row is while the rows in between have not been measured: scroll,
            // let it lay out, and scroll again until the row is where it should be
            Platform.runLater(() -> chatList.scrollTo(Math.max(0, index - 3)));
            for (int ms : new int[] {40, 120, 250}) {
                PauseTransition again = new PauseTransition(javafx.util.Duration.millis(ms));
                again.setOnFinished(e -> chatList.scrollTo(Math.max(0, index - 3)));
                again.play();
            }
        }
    }

    @Override
    public void searchResults(long token, List<SearchLine> lines, boolean more, long cursor) {
        Platform.runLater(() -> {
            if (token != searchToken) return; // an older question
            if (token == jumpToken && jumpTarget > 0) {
                showSurroundings(lines);
                return;
            }
            if (!searchToggle.isSelected()) return; // a closed search
            boolean first = !searchPaging || !showingResults;
            if (first) {
                endJump();
                showingResults = true;
                results.clear();
                chatList.setItems(results);
            }
            searchCursor = more ? cursor : 0;
            List<Item> page = withDividers(lines);
            LocalDate day = lines.isEmpty() ? null : dayOf(lines.get(lines.size() - 1).time());
            if (first) {
                if (page.isEmpty()) {
                    page.add(new Item(Kind.SYSTEM, "", "No messages found for \"" + searchField.getText().strip() + "\"", System.currentTimeMillis(), false));
                }
                if (more) page.add(0, new Item(Kind.LOADMORE, "", "", 0, false));
                results.setAll(page);
                Platform.runLater(() -> chatList.scrollTo(results.size() - 1));
            } else {
                // an older page goes in front; the divider of a day that continues is not repeated
                results.removeIf(o -> o.kind() == Kind.LOADMORE);
                int firstDivider = -1;
                for (int i = 0; i < results.size(); i++) if (results.get(i).kind() == Kind.DIVIDER) { firstDivider = i; break; }
                if (day != null && firstDivider >= 0 && dayOf(results.get(firstDivider).time()).equals(day)) results.remove(firstDivider);
                if (more) page.add(0, new Item(Kind.LOADMORE, "", "", 0, false));
                // the note "n result(s)" stays where it is; the new page goes right after it
                int at = !results.isEmpty() && results.get(0).kind() == Kind.SYSTEM ? 1 : 0;
                results.addAll(at, page);
                int pos = Math.max(0, at + page.size() - 1);
                Platform.runLater(() -> chatList.scrollTo(pos));
            }
        });
    }

    // ---- marking the searched text in the results -----------------------------------

    /** A text folded for comparing (lower case, no accents, "đ" as "d"), with the position in the original for every character. */
    private record Folded(String text, int[] origin) {}

    private static Folded fold(String s) {
        StringBuilder sb = new StringBuilder();
        int[] origin = new int[s.length() * 3 + 3];
        for (int i = 0; i < s.length(); i++) {
            String piece = java.text.Normalizer.normalize(s.substring(i, i + 1), java.text.Normalizer.Form.NFD)
                    .replaceAll("\\p{M}+", "").replace('đ', 'd').replace('Đ', 'D').toLowerCase(Locale.ROOT);
            for (int k = 0; k < piece.length(); k++) {
                if (sb.length() >= origin.length) break;
                origin[sb.length()] = i;
                sb.append(piece.charAt(k));
            }
        }
        return new Folded(sb.toString(), origin);
    }

    /** The parts of {@code text} that match what is typed in the search box (ignoring case and accents), while results are shown. */
    private List<int[]> hitRanges(String text) {
        List<int[]> hits = new ArrayList<>();
        if (!showingResults || jumpMode || !searchToggle.isSelected()) return hits;
        String needle = fold(searchField.getText().strip()).text();
        if (needle.isEmpty()) return hits;
        Folded f = fold(text);
        int at = 0;
        while ((at = f.text().indexOf(needle, at)) >= 0) {
            int from = f.origin()[at];
            int to = f.origin()[at + needle.length() - 1] + 1;
            hits.add(new int[] {from, to});
            at += needle.length();
        }
        return hits;
    }

    private int refreshTicks;

    // ---- blocked people ---------------------------------------------------------

    private final Set<String> blocked = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    private boolean isBlocked(String name) {
        return name != null && blocked.contains(name);
    }

    @Override
    public void blocks(List<String> names) {
        Platform.runLater(() -> {
            boolean grew = !blocked.containsAll(names);
            blocked.clear();
            blocked.addAll(names);
            if (grew) { // somebody was just blocked: their messages disappear from what is shown
                items.removeIf(i -> isBubble(i.kind()) && isBlocked(i.author()));
                stash.removeIf(i -> isBubble(i.kind()) && isBlocked(i.author()));
                results.removeIf(i -> isBubble(i.kind()) && isBlocked(i.author()));
                lastDay = null;
            }
            userList.refresh();
            offlineList.refresh();
            chatList.refresh();
        });
    }

    private void block(String name) {
        if (connection != null && connected) connection.block(name);
    }

    private void unblock(String name) {
        if (connection != null && connected) connection.unblock(name);
    }

    private void confirmBlock(String name) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, name + " will not be able to send you private messages or files, and you will not see "
                + "their messages (also the older ones). They are not told. You can undo it in Settings > Blocked people.", ButtonType.OK, ButtonType.CANCEL);
        alert.setHeaderText("Block " + name + "?");
        themed(alert);
        alert.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> block(name));
    }

    /** The list of blocked people, with a button to unblock. */
    private void showBlocked() {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("Blocked people");
        dialog.setHeaderText("You do not get messages, private messages or file offers from these people");
        themed(dialog);
        ListView<String> list = new ListView<>(FXCollections.observableArrayList(blocked));
        list.setId("blockedList");
        list.setPrefSize(300, 200);
        Button unblockButton = new Button("Unblock");
        unblockButton.setId("unblockButton");
        unblockButton.disableProperty().bind(list.getSelectionModel().selectedItemProperty().isNull());
        unblockButton.setOnAction(e -> {
            String who = list.getSelectionModel().getSelectedItem();
            if (who == null) return;
            unblock(who);
            list.getItems().remove(who);
        });
        Label note = new Label(blocked.isEmpty() ? "Nobody is blocked. Right-click a person or a message to block someone."
                : "Their older messages come back when you open the room or conversation again.");
        note.getStyleClass().add("login-subheading");
        note.setWrapText(true);
        note.setMaxWidth(300);
        dialog.getDialogPane().setContent(new VBox(8, list, unblockButton, note));
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.showAndWait();
    }

    /** Called every 3 seconds. The server pushes the lists when they change (WATCH), so they are only asked for now and then. */
    private void refreshLists() {
        if (connection == null || !connected || finished) return;
        if (refreshTicks++ % 5 == 0) { // safety net: every 15 seconds
            connection.presence();
            connection.rooms();
            connection.accounts();
        }
        if (members != null) connection.members(currentRoom); // the member list and the owner can change
        long now = System.currentTimeMillis();
        if (typingUntil.values().removeIf(until -> until < now)) updateTypingBar();
    }

    // ---- the list of messages -------------------------------------------------

    private static boolean isBubble(Kind k) {
        return k == Kind.MINE || k == Kind.OTHER || k == Kind.PRIVATE_IN || k == Kind.PRIVATE_OUT;
    }

    private static LocalDate dayOf(long time) {
        return Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate();
    }

    private static String dayLabel(LocalDate day) {
        LocalDate today = LocalDate.now();
        if (day.equals(today)) return "Today";
        if (day.equals(today.minusDays(1))) return "Yesterday";
        return DAY.format(day.atStartOfDay(ZoneId.systemDefault()));
    }

    /** Adds an item, with a date divider in front when the day changes. Does not scroll. */
    private void append(Item item) {
        if (isBubble(item.kind())) {
            LocalDate day = dayOf(item.time());
            if (!day.equals(lastDay)) {
                items.add(new Item(Kind.DIVIDER, "", dayLabel(day), item.time(), false));
                lastDay = day;
            }
        }
        items.add(item);
        if (items.size() > MAX_ITEMS) {
            items.remove(0, items.size() - MAX_ITEMS);
            // the oldest messages were dropped from the window: they can be loaded again from the server
            if (items.get(0).kind() != Kind.LOADMORE) items.add(0, new Item(Kind.LOADMORE, "", "", 0, false));
            if (privateTarget != null) pmMore = true;
            else roomMore = true;
        }
    }

    private static boolean isPrivateKind(Kind k) {
        return k == Kind.PRIVATE_IN || k == Kind.PRIVATE_OUT;
    }

    /**
     * Adds an item to what is shown. While a private conversation is open, messages of the room are kept aside
     * (and counted as unread for the room) and come back when the room is shown again; private messages of other
     * people are not shown (they only count as unread).
     */
    private void add(Item item) {
        if (privateTarget != null && item.kind() != Kind.ERROR && !isPrivateKind(item.kind())) {
            stash.add(item);
            if (item.kind() == Kind.OTHER && !item.history()) {
                unreadRooms.merge(currentRoom, 1, Integer::sum);
                roomList.refresh();
            }
            return;
        }
        if (privateTarget == null && isPrivateKind(item.kind())) return;
        append(item);
        scrollToEnd();
    }

    private void scrollToEnd() {
        if (!searchToggle.isSelected()) Platform.runLater(() -> chatList.scrollTo(shown.size() - 1));
    }

    private void addSystem(String text) {
        add(new Item(Kind.SYSTEM, "", text, System.currentTimeMillis(), false));
    }

    private void addError(String text) {
        add(new Item(Kind.ERROR, "", text, System.currentTimeMillis(), false));
    }

    /** Shows {@code room} from scratch (the server sends its history next); a private conversation is closed. */
    private void resetConversation(String room) {
        closeSearch();
        quoteCache.clear();
        quotePending.clear();
        privateTarget = null;
        roomMore = false;
        stash.clear();
        items.clear();
        lastDay = null;
        cancelCompose(true);
        currentRoom = room;
        followRoom(room);
        unreadRooms.remove(room);
        boolean knownPrivate = false;
        for (RoomEntry r : roomEntries) if (r.name().equals(room) && r.isPrivate()) knownPrivate = true;
        members = knownPrivate ? new HashSet<>() : null; // the real list arrives with the answer to members()
        roomOwner = null;
        if (connection != null && connected) connection.members(room);
        rebuildPeople();
        updateRoomActions();
        typingUntil.clear();
        updateTypingBar();
        titleLabel.setText("# " + room);
        updateComposer();
        updateSubtitle();
        roomList.refresh();
    }

    /** The "alice is typing…" line above the message box, like in Discord. The space is always reserved, so nothing jumps. */
    private void updateTypingBar() {
        List<String> typing = new ArrayList<>(typingUntil.keySet());
        typing.sort(String.CASE_INSENSITIVE_ORDER);
        typingText.getChildren().clear();
        boolean any = !typing.isEmpty();
        typingBar.setOpacity(any ? 1 : 0);
        if (!any) {
            typingDots.pause();
            return;
        }
        if (typing.size() <= 3) {
            for (int i = 0; i < typing.size(); i++) {
                if (i > 0) typingText.getChildren().add(typingPart(i == typing.size() - 1 ? " and " : ", ", false));
                typingText.getChildren().add(typingPart(typing.get(i), true));
            }
            typingText.getChildren().add(typingPart(typing.size() == 1 ? " is typing…" : " are typing…", false));
        } else {
            typingText.getChildren().add(typingPart("Several people are typing…", true));
        }
        typingDots.play();
    }

    private static Text typingPart(String s, boolean bold) {
        Text t = new Text(s);
        t.getStyleClass().add(bold ? "typing-name" : "typing-text");
        return t;
    }

    private String followedKey() {
        return "rooms." + me.toLowerCase(Locale.ROOT);
    }

    /** Remembers that this person has opened the room, so that messages there notify them in later sessions too. */
    private void loadFollowed() {
        if (!visitedRooms.isEmpty()) return; // already done in this session
        visitedRooms.add(LOBBY);
        for (String r : app.pref(followedKey(), "").split(",")) if (!r.isBlank()) visitedRooms.add(r);
    }

    private void followRoom(String room) {
        loadFollowed();
        if (visitedRooms.add(room)) {
            List<String> list = new ArrayList<>(visitedRooms);
            list.remove(LOBBY);
            if (list.size() > 60) list = list.subList(list.size() - 60, list.size());
            app.prefs(followedKey(), String.join(",", list));
        }
    }

    private boolean ownsRoom(String room) {
        for (RoomEntry r : roomEntries) if (r.name().equals(room)) return r.owner();
        return false;
    }

    private boolean iAmOwner() {
        return members != null && me.equalsIgnoreCase(roomOwner);
    }

    /** Shows the buttons that only make sense in a private room. */
    private void updateRoomActions() {
        boolean priv = members != null;
        leaveRoomItem.setVisible(priv);
        updateMuteButton();
        boolean canDelete = !currentRoom.equals(LOBBY) && ownsRoom(currentRoom);
        deleteRoomItem.setVisible(canDelete);
        roomMenu.setVisible(priv || canDelete); // nothing to put in the menu: no button
        roomMenu.setManaged(priv || canDelete);
        boolean owner = priv && iAmOwner();
        inviteButton.setVisible(owner);
        inviteButton.setManaged(owner);
        updateSubtitle();
        roomList.refresh();
    }

    private boolean visibleHere(String name) {
        return members == null || members.contains(name.toLowerCase(Locale.ROOT));
    }

    /** Online and offline lists. In a private room only its members are listed. */
    private void rebuildPeople() {
        List<String> on = new ArrayList<>();
        List<String> off = new ArrayList<>();
        for (String n : presenceByName.keySet()) if (visibleHere(n)) on.add(n);
        for (Account a : offlineAccounts) if (!presenceByName.containsKey(a.name()) && visibleHere(a.name())) off.add(a.name());
        on.sort(String.CASE_INSENSITIVE_ORDER);
        off.sort(String.CASE_INSENSITIVE_ORDER);
        if (!on.equals(userNames)) userNames.setAll(on);
        else userList.refresh();
        if (!off.equals(offlineNames)) offlineNames.setAll(off);
        else offlineList.refresh();
    }

    private static String ago(long time) {
        if (time == 0) return "never";
        long minutes = Math.max(0, (System.currentTimeMillis() - time) / 60_000);
        if (minutes < 1) return "just now";
        if (minutes < 60) return minutes + " min ago";
        if (minutes < 24 * 60) return minutes / 60 + " h ago";
        if (minutes < 48 * 60) return "yesterday";
        return DAY.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()));
    }

    private void updateSubtitle() {
        if (members != null && roomOwner != null) {
            subtitleLabel.setText("Private room · owner " + roomOwner + " · " + members.size() + (members.size() == 1 ? " member" : " members"));
            return;
        }
        int here = 0;
        for (RoomEntry r : roomEntries) if (r.name().equals(currentRoom)) here = r.users();
        String people = userNames.isEmpty() ? "" : userNames.size() + " online";
        subtitleLabel.setText(here > 0 ? here + (here == 1 ? " person" : " people") + " in this room · " + people : people);
    }

    private final class MessageCell extends ListCell<Item> {
        MessageCell() {
            setPrefWidth(0); // never wider than the list, so long text wraps
            // Messages are not selectable. Without this, pressing the mouse selects the cell, the cell rebuilds its
            // content, and the release lands on the new content: the click on a link or "Load earlier" got lost.
            addEventFilter(javafx.scene.input.MouseEvent.MOUSE_PRESSED, javafx.scene.input.MouseEvent::consume);
        }

        @Override
        protected void updateItem(Item item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setGraphic(null);
                setContextMenu(null);
                getStyleClass().removeAll("hoverable", "flash");
                return;
            }
            setGraphic(render(item));
            getStyleClass().remove("hoverable"); // only real messages light up under the mouse
            if (isBubble(item.kind())) getStyleClass().add("hoverable");
            getStyleClass().remove("flash");
            if (highlightId > 0 && item.id() == highlightId && isBubble(item.kind())) getStyleClass().add("flash");
            if (item.kind() == Kind.DIVIDER || item.kind() == Kind.LOADMORE) {
                setContextMenu(null);
                return;
            }
            MenuItem copy = new MenuItem("Copy text");
            copy.setOnAction(e -> {
                ClipboardContent content = new ClipboardContent();
                content.putString(item.text());
                Clipboard.getSystemClipboard().setContent(content);
            });
            ContextMenu menu = new ContextMenu(copy);
            if ((item.kind() == Kind.OTHER || item.kind() == Kind.MINE || isPrivateKind(item.kind())) && item.id() > 0) {
                MenuItem reply = new MenuItem("Reply");
                reply.setOnAction(e -> startReplyTo(item));
                menu.getItems().add(0, reply);
                if (item.kind() == Kind.MINE || item.kind() == Kind.PRIVATE_OUT) {
                    MenuItem edit = new MenuItem("Edit");
                    edit.setOnAction(e -> startEditing(item));
                    MenuItem delete = new MenuItem("Delete");
                    delete.setOnAction(e -> confirmDeleteMessage(item));
                    menu.getItems().addAll(1, List.of(edit, delete));
                }
            }
            if (item.kind() == Kind.OTHER || item.kind() == Kind.PRIVATE_IN) {
                MenuItem blockItem = new MenuItem("Block " + item.author() + "…");
                blockItem.setOnAction(e -> confirmBlock(item.author()));
                menu.getItems().add(blockItem);
            }
            setContextMenu(menu);
        }

        /** True if the message before this one is from the same person a moment ago: then no name, time or avatar. */
        private boolean continuation(Item item) {
            int index = getIndex();
            if (index <= 0 || showingResults || index - 1 >= shown.size()) return false;
            Item prev = shown.get(index - 1);
            return isBubble(prev.kind()) && prev.kind() == item.kind() && prev.author().equals(item.author())
                    && prev.history() == item.history() && item.time() - prev.time() < SAME_SENDER_MS && item.time() >= prev.time();
        }

        private Node render(Item item) {
            switch (item.kind()) {
                case DIVIDER -> {
                    Label day = new Label(item.text());
                    day.getStyleClass().add("day-label");
                    Separator left = new Separator();
                    Separator right = new Separator();
                    HBox.setHgrow(left, Priority.ALWAYS);
                    HBox.setHgrow(right, Priority.ALWAYS);
                    HBox row = new HBox(10, left, day, right);
                    row.setAlignment(Pos.CENTER);
                    row.setPadding(new Insets(8, 4, 4, 4));
                    return row;
                }
                case FILE -> {
                    return fileCard(item);
                }
                case LOADMORE -> {
                    Label more = new Label(showingResults ? "Older results" : "Load earlier messages");
                    more.getStyleClass().add("msg-link");
                    more.setCursor(Cursor.HAND);
                    more.setOnMouseClicked(e -> { if (showingResults) searchOlder(); else loadEarlier(); });
                    HBox row = new HBox(more);
                    row.setAlignment(Pos.CENTER);
                    row.setPadding(new Insets(6, 0, 6, 0));
                    return row;
                }
                case SYSTEM, ERROR, ANNOUNCE -> {
                    Label body = new Label(item.text());
                    body.setWrapText(true);
                    body.getStyleClass().addAll("msg-body", item.kind() == Kind.ERROR ? "err" : item.kind() == Kind.ANNOUNCE ? "announce" : "sys");
                    body.maxWidthProperty().bind(chatList.widthProperty().subtract(70));
                    HBox row = new HBox(body);
                    row.setAlignment(Pos.CENTER);
                    row.setPadding(new Insets(2, 0, 2, 0));
                    return row;
                }
                default -> {
                    return bubbleRow(item);
                }
            }
        }

        private Node bubbleRow(Item item) {
            boolean mine = item.kind() == Kind.MINE || item.kind() == Kind.PRIVATE_OUT;
            boolean again = continuation(item);
            VBox bubble = new VBox(2);
            bubble.getStyleClass().addAll("bubble", switch (item.kind()) {
                case MINE -> "bubble-mine";
                case PRIVATE_IN, PRIVATE_OUT -> "bubble-private";
                default -> "bubble-other";
            });
            if (item.history()) bubble.getStyleClass().add("bubble-history");
            if (item.mention()) bubble.getStyleClass().add("bubble-mention");
            if (!again) {
                String who = item.author();
                Label head = new Label(who + "   " + CLOCK.format(Instant.ofEpochMilli(item.time())));
                head.getStyleClass().add("msg-head");
                bubble.getChildren().add(head);
            }
            if (item.replyTo() > 0) {
                Item original = findItem(item.replyTo());
                String quoteText;
                boolean clickable = true;
                if (original != null) {
                    quoteText = "↩ " + original.author() + ": " + snippet(original.text(), 70);
                } else if (quoteCache.containsKey(item.replyTo())) {
                    QuoteInfo info = quoteCache.get(item.replyTo());
                    if (info == null) {
                        quoteText = "↩ the original message was deleted";
                        clickable = false;
                    } else {
                        quoteText = "↩ " + info.from() + ": " + snippet(info.text(), 70);
                    }
                } else {
                    quoteText = "↩ loading the original message…";
                    clickable = false;
                    requestQuote(item.replyTo());
                }
                Label quote = new Label(quoteText);
                quote.getStyleClass().add("reply-quote");
                quote.setMaxWidth(Double.MAX_VALUE);
                if (clickable) {
                    quote.setCursor(Cursor.HAND);
                    final long target = item.replyTo();
                    quote.setOnMouseClicked(e -> jumpTo(target));
                }
                bubble.getChildren().add(quote);
            }
            bubble.getChildren().add(body(item.text()));
            if (item.edited()) {
                Label tag = new Label("(edited)");
                tag.getStyleClass().add("edited-tag");
                bubble.getChildren().add(tag);
            }
            bubble.maxWidthProperty().bind(chatList.widthProperty().multiply(0.70));
            Tooltip.install(bubble, new Tooltip(FULL.format(Instant.ofEpochMilli(item.time()))));

            HBox row = new HBox(8);
            row.setPadding(new Insets(again ? 0 : 6, 0, 0, 0));
            if (mine) {
                row.setAlignment(Pos.TOP_RIGHT);
                row.getChildren().add(bubble);
            } else {
                row.setAlignment(Pos.TOP_LEFT);
                Node lead = again ? spacerH(28) : avatar(item.author());
                row.getChildren().addAll(lead, bubble);
            }
            return row;
        }

        /** The text of a message. Web addresses in it become links; while search results are shown the found text is marked. */
        private Node body(String text) {
            List<int[]> links = new ArrayList<>();
            Matcher m = URL.matcher(text);
            while (m.find()) links.add(new int[] {m.start(), m.start() + trimUrl(m.group()).length()});
            List<int[]> hits = hitRanges(text);
            if (links.isEmpty() && hits.isEmpty()) {
                Label body = new Label(text);
                body.setWrapText(true);
                body.getStyleClass().add("msg-body");
                return body;
            }
            // cut the text wherever a link or a marked part starts or ends
            java.util.TreeSet<Integer> cuts = new java.util.TreeSet<>(List.of(0, text.length()));
            for (int[] r : links) { cuts.add(r[0]); cuts.add(r[1]); }
            for (int[] r : hits) { cuts.add(r[0]); cuts.add(r[1]); }
            TextFlow flow = new TextFlow();
            flow.getStyleClass().add("msg-flow");
            Integer[] points = cuts.toArray(new Integer[0]);
            for (int i = 0; i + 1 < points.length; i++) {
                int from = points[i], to = points[i + 1];
                String part = text.substring(from, to);
                int[] link = rangeAt(links, from);
                boolean hit = rangeAt(hits, from) != null;
                if (link != null) {
                    String url = text.substring(link[0], link[1]);
                    Text t = plain(part);
                    t.getStyleClass().add("msg-link");
                    if (hit) t.getStyleClass().add("search-hit-text");
                    t.setCursor(Cursor.HAND);
                    t.setOnMouseClicked(e -> app.open(url));
                    flow.getChildren().add(t);
                } else if (hit && part.length() <= 40) {
                    Label mark = new Label(part); // a label has a background; the text is part of the line
                    mark.getStyleClass().addAll("search-hit", "msg-body");
                    flow.getChildren().add(mark);
                } else if (hit) {
                    Text t = plain(part);
                    t.getStyleClass().add("search-hit-text");
                    flow.getChildren().add(t);
                } else {
                    flow.getChildren().add(plain(part));
                }
            }
            return flow;
        }

        private int[] rangeAt(List<int[]> ranges, int pos) {
            for (int[] r : ranges) if (pos >= r[0] && pos < r[1]) return r;
            return null;
        }

        private Text plain(String s) {
            Text t = new Text(s);
            t.getStyleClass().add("msg-text");
            return t;
        }

        private Node fileCard(Item item) {
            Label tag = new Label("FILE");
            tag.getStyleClass().add("file-tag");
            Label title = new Label(item.text());
            title.getStyleClass().add("transfer-title");
            title.setWrapText(true);
            Label from = new Label("received from " + item.author() + " · " + CLOCK.format(Instant.ofEpochMilli(item.time())));
            from.getStyleClass().add("transfer-detail");
            VBox text = new VBox(2, title, from);
            HBox.setHgrow(text, Priority.ALWAYS);

            Path file = item.file();
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : "";
            Button open = new Button("Open");
            open.setId("openFile");
            if (RISKY.contains(ext)) {
                open.setDisable(true);
                Tooltip.install(open, new Tooltip("This type of file can run programs, so it is not opened from here. Use Show in folder."));
            } else {
                open.setOnAction(e -> app.open(file.toUri().toString()));
            }
            Button folder = new Button("Show in folder");
            folder.setId("showFolder");
            folder.setOnAction(e -> app.open(file.getParent().toUri().toString()));
            HBox buttons = new HBox(8, open, folder);

            HBox card = new HBox(12, tag, text, buttons);
            card.setAlignment(Pos.CENTER_LEFT);
            card.getStyleClass().add("file-card");
            card.maxWidthProperty().bind(chatList.widthProperty().subtract(60));
            HBox row = new HBox(card);
            row.setAlignment(Pos.CENTER);
            row.setPadding(new Insets(6, 0, 2, 0));
            return row;
        }
    }

    private static String trimUrl(String url) {
        int end = url.length();
        while (end > 0 && ".,;:!?)]}".indexOf(url.charAt(end - 1)) >= 0) end--;
        return url.substring(0, end);
    }

    private static Region spacerH(double w) {
        Region r = new Region();
        r.setMinWidth(w);
        r.setPrefWidth(w);
        r.setMaxWidth(w);
        return r;
    }

    private final class UserCell extends ListCell<String> {
        private final boolean offline;

        UserCell(boolean offline) {
            this.offline = offline;
        }

        @Override
        protected void updateItem(String name, boolean empty) {
            super.updateItem(name, empty);
            if (empty || name == null) {
                setGraphic(null);
                setOnMouseClicked(null);
                setContextMenu(null);
                setTooltip(null);
                return;
            }
            boolean self = name.equalsIgnoreCase(me);
            Label nameLabel = new Label(self ? name + " (you)" : name);
            Node face = avatar(name);
            if (offline) {
                nameLabel.getStyleClass().add("offline-name");
                face.setOpacity(0.45);
            }
            HBox row = new HBox(10, face, nameLabel);
            Presence info = offline ? null : presenceByName.get(name);
            if (info != null && info.bot()) {
                Label bot = new Label("BOT");
                bot.getStyleClass().add("bot-tag");
                row.getChildren().add(bot);
            }
            if (members != null && name.equalsIgnoreCase(roomOwner)) {
                Label owner = new Label("OWNER");
                owner.getStyleClass().add("bot-tag");
                row.getChildren().add(owner);
            }
            boolean inPrivate = info != null && info.room().equals("-"); // in a private room that is not yours
            if (info != null && !info.room().equals(currentRoom)) {
                Label where = new Label(inPrivate ? "private room" : "# " + info.room());
                where.getStyleClass().add("where-tag");
                row.getChildren().add(where);
            }
            int unread = unreadPrivate.getOrDefault(name, 0);
            if (unread > 0) {
                Label badge = new Label(String.valueOf(unread));
                badge.getStyleClass().addAll("badge", "badge-private");
                row.getChildren().addAll(spacer(), badge);
            }
            row.setAlignment(Pos.CENTER_LEFT);
            setGraphic(row);
            setOnMouseClicked(e -> {
                if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2 && !self) setPrivateTarget(name);
            });
            if (self) {
                setContextMenu(null);
                setTooltip(null);
                return;
            }
            ContextMenu menu = new ContextMenu();
            MenuItem write = new MenuItem("Message " + name);
            write.setOnAction(e -> setPrivateTarget(name));
            menu.getItems().add(write);
            if (offline) {
                setTooltip(new Tooltip("Offline, last seen " + ago(lastSeen.getOrDefault(name, 0L))
                        + ". Double-click to write: they get the message when they log in."));
            } else {
                String where = info == null ? "" : (info.bot() ? "A program using the REST API. " : "")
                        + (inPrivate ? "In a private room. " : "In # " + info.room() + ". ");
                setTooltip(new Tooltip(where + (info != null && info.bot() ? "Double-click to write privately."
                        : "Double-click to write privately, right-click to send a file.")));
                if (info == null || !info.bot()) {
                    MenuItem file = new MenuItem("Send a file to " + name + "…");
                    file.setOnAction(e -> chooseFile(name));
                    menu.getItems().add(file);
                }
            }
            MenuItem blockItem = new MenuItem(isBlocked(name) ? "Unblock " + name : "Block " + name + "…");
            blockItem.setOnAction(e -> {
                if (isBlocked(name)) unblock(name);
                else confirmBlock(name);
            });
            menu.getItems().add(blockItem);
            if (iAmOwner() && members.contains(name.toLowerCase(Locale.ROOT))) {
                MenuItem remove = new MenuItem("Remove from this room…");
                remove.setOnAction(e -> confirmRemove(name));
                menu.getItems().add(remove);
            }
            setContextMenu(menu);
        }
    }

    private final class RoomCell extends ListCell<RoomEntry> {
        @Override
        protected void updateItem(RoomEntry room, boolean empty) {
            super.updateItem(room, empty);
            if (empty || room == null) {
                setGraphic(null);
                setOnMouseClicked(null);
                setContextMenu(null);
                getStyleClass().remove("current-room");
                return;
            }
            Label name = new Label("# " + room.name());
            if (isMuted(room.name())) name.getStyleClass().add("muted-room");
            HBox row = new HBox(8, name);
            if (isMuted(room.name())) {
                Label muted = new Label("muted");
                muted.getStyleClass().add("where-tag");
                row.getChildren().add(muted);
            }
            if (room.isPrivate()) {
                SVGPath lock = new SVGPath(); // a small padlock: only invited people can join
                lock.setContent("M3 5 V3.5 a3 3 0 0 1 6 0 V5 h1 v6 H2 V5 Z M4.2 5 h3.6 V3.5 a1.8 1.8 0 0 0 -3.6 0 Z");
                lock.getStyleClass().add("lock-icon");
                row.getChildren().add(lock);
            }
            int unread = unreadRooms.getOrDefault(room.name(), 0);
            row.getChildren().add(spacer());
            if (unread > 0) { // blue: new messages you have not seen
                Label news = new Label(unread > 99 ? "99+" : String.valueOf(unread));
                news.getStyleClass().addAll("badge", "badge-room");
                news.setTooltip(new Tooltip(unread + " new message" + (unread == 1 ? "" : "s")));
                row.getChildren().add(news);
            }
            if (room.users() > 0) { // grey with a small person: how many are in the room right now
                SVGPath person = new SVGPath();
                person.setContent("M5 5 a2.4 2.4 0 1 0 0 -4.8 a2.4 2.4 0 0 0 0 4.8 Z M0.5 10 c0 -3 2 -3.8 4.5 -3.8 s4.5 0.8 4.5 3.8 Z");
                person.getStyleClass().add("people-icon");
                Label here = new Label(String.valueOf(room.users()), person);
                here.setGraphicTextGap(3);
                here.getStyleClass().add("people-count");
                here.setTooltip(new Tooltip(room.users() + (room.users() == 1 ? " person" : " people") + " in this room right now"));
                row.getChildren().add(here);
            }
            row.setAlignment(Pos.CENTER_LEFT);
            setGraphic(row);
            getStyleClass().remove("current-room");
            if (room.name().equals(currentRoom)) getStyleClass().add("current-room");
            setOnMouseClicked(e -> {
                if (e.getButton() == MouseButton.PRIMARY && !room.name().equals(currentRoom) && connection != null && connected) {
                    connection.join(room.name());
                }
            });
            ContextMenu menu = new ContextMenu();
            MenuItem mute = new MenuItem(isMuted(room.name()) ? "Unmute this room" : "Mute this room");
            mute.setOnAction(e -> setMuted(room.name(), !isMuted(room.name())));
            menu.getItems().add(mute);
            if (room.isPrivate()) {
                MenuItem leave = new MenuItem("Leave this room…");
                leave.setOnAction(e -> confirmLeaveRoom(room.name()));
                menu.getItems().add(leave);
            }
            if (room.owner() && !room.name().equals(LOBBY)) {
                MenuItem delete = new MenuItem("Delete this room…");
                delete.setOnAction(e -> confirmDeleteRoom(room.name()));
                menu.getItems().add(delete);
            }
            setContextMenu(menu.getItems().isEmpty() ? null : menu);
            String kind = room.isPrivate() ? "Private room. Only invited people can join." : "Public room.";
            setTooltip(new Tooltip(kind + (room.owner() ? " You own it." : "")));
        }
    }

    private static Node avatar(String name) {
        double hue = Math.floorMod(name.toLowerCase(Locale.ROOT).hashCode(), 360);
        Circle circle = new Circle(14, Color.hsb(hue, 0.55, 0.78));
        Text letter = new Text(name.substring(0, 1).toUpperCase(Locale.ROOT));
        letter.setFill(Color.WHITE);
        letter.setStyle("-fx-font-weight: bold; -fx-font-size: 12px;");
        return new StackPane(circle, letter);
    }

    // ---- file transfer cards (running transfers, above the message box) -------------

    private void showTransfers() {
        boolean any = !cards.isEmpty();
        transfersPane.setVisible(any);
        transfersPane.setManaged(any);
    }

    private TransferCard card(long id) {
        TransferCard card = cards.get(id);
        if (card == null) {
            card = new TransferCard(id);
            cards.put(id, card);
            transfersBox.getChildren().add(card);
            showTransfers();
        }
        return card;
    }

    private void clearCards() {
        cards.clear();
        transfersBox.getChildren().clear();
        showTransfers();
    }

    private final class TransferCard extends VBox {
        private final long id;
        private final Label title = new Label();
        private final Label detail = new Label();
        private final ProgressBar bar = new ProgressBar(0);
        private final HBox buttons = new HBox(8);

        TransferCard(long id) {
            super(6);
            this.id = id;
            getStyleClass().add("transfer-card");
            setPrefWidth(280);
            setMinWidth(280);
            setMaxWidth(280);
            title.setWrapText(true);
            title.getStyleClass().add("transfer-title");
            detail.setWrapText(true);
            detail.getStyleClass().add("transfer-detail");
            bar.setMaxWidth(Double.MAX_VALUE);
            bar.getStyleClass().add("transfer-bar");
            getChildren().addAll(title, detail, bar, buttons);
            setId("transfer-" + id);
        }

        void offer(String from, String name, long size) {
            title.setText(from + " wants to send you a file");
            detail.setText(name + "  (" + human(size) + ")");
            bar.setVisible(false);
            bar.setManaged(false);
            SplitMenuButton accept = new SplitMenuButton();
            accept.setText("Accept");
            accept.setId("acceptButton-" + id);
            accept.getStyleClass().add("primary");
            accept.setOnAction(e -> answer(true, false));
            MenuItem viaServer = new MenuItem("Accept (send through the server)");
            viaServer.setOnAction(e -> answer(true, true));
            accept.getItems().add(viaServer);
            Button decline = new Button("Decline");
            decline.setId("declineButton-" + id);
            decline.setOnAction(e -> answer(false, false));
            buttons.getChildren().setAll(accept, decline);
        }

        private void answer(boolean accept, boolean viaServer) {
            if (connection == null) return;
            if (accept) {
                connection.acceptFile(id, viaServer);
                detail.setText(detail.getText() + "\nStarting…");
                buttons.getChildren().setAll(cancelButton());
            } else {
                connection.rejectFile(id);
            }
        }

        void waiting(String to, String name, long size) {
            title.setText("Waiting for " + to + " to accept");
            detail.setText(name + "  (" + human(size) + ")");
            bar.setVisible(false);
            bar.setManaged(false);
            buttons.getChildren().setAll(cancelButton());
        }

        void progress(boolean sending, String peer, String name, long done, long total) {
            title.setText((sending ? "Sending to " : "Receiving from ") + peer);
            int percent = total <= 0 ? 0 : (int) Math.min(100, done * 100 / total);
            detail.setText(name + "\n" + percent + "%  ·  " + human(done) + " of " + human(total));
            bar.setVisible(true);
            bar.setManaged(true);
            bar.setProgress(total <= 0 ? 0 : (double) done / total);
            if (buttons.getChildren().isEmpty() || buttons.getChildren().get(0) instanceof SplitMenuButton) {
                buttons.getChildren().setAll(cancelButton());
            }
        }

        private Button cancelButton() {
            Button cancel = new Button("Cancel");
            cancel.setId("cancelButton-" + id);
            cancel.setOnAction(e -> {
                if (connection != null) connection.cancelTransfer(id);
            });
            return cancel;
        }
    }

    static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    // ---- losing and getting back the connection ----------------------------------

    private void connectionLost() {
        connected = false;
        reconnecting = true;
        lostRoom = currentRoom;
        attempt = 0;
        refresh.stop();
        clearCards();
        setComposerEnabled(false);
        addError("The connection to the server was lost.");
        scheduleReconnect();
    }

    private void scheduleReconnect() {
        if (finished) return;
        attempt++;
        int delay = attempt >= 5 ? 30 : 1 << attempt; // 2, 4, 8, 16, then every 30 seconds
        banner.setVisible(true);
        banner.setManaged(true);
        retryButton.setDisable(false);
        int[] left = {delay};
        bannerLabel.setText("Connection lost. Reconnecting in " + left[0] + " s…");
        if (countdown != null) countdown.stop();
        countdown = new Timeline(new KeyFrame(Duration.seconds(1), e -> {
            left[0]--;
            if (left[0] <= 0) {
                countdown.stop();
                attemptReconnect();
            } else {
                bannerLabel.setText("Connection lost. Reconnecting in " + left[0] + " s…");
            }
        }));
        countdown.setCycleCount(Timeline.INDEFINITE);
        countdown.play();
    }

    private void attemptReconnect() {
        if (finished || connector == null) return;
        if (resumeToken == null) { // nothing to log in with: the password is not kept
            finished = true;
            app.showLogin("Connection lost. Please sign in again.");
            return;
        }
        bannerLabel.setText("Reconnecting…");
        retryButton.setDisable(true);
        Thread worker = new Thread(() -> {
            try {
                ChatConnection c = connector.open(this, status -> { });
                if (finished) {
                    c.close();
                    return;
                }
                attach(c);
                c.start();
                c.resume(me, resumeToken);
                // The answer arrives as loggedIn() or loginFailed().
            } catch (Exception e) {
                Platform.runLater(this::scheduleReconnect);
            }
        }, "gui-reconnect");
        worker.setDaemon(true);
        worker.start();
    }

    // ---- notifications ------------------------------------------------------------

    /** Tells the user about a message while the window is in the background. */
    private void notifyArrival(String title, String text, boolean sound, boolean mentioned) {
        if (app.stage().isFocused()) return;
        if (app.setting("notify")) Alerts.flash();
        if (sound && app.setting("sound")) Alerts.sound();
        String mode = app.choice("toastMode", "mention"); // desktop notifications: by default only for @mentions
        if (sound && (mode.equals("all") || mode.equals("mention") && mentioned)) Alerts.toast(title, text);
    }

    // ---- ChatEvents: from the server (any thread) -------------------------------------

    @Override
    public void loggedIn(String name) {
        Alerts.prepare(); // tray icon ready before the first notification
        Platform.runLater(() -> {
            boolean again = reconnecting;
            connected = true;
            everLoggedIn = true;
            reconnecting = false;
            attempt = 0;
            banner.setVisible(false);
            banner.setManaged(false);
            setComposerEnabled(true);
            app.showChat(this, name);
            if (again) {
                resetConversation(LOBBY); // the server puts a new connection in the lobby
                if (!lostRoom.equals(LOBBY) && connection != null) {
                    reconnectNote = true; // shown once the old room is open again, because opening a room clears the list
                    connection.join(lostRoom);
                } else {
                    addSystem("Reconnected.");
                }
            } else {
                addSystem("Connected as " + name + (connection != null ? " · " + connection.protocol() : ""));
            }
            refreshTicks = 0;
            if (connection != null) connection.watchLists(); // from now on the server tells us when the lists change
            refreshLists();
            refresh.play();
            input.requestFocus();
        });
    }

    @Override
    public void loginFailed(String reason) {
        Platform.runLater(() -> {
            ChatConnection c = connection;
            if (c != null) c.close();
            if (reconnecting && !finished) {
                // The server may not have noticed yet that the old connection is dead: try again in a moment.
                if (reason.toLowerCase(Locale.ROOT).contains("already")) {
                    scheduleReconnect();
                } else {
                    finished = true;
                    app.showLogin(reason);
                }
                return;
            }
            finished = true;
            loginFailedHandler.accept(reason);
        });
    }

    @Override
    public void error(String text) {
        Platform.runLater(() -> addError(text));
    }

    @Override
    public void message(long id, String from, long replyTo, String text) {
        long now = System.currentTimeMillis();
        boolean mine = from.equalsIgnoreCase(me);
        boolean mentioned = !mine && mention.matcher(text).find();
        Platform.runLater(() -> {
            if (isBlocked(from)) return;
            if (typingUntil.remove(from) != null) updateTypingBar();
            add(new Item(mine ? Kind.MINE : Kind.OTHER, from, text, now, false, null, mentioned, id, replyTo, false));
            if (!mine && (mentioned || !isMuted(currentRoom))) {
                notifyArrival((mentioned ? "Mention in # " : "# ") + currentRoom + " · " + from, text, true, mentioned);
            }
        });
    }

    @Override
    public void history(long id, String from, long replyTo, boolean edited, long time, String text) {
        Platform.runLater(() -> { if (!isBlocked(from)) add(new Item(from.equalsIgnoreCase(me) ? Kind.MINE : Kind.OTHER, from, text, time, true, null, false,
                id, replyTo, edited)); });
    }

    @Override
    public void historyEnd(String room, boolean more) {
        Platform.runLater(() -> {
            if (!room.equals(currentRoom)) return;
            roomMore = more;
            if (more && privateTarget == null && (items.isEmpty() || items.get(0).kind() != Kind.LOADMORE)) {
                items.add(0, new Item(Kind.LOADMORE, "", "", 0, false));
            }
        });
    }

    @Override
    public void roomHistory(String room, List<RoomLine> lines, boolean more) {
        Platform.runLater(() -> {
            if (!room.equals(currentRoom)) return; // the user has moved on
            List<Item> older = new ArrayList<>();
            java.util.Set<Long> loaded = new java.util.HashSet<>();
            for (RoomLine l : lines) {
                loaded.add(l.id());
                if (isBlocked(l.from())) continue;
                older.add(new Item(l.from().equalsIgnoreCase(me) ? Kind.MINE : Kind.OTHER, l.from(), l.text(), l.time(), true, null, false,
                        l.id(), l.replyTo(), l.edited()));
            }
            roomMore = more;
            if (privateTarget != null) { // the room is kept aside: put the page in front of it
                stash.removeIf(i -> loaded.contains(i.id()) && isBubble(i.kind()));
                stash.addAll(0, older);
                return;
            }
            List<Item> all = new ArrayList<>(older);
            Item oldFirst = null;
            for (Item i : items) {
                if (i.kind() == Kind.DIVIDER || i.kind() == Kind.LOADMORE) continue;
                if (isBubble(i.kind()) && loaded.contains(i.id())) continue;
                if (oldFirst == null) oldFirst = i;
                all.add(i);
            }
            items.clear();
            lastDay = null;
            if (more) items.add(new Item(Kind.LOADMORE, "", "", 0, false));
            for (Item i : all) append(i);
            if (oldFirst != null) {
                int at = items.indexOf(oldFirst); // keep the message that was at the top where it is
                Platform.runLater(() -> chatList.scrollTo(Math.max(0, at - 1)));
            }
        });
    }

    @Override
    public void messageEdited(long id, String text) {
        Platform.runLater(() -> {
            if (privateTarget != null) {
                for (int i = 0; i < stash.size(); i++) {
                    Item o = stash.get(i);
                    if (o.id() == id && isBubble(o.kind())) stash.set(i, edited(o, text));
                }
            } else {
                editInList(id, text, false);
            }
        });
    }

    @Override
    public void messageDeleted(long id) {
        Platform.runLater(() -> {
            if (privateTarget != null) stash.removeIf(o -> o.id() == id && isBubble(o.kind()));
            else removeFromList(id, false);
        });
    }

    @Override
    public void privateMessage(long id, String from, String to, long time, long replyTo, String text) {
        boolean mine = from.equalsIgnoreCase(me);
        String peer = mine ? to : from;
        Platform.runLater(() -> {
            if (!mine && isBlocked(from)) return;
            boolean viewing = peer.equalsIgnoreCase(privateTarget);
            if (viewing) {
                add(new Item(mine ? Kind.PRIVATE_OUT : Kind.PRIVATE_IN, from, text, time, false, null, false, id, replyTo, false, peer));
            }
            if (mine) return;
            if (viewing && app.stage().isFocused()) {
                connection.markPrivateRead(peer); // the conversation is open: it is read already
            } else {
                unreadPrivate.merge(peer, 1, Integer::sum);
                userList.refresh();
                offlineList.refresh();
            }
            notifyArrival(from + " (private)", text, true, false);
        });
    }

    @Override
    public void privateEdited(long id, String text) {
        Platform.runLater(() -> editInList(id, text, true));
    }

    @Override
    public void privateDeleted(long id) {
        Platform.runLater(() -> removeFromList(id, true));
    }

    private static Item edited(Item o, String text) {
        return new Item(o.kind(), o.author(), text, o.time(), o.history(), o.file(), o.mention(), o.id(), o.replyTo(), true, o.peer());
    }

    private void editInList(long id, String text, boolean privateOnes) {
        quoteCache.remove(id); // replies that show it ask for the new text
        for (int i = 0; i < items.size(); i++) {
            Item o = items.get(i);
            if (o.id() == id && isBubble(o.kind()) && isPrivateKind(o.kind()) == privateOnes) {
                items.set(i, edited(o, text));
                break;
            }
        }
        for (int i = 0; i < results.size(); i++) {
            Item o = results.get(i);
            if (o.id() == id && isBubble(o.kind()) && isPrivateKind(o.kind()) == privateOnes) results.set(i, edited(o, text));
        }
        chatList.refresh(); // answers that quote it show the new text
    }

    private void removeFromList(long id, boolean privateOnes) {
        quoteCache.put(id, null); // replies to it now say the original was deleted
        items.removeIf(o -> o.id() == id && isBubble(o.kind()) && isPrivateKind(o.kind()) == privateOnes);
        results.removeIf(o -> o.id() == id && isBubble(o.kind()) && isPrivateKind(o.kind()) == privateOnes);
        for (int i = results.size() - 1; i >= 0; i--) { // a day with no hit left loses its divider
            if (results.get(i).kind() == Kind.DIVIDER && (i == results.size() - 1 || results.get(i + 1).kind() == Kind.DIVIDER)) results.remove(i);
        }
        if (editId == id || replyId == id) cancelCompose(true);
        chatList.refresh();
    }

    @Override
    public void privateHistory(String peer, List<PrivateLine> lines, boolean more) {
        Platform.runLater(() -> {
            if (!peer.equalsIgnoreCase(privateTarget)) return; // the user has moved on
            List<Item> all = new ArrayList<>();
            java.util.Set<Long> loaded = new java.util.HashSet<>();
            for (PrivateLine l : lines) {
                loaded.add(l.id());
                if (isBlocked(l.from())) continue;
                boolean own = l.from().equalsIgnoreCase(me);
                all.add(new Item(own ? Kind.PRIVATE_OUT : Kind.PRIVATE_IN, l.from(), l.text(), l.time(), false, null, false,
                        l.id(), l.replyTo(), l.edited(), peer));
            }
            Item oldFirst = null;
            for (Item i : items) {
                if (!isPrivateKind(i.kind())) continue;
                if (oldFirst == null) oldFirst = i;
                if (!loaded.contains(i.id())) all.add(i); // newer ones (arrived live, or earlier pages)
            }
            all.sort(java.util.Comparator.comparingLong(Item::id));
            pmMore = more;
            items.clear();
            lastDay = null;
            if (more) items.add(new Item(Kind.LOADMORE, "", "", 0, false));
            for (Item i : all) append(i);
            unreadPrivate.remove(peer);
            userList.refresh();
            offlineList.refresh();
            if (oldFirst == null) {
                scrollToEnd();
            } else {
                int at = items.indexOf(oldFirst); // keep the message that was at the top where it is
                Platform.runLater(() -> chatList.scrollTo(Math.max(0, at - 1)));
            }
        });
    }

    @Override
    public void unreadPrivate(Map<String, Integer> perSender) {
        Platform.runLater(() -> {
            unreadPrivate.clear();
            unreadPrivate.putAll(perSender);
            if (privateTarget != null) unreadPrivate.remove(privateTarget);
            userList.refresh();
            offlineList.refresh();
            if (perSender.isEmpty()) return;
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Integer> e : perSender.entrySet()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(e.getKey()).append(" (").append(e.getValue()).append(")");
            }
            addSystem("Unread private messages from " + sb + ". Double-click a name to open the conversation.");
            notifyArrival("Private messages", "Unread messages from " + sb, true, false);
        });
    }

    @Override
    public void system(String text) {
        Platform.runLater(() -> {
            addSystem(text);
            refreshLists(); // somebody came or went
        });
    }

    @Override
    public void users(List<String> names) {
        List<String> sorted = new ArrayList<>(names);
        sorted.sort(String.CASE_INSENSITIVE_ORDER);
        Platform.runLater(() -> {
            if (!sorted.equals(userNames)) userNames.setAll(sorted);
            updateSubtitle();
        });
    }

    @Override
    public void presence(List<Presence> people) {
        Map<String, Presence> map = new HashMap<>();
        for (Presence p : people) map.put(p.name(), p);
        Platform.runLater(() -> {
            presenceByName.clear();
            presenceByName.putAll(map);
            rebuildPeople();
            updateSubtitle();
        });
    }

    @Override
    public void accounts(List<Account> offline) {
        Platform.runLater(() -> {
            offlineAccounts = offline;
            lastSeen.clear();
            for (Account a : offline) lastSeen.put(a.name(), a.lastSeen());
            rebuildPeople();
        });
    }

    @Override
    public void members(String room, String owner, List<String> names) {
        Platform.runLater(() -> {
            if (!room.equals(currentRoom)) return;
            if (owner.equals("-")) {
                members = null; // a public room: everybody is shown
                roomOwner = null;
            } else {
                members = new HashSet<>();
                for (String n : names) members.add(n.toLowerCase(Locale.ROOT));
                roomOwner = owner;
            }
            rebuildPeople();
            updateRoomActions();
        });
    }

    @Override
    public void activity(String room, boolean mention) {
        Platform.runLater(() -> {
            if (room.equals(currentRoom)) return;
            loadFollowed();
            boolean isPrivate = false;
            for (RoomEntry r : roomEntries) if (r.name().equals(room) && r.isPrivate()) isPrivate = true;
            // Followed: the lobby, private rooms, and every public room you have ever opened (remembered between sessions).
            // A mention gets through from any room.
            if (isPrivate || room.equals(LOBBY) || visitedRooms.contains(room) || mention) {
                boolean quiet = isMuted(room) && !mention; // a muted room is silent, but a mention still counts
                if (!quiet) unreadRooms.merge(room, 1, Integer::sum);
                roomList.refresh();
                // With the window in the background: sound, title count and (for a mention) a notification, like for the current room
                if (!quiet) notifyArrival(mention ? "Mention in # " + room : "# " + room,
                        mention ? "Somebody mentioned you in # " + room : "New message in # " + room, true, mention);
            }
        });
    }

    @Override
    public void typing(String name) {
        Platform.runLater(() -> {
            if (name.equalsIgnoreCase(me) || isBlocked(name)) return;
            typingUntil.put(name, System.currentTimeMillis() + 5000);
            updateTypingBar();
        });
    }

    @Override
    public void room(String name) {
        Platform.runLater(() -> {
            resetConversation(name); // a new room starts with a fresh conversation; private messages stay visible
            if (reconnectNote) {
                reconnectNote = false;
                addSystem("Reconnected.");
            }
            refreshLists();
        });
    }

    @Override
    public void roomList(List<RoomInfo> rooms) {
        List<RoomEntry> entries = new ArrayList<>();
        for (RoomInfo r : rooms) entries.add(new RoomEntry(r.name(), r.users(), r.isPrivate(), r.owner()));
        Platform.runLater(() -> {
            if (!entries.equals(roomEntries)) roomEntries.setAll(entries);
            updateRoomActions(); // the Delete button depends on who owns the room
        });
    }

    @Override
    public void queued(String user) {
        Platform.runLater(() -> addSystem(user + " is offline. Your message is saved and will be delivered when they log in."));
    }

    @Override
    public void announcement(String text) {
        Platform.runLater(() -> {
            add(new Item(Kind.ANNOUNCE, "", "Announcement: " + text, System.currentTimeMillis(), false));
            notifyArrival("Announcement", text, true, false);
        });
    }

    @Override
    public void kicked(String reason) {
        Platform.runLater(() -> {
            if (!finished) app.showLogin("You were removed from the server: " + reason);
        });
    }

    @Override
    public void closed() {
        Platform.runLater(() -> {
            if (finished) return;
            if (reconnecting) {
                scheduleReconnect(); // an attempt connected but the connection died again
            } else if (everLoggedIn && connector != null && app.setting("reconnect")) {
                connectionLost();
            } else {
                app.showLogin("The connection to the server was lost.");
            }
        });
    }

    @Override
    public void other(String line) {
        Platform.runLater(() -> addSystem(line));
    }

    @Override
    public void notice(String text) {
        // The console wording tells people to type /accept and /cancel, and describes every step of a
        // transfer; here the transfer cards show all that, and a received file gets its own card.
        if (text.contains("Type /accept") || text.startsWith("* Offered \"") || text.startsWith("* Received \"")
                || text.contains("connecting directly") || text.contains("established, sending")
                || text.startsWith("* Receiving \"") || text.contains("sending through the server")) {
            return;
        }
        boolean problem = text.startsWith("!");
        String clean = text.replaceFirst("^[*!]\\s*", "");
        Platform.runLater(() -> {
            if (problem) addError(clean);
            else addSystem(clean);
        });
    }

    @Override
    public void fileOffer(long id, String from, String name, long size) {
        Platform.runLater(() -> {
            card(id).offer(from, name, size);
            notifyArrival(from + " wants to send you a file", name + " (" + human(size) + ")", true, false);
        });
    }

    @Override
    public void outgoingOffer(long id, String to, String name, long size) {
        Platform.runLater(() -> card(id).waiting(to, name, size));
    }

    @Override
    public void fileProgress(long id, boolean sending, String peer, String name, long done, long total) {
        Platform.runLater(() -> card(id).progress(sending, peer, name, done, total));
    }

    @Override
    public void fileReceived(String from, String name, long size, Path file) {
        Platform.runLater(() -> add(new Item(Kind.FILE, from, name + "  (" + human(size) + ")", System.currentTimeMillis(), false, file)));
    }

    @Override
    public void transferEnded(long id) {
        Platform.runLater(() -> {
            TransferCard card = cards.remove(id);
            if (card != null) transfersBox.getChildren().remove(card);
            showTransfers();
        });
    }
}