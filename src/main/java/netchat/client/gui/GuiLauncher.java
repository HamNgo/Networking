package netchat.client.gui;

import javafx.application.Application;

/**
 * Starts the JavaFX client from a plain class.
 *
 * Starting a class that extends Application straight from a jar on the class path makes the Java
 * launcher complain that "JavaFX runtime components are missing". Going through this class avoids that.
 * Usage: java -cp target/netchat-1.0-all.jar netchat.client.gui.GuiLauncher
 */
public final class GuiLauncher {
    private GuiLauncher() {
    }

    public static void main(String[] args) {
        Application.launch(ChatApp.class, args);
    }
}