package netchat.client.gui;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.shape.SVGPath;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import netchat.client.ChatConnection;
import netchat.common.Protocol;
import netchat.common.TlsSupport;

import javax.net.ssl.SSLSocketFactory;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/** The first screen: where the server is, which certificate to trust, and who you are. */
final class LoginView extends StackPane {
    private final ChatApp app;
    private final TextField hostField = new TextField();
    private final TextField certField = new TextField();
    private final TextField userField = new TextField();
    private final PasswordField passField = new PasswordField();
    private final ToggleButton signInTab = new ToggleButton("Sign in");
    private final ToggleButton registerTab = new ToggleButton("Create account");
    private final Label heading = new Label();
    private final Label subheading = new Label();
    private final Button serverToggle = new Button();
    private final VBox serverBox;
    private final Button connectButton = new Button();
    private final Label statusLabel = new Label();
    private final ProgressIndicator spinner = new ProgressIndicator();

    LoginView(ChatApp app, String message) {
        this.app = app;
        getStyleClass().add("login-root");

        // ---- left: the brand -------------------------------------------
        SVGPath bubble = new SVGPath();
        bubble.setContent("M6 4 H26 A4 4 0 0 1 30 8 V20 A4 4 0 0 1 26 24 H16 L9 30 V24 H6 A4 4 0 0 1 2 20 V8 A4 4 0 0 1 6 4 Z");
        bubble.getStyleClass().add("brand-bubble");
        StackPane mark = new StackPane(bubble);
        mark.getStyleClass().add("brand-mark");
        mark.setMaxSize(64, 64);
        mark.setMinSize(64, 64);
        Label logo = new Label("NetChat");
        logo.getStyleClass().add("login-logo");
        Label tagline = new Label("Secure chat and file sharing on your own network.");
        tagline.getStyleClass().add("login-tagline");
        tagline.setWrapText(true);
        VBox brand = new VBox(10, mark, logo, tagline);
        brand.getStyleClass().add("login-brand");
        brand.setAlignment(Pos.CENTER_LEFT);

        // ---- right: the form -------------------------------------------
        hostField.setId("hostField");
        hostField.setPromptText("Leave empty to find a server on the LAN");
        hostField.setText(app.pref("host", ""));

        certField.setId("certField");
        certField.setText(app.pref("cert", TlsSupport.CERT_FILE));
        Button browse = new Button("Browse…");
        browse.setId("browseButton");
        browse.setOnAction(e -> chooseCertificate());
        HBox certRow = new HBox(8, certField, browse);
        HBox.setHgrow(certField, Priority.ALWAYS);

        userField.setId("userField");
        userField.setPromptText("2-16 letters, digits or _");
        userField.setText(app.pref("user", ""));
        passField.setId("passField");
        passField.setPromptText("Password");

        ToggleGroup group = new ToggleGroup();
        signInTab.setToggleGroup(group);
        registerTab.setToggleGroup(group);
        signInTab.setId("signInTab");
        registerTab.setId("registerTab");
        signInTab.setSelected(true);
        signInTab.setMaxWidth(Double.MAX_VALUE);
        registerTab.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(signInTab, Priority.ALWAYS);
        HBox.setHgrow(registerTab, Priority.ALWAYS);
        group.selectedToggleProperty().addListener((o, was, now) -> {
            if (now == null) group.selectToggle(was); // one of the two is always chosen
            else updateMode();
        });
        HBox tabs = new HBox(signInTab, registerTab);
        tabs.getStyleClass().add("segmented");
        signInTab.getStyleClass().add("segment");
        registerTab.getStyleClass().add("segment");

        heading.getStyleClass().add("login-heading");
        subheading.getStyleClass().add("login-subheading");

        serverBox = new VBox(10, field("Server", hostField), field("Server certificate", certRow));
        serverBox.getStyleClass().add("server-box");
        serverBox.managedProperty().bind(serverBox.visibleProperty());
        serverToggle.setId("serverToggle");
        serverToggle.getStyleClass().add("link-button");
        serverToggle.setOnAction(e -> showServer(!serverBox.isVisible()));
        boolean certMissing = !Files.isRegularFile(Path.of(certField.getText().strip().isEmpty() ? "-" : certField.getText().strip()));
        showServer(certMissing); // normally tucked away: it is set once and remembered

        connectButton.setId("connectButton");
        connectButton.setDefaultButton(true);
        connectButton.setMaxWidth(Double.MAX_VALUE);
        connectButton.getStyleClass().addAll("primary", "big");
        connectButton.setOnAction(e -> connect());

        spinner.setPrefSize(20, 20);
        spinner.setVisible(false);
        spinner.managedProperty().bind(spinner.visibleProperty()); // takes no room while hidden
        statusLabel.setId("statusLabel");
        statusLabel.setWrapText(true);
        statusLabel.getStyleClass().add("login-status");
        statusLabel.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(statusLabel, Priority.ALWAYS);
        HBox status = new HBox(8, spinner, statusLabel);
        status.setAlignment(Pos.CENTER_LEFT);
        statusLabel.managedProperty().bind(statusLabel.textProperty().isNotEmpty());
        statusLabel.visibleProperty().bind(statusLabel.textProperty().isNotEmpty());
        if (message != null) showError(message);

        VBox form = new VBox(14,
                new VBox(4, heading, subheading),
                tabs,
                field("User name", userField),
                field("Password", passField),
                connectButton, status,
                serverToggle, serverBox);
        form.getStyleClass().add("login-form");
        form.setMaxWidth(380);
        form.setMaxHeight(VBox.USE_PREF_SIZE);
        updateMode();

        StackPane right = new StackPane(form);
        right.getStyleClass().add("login-right");
        StackPane.setAlignment(form, Pos.TOP_CENTER); // fixed top, so the form does not move when a message appears
        StackPane.setMargin(form, new Insets(110, 0, 0, 0));

        HBox split = new HBox(brand, right);
        brand.prefWidthProperty().bind(widthProperty().multiply(0.42));
        brand.setMinWidth(300);
        HBox.setHgrow(right, Priority.ALWAYS);
        getChildren().add(split);

        Platform.runLater(() -> (userField.getText().isEmpty() ? userField : passField).requestFocus());
    }

    private boolean registering() {
        return registerTab.isSelected();
    }

    private void updateMode() {
        boolean reg = registering();
        heading.setText(reg ? "Create your account" : "Welcome back");
        subheading.setText(reg ? "Pick a name and a password to get started." : "Sign in to continue to your chats.");
        connectButton.setText(reg ? "Create account" : "Sign in");
    }

    private void showServer(boolean show) {
        serverBox.setVisible(show);
        serverToggle.setText((show ? "▾ " : "▸ ") + "Server settings");
    }

    private static VBox field(String label, javafx.scene.Node input) {
        Label l = new Label(label);
        l.getStyleClass().add("field-label");
        return new VBox(4, l, input);
    }

    private void chooseCertificate() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Choose the server certificate (netchat.cer)");
        chooser.getExtensionFilters().addAll(
                new FileChooser.ExtensionFilter("Certificates", "*.cer", "*.crt", "*.pem"),
                new FileChooser.ExtensionFilter("All files", "*.*"));
        File current = new File(certField.getText().strip());
        if (current.getParentFile() != null && current.getParentFile().isDirectory()) {
            chooser.setInitialDirectory(current.getParentFile());
        }
        File chosen = chooser.showOpenDialog(app.stage());
        if (chosen != null) certField.setText(chosen.getPath());
    }

    // ---- connecting ------------------------------------------------------

    private void connect() {
        String hostText = hostField.getText().strip();
        String certText = certField.getText().strip();
        String name = userField.getText().strip();
        String password = passField.getText();
        boolean register = registering();
        if (name.isEmpty() || password.isEmpty()) {
            showError("Enter a user name and a password.");
            return;
        }
        if (certText.isEmpty()) {
            showServer(true);
            showError("Choose the server certificate (netchat.cer).");
            return;
        }
        app.prefs("host", hostText);
        app.prefs("cert", certText);
        app.prefs("user", name);

        setBusy(true, "Connecting…");
        ChatView view = new ChatView(app, name); // built here (on the UI thread); it receives everything the server says
        view.onLoginFailed(reason -> {
            setBusy(false, null);
            showError(reason);
        });

        Thread worker = new Thread(() -> {
            try {
                Path cert = Path.of(certText);
                SSLSocketFactory tls = ChatConnection.loadCertificate(cert);
                // How to reach the server. The chat screen keeps it, to reconnect without asking again.
                ChatView.Connector connector = (events, status) -> {
                    String host;
                    int port = Protocol.TCP_PORT;
                    if (hostText.isEmpty()) {
                        status.accept("Looking for a server on the LAN…");
                        String[] found = ChatConnection.discover();
                        if (found == null) {
                            throw new IllegalStateException("No server found on the LAN. Type the server's address in the Server field.");
                        }
                        host = found[0];
                        port = Integer.parseInt(found[1]);
                    } else {
                        int colon = hostText.lastIndexOf(':');
                        if (colon > 0 && hostText.indexOf(':') == colon) { // host:port, not an IPv6 address
                            host = hostText.substring(0, colon);
                            port = Integer.parseInt(hostText.substring(colon + 1));
                        } else {
                            host = hostText;
                        }
                    }
                    status.accept("Connecting securely…");
                    return ChatConnection.connect(tls, host, port, cert, events);
                };
                ChatConnection connection = connector.open(view, text -> Platform.runLater(() -> statusLabel.setText(text)));
                view.attach(connection);
                view.rememberLogin(connector, password);
                connection.start();
                connection.login(name, password, register);
                // The answer arrives as loggedIn() or loginFailed() on the view.
            } catch (ChatConnection.ConnectException e) {
                fail(e.getMessage() + (e.hint() != null ? "\n" + e.hint() : ""));
            } catch (Exception e) {
                fail(e instanceof IllegalStateException ? e.getMessage() : "Cannot connect: " + e.getMessage());
            }
        }, "gui-connect");
        worker.setDaemon(true);
        worker.start();
    }

    private void fail(String message) {
        Platform.runLater(() -> {
            setBusy(false, null);
            showServer(true); // most likely the address or the certificate
            showError(message);
        });
    }

    private void setBusy(boolean busy, String message) {
        hostField.setDisable(busy);
        certField.setDisable(busy);
        userField.setDisable(busy);
        passField.setDisable(busy);
        signInTab.setDisable(busy);
        registerTab.setDisable(busy);
        connectButton.setDisable(busy);
        spinner.setVisible(busy);
        statusLabel.getStyleClass().remove("error");
        statusLabel.setText(message == null ? "" : message);
    }

    private void showError(String message) {
        statusLabel.getStyleClass().remove("error");
        statusLabel.getStyleClass().add("error");
        statusLabel.setText(message);
    }
}