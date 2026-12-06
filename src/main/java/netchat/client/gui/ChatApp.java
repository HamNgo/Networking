package netchat.client.gui;

import javafx.application.Application;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;

import java.util.prefs.Preferences;

/**
 * The JavaFX chat client: one window that shows either the login screen or the chat.
 * It only draws things. Everything about the network is in {@link netchat.client.ChatConnection}.
 */
public final class ChatApp extends Application {
    static final String STYLESHEET = ChatApp.class.getResource("chat.css").toExternalForm();

    private final Preferences prefs = Preferences.userNodeForPackage(ChatApp.class);
    private Stage stage;
    private Scene scene;
    private boolean dark;
    private ChatView chat; // the chat that is showing, or null
    private String baseTitle = "NetChat";

    @Override
    public void start(Stage primaryStage) {
        this.stage = primaryStage;
        this.dark = pref("dark", "false").equals("true");
        stage.setTitle("NetChat");
        stage.setMinWidth(860);
        stage.setMinHeight(560);
        scene = new Scene(new LoginView(this, null), 1040, 700);
        scene.getStylesheets().add(STYLESHEET);
        applyTheme(scene.getRoot());
        stage.focusedProperty().addListener((o, was, focused) -> {
            if (chat != null) chat.windowFocusChanged(focused);
        });
        stage.setScene(scene);
        stage.show();
    }

    @Override
    public void stop() {
        if (chat != null) chat.shutdown(); // closing the window disconnects
        Alerts.shutdown();
    }

    void showLogin(String message) {
        if (chat != null) {
            chat.shutdown();
            chat = null;
        }
        show(new LoginView(this, message));
        stage.setTitle("NetChat");
    }

    void showChat(ChatView view, String userName) {
        chat = view;
        baseTitle = "NetChat — " + userName;
        show(view);
        stage.setTitle(baseTitle);
    }

    /** The window title with the number of unread messages in front, for example "(3) NetChat — alice". */
    void setUnread(int count) {
        if (chat == null) return;
        stage.setTitle(count > 0 ? "(" + count + ") " + baseTitle : baseTitle);
    }

    /** Opens a web address in the user's browser, or a file or folder with its default program. */
    void open(String uri) {
        try {
            getHostServices().showDocument(uri);
        } catch (RuntimeException ignored) {
            // nothing sensible to do if the system has no handler
        }
    }

    boolean setting(String key) {
        return pref("s." + key, "true").equals("true");
    }

    /** A setting with several possible values, for example "mention", "all" or "off". */
    String choice(String key, String fallback) {
        return pref("s." + key, fallback);
    }

    void setChoice(String key, String value) {
        prefs("s." + key, value);
    }

    void setSetting(String key, boolean value) {
        prefs("s." + key, String.valueOf(value));
    }

    private void show(Parent root) {
        applyTheme(root);
        scene.setRoot(root);
    }

    boolean isDark() {
        return dark;
    }

    void setDark(boolean value) {
        dark = value;
        prefs("dark", String.valueOf(value));
        applyTheme(scene.getRoot());
    }

    private void applyTheme(Parent root) {
        root.getStyleClass().remove("dark");
        if (dark) root.getStyleClass().add("dark");
    }

    // ---- remembered settings (never the password) -------------------------

    String pref(String key, String fallback) {
        try {
            return prefs.get(key, fallback);
        } catch (RuntimeException e) {
            return fallback; // preferences are only a convenience
        }
    }

    void prefs(String key, String value) {
        try {
            prefs.put(key, value);
        } catch (RuntimeException ignored) {
            // not remembered, nothing else is affected
        }
    }

    Stage stage() {
        return stage;
    }
}