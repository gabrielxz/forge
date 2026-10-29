package forge.view;

import javax.swing.Timer;

import forge.Singletons;
import forge.gamemodes.match.LotusDuel;

/**
 * Swing side of the Lotus Ledger duel mode: waits for the main window, then
 * hands over to {@link LotusDuel}. See that class for the arguments.
 */
public final class DuelLauncher {
    private DuelLauncher() {
    }

    public static boolean parse(final String[] args) {
        return LotusDuel.parse(args);
    }

    /** Call after the controller has initialized. */
    public static void startWhenReady() {
        final Timer timer = new Timer(500, null);
        timer.addActionListener(e -> {
            if (Singletons.getView() == null || Singletons.getView().getFrame() == null || !Singletons.getView().getFrame().isVisible()) {
                return;
            }
            timer.stop();
            LotusDuel.start(() -> System.exit(0));
        });
        timer.start();
    }
}
