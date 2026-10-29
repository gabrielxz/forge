package forge.view;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

import javax.swing.SwingUtilities;
import javax.swing.Timer;

import com.google.common.collect.ImmutableMap;

import forge.LobbyPlayer;
import forge.Singletons;
import forge.deck.Deck;
import forge.deck.io.DeckSerializer;
import forge.game.GameOutcome;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.player.PlayerStatistics;
import forge.game.player.RegisteredPlayer;
import forge.gamemodes.match.HostedMatch;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.player.GamePlayerUtil;

/**
 * Lotus Ledger duel mode: boots the desktop UI the normal way, then starts a
 * single constructed game between the human seat and one AI opponent and
 * writes the outcome as JSON when the game ends.
 *
 * <pre>
 * duel -id ID -h human.dck -a ai.dck -o outDir [-n "Opponent"] [-p AiProfile] [-life N] [-auto] [-exit SECONDS]
 * </pre>
 *
 * {@code -auto} gives the human seat to the AI as well, so the whole pipeline can
 * be exercised without anyone at the keyboard. {@code -exit} closes Forge that
 * many seconds after the result is written; without it Forge stays on its own
 * match screen until closed by hand.
 */
public final class DuelLauncher {
    private static Map<String, String> params;

    private DuelLauncher() {
    }

    /** Parses the arguments; returns false (after printing usage) when they are unusable. */
    public static boolean parse(final String[] args) {
        params = new HashMap<>();
        String key = null;
        for (int i = 1; i < args.length; i++) {
            final String a = args[i];
            if (a.startsWith("-") && a.length() > 1) {
                key = a.substring(1);
                params.put(key, "");
            } else if (key != null) {
                params.put(key, a);
                key = null;
            }
        }
        for (final String required : new String[] { "id", "h", "a", "o" }) {
            if (params.get(required) == null || params.get(required).isEmpty()) {
                System.out.println("Syntax: forge duel -id <duelId> -h <human.dck> -a <ai.dck> -o <outDir> [-n <opponent name>] [-p <AI profile>] [-life <N>] [-auto] [-exit <seconds>]");
                return false;
            }
        }
        return true;
    }

    /** Waits for the main window, then starts the match on the EDT. Call after the controller has initialized. */
    public static void startWhenReady() {
        final Timer timer = new Timer(500, null);
        timer.addActionListener(e -> {
            if (Singletons.getView() == null || Singletons.getView().getFrame() == null || !Singletons.getView().getFrame().isVisible()) {
                return;
            }
            timer.stop();
            try {
                start();
            } catch (final RuntimeException ex) {
                ex.printStackTrace();
                writeFailure(ex.toString());
            }
        });
        timer.start();
    }

    private static void start() {
        final Deck human = DeckSerializer.fromFile(new File(params.get("h")));
        final Deck ai = DeckSerializer.fromFile(new File(params.get("a")));
        if (human == null || ai == null) {
            throw new IllegalArgumentException("Could not load a deck: " + params.get("h") + " / " + params.get("a"));
        }
        final boolean auto = params.containsKey("auto");
        final String opponentName = params.getOrDefault("n", ai.getName());
        final String profile = params.getOrDefault("p", "");

        final RegisteredPlayer humanSeat = new RegisteredPlayer(human);
        final LobbyPlayer humanPlayer = auto ? GamePlayerUtil.createAiPlayer("Lotus (auto)", profile) : GamePlayerUtil.getGuiPlayer();
        humanSeat.setPlayer(humanPlayer);
        final RegisteredPlayer aiSeat = new RegisteredPlayer(ai);
        final LobbyPlayer aiPlayer = GamePlayerUtil.createAiPlayer(opponentName, profile);
        aiSeat.setPlayer(aiPlayer);
        if (params.containsKey("life")) {
            final int life = Integer.parseInt(params.get("life"));
            humanSeat.setStartingLife(life);
            aiSeat.setStartingLife(life);
        }

        final List<RegisteredPlayer> seats = new ArrayList<>();
        seats.add(humanSeat);
        seats.add(aiSeat);

        final GameRules rules = new GameRules(GameType.Constructed);
        rules.setAppliedVariants(EnumSet.of(GameType.Constructed));
        rules.setGamesPerMatch(1);
        rules.setPlayForAnte(false);
        rules.setMatchAnteRarity(false);

        final HostedMatch hostedMatch = GuiBase.getInterface().hostMatch();
        final IGuiGame gui = GuiBase.getInterface().getNewGuiGame();
        hostedMatch.setEndGameHook(() -> {
            try {
                writeResult(hostedMatch, humanSeat, aiSeat);
            } catch (final RuntimeException ex) {
                ex.printStackTrace();
                writeFailure(ex.toString());
            }
            if (params.containsKey("exit")) {
                final int seconds = params.get("exit").isEmpty() ? 5 : Integer.parseInt(params.get("exit"));
                new Thread(() -> {
                    try {
                        Thread.sleep(seconds * 1000L);
                    } catch (final InterruptedException ignored) {
                    }
                    // Shutdown hooks can wait on the EDT while the match screen is up; halt if exit stalls.
                    new Thread(() -> {
                        try {
                            Thread.sleep(10_000L);
                        } catch (final InterruptedException ignored) {
                        }
                        Runtime.getRuntime().halt(0);
                    }, "lotus-halt").start();
                    System.exit(0);
                }, "lotus-exit").start();
            }
        });
        // The spectator view for an AI-only game is the same match UI with the first seat watched.
        final Map<RegisteredPlayer, IGuiGame> guis = ImmutableMap.of(humanSeat, gui);
        SwingUtilities.invokeLater(() -> hostedMatch.startMatch(rules, null, seats, guis, null));
    }

    private static void writeResult(final HostedMatch hostedMatch, final RegisteredPlayer humanSeat, final RegisteredPlayer aiSeat) {
        final GameOutcome outcome = hostedMatch.getGame() == null ? null : hostedMatch.getGame().getOutcome();
        if (outcome == null) {
            writeFailure("Game ended without an outcome.");
            return;
        }
        final StringBuilder sb = new StringBuilder();
        sb.append("{");
        field(sb, "duelId", params.get("id")).append(",");
        field(sb, "draw", outcome.isDraw()).append(",");
        field(sb, "humanWon", !outcome.isDraw() && outcome.isWinner(humanSeat)).append(",");
        field(sb, "winner", outcome.isDraw() ? null : outcome.getWinningPlayer() == null ? null : outcome.getWinningPlayer().getPlayer().getName()).append(",");
        field(sb, "winCondition", outcome.getWinCondition() == null ? null : outcome.getWinCondition().name()).append(",");
        field(sb, "lastTurn", outcome.getLastTurnNumber()).append(",");
        field(sb, "lifeDelta", outcome.getLifeDelta()).append(",");
        field(sb, "winSpellEffect", outcome.getWinSpellEffect()).append(",");
        field(sb, "auto", params.containsKey("auto")).append(",");
        sb.append("\"players\":[");
        boolean first = true;
        for (final Entry<RegisteredPlayer, PlayerStatistics> e : outcome) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            sb.append("{");
            field(sb, "name", e.getKey().getPlayer().getName()).append(",");
            field(sb, "seat", e.getKey() == humanSeat ? "human" : e.getKey() == aiSeat ? "ai" : "other").append(",");
            field(sb, "outcome", outcome.getOutcomeString(e.getKey()));
            sb.append("}");
        }
        sb.append("],");
        sb.append("\"outcomeStrings\":[");
        first = true;
        for (final String s : outcome.getOutcomeStrings()) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            sb.append(quote(s));
        }
        sb.append("]}");
        write(sb.toString());
    }

    private static void writeFailure(final String message) {
        final StringBuilder sb = new StringBuilder("{");
        field(sb, "duelId", params.get("id")).append(",");
        field(sb, "error", message);
        sb.append("}");
        write(sb.toString());
    }

    private static void write(final String json) {
        final File dir = new File(params.get("o"));
        dir.mkdirs();
        final File tmp = new File(dir, "duel-" + params.get("id") + ".json.tmp");
        final File out = new File(dir, "duel-" + params.get("id") + ".json");
        try {
            Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            System.out.println("Duel result written to " + out.getAbsolutePath());
        } catch (final IOException ex) {
            ex.printStackTrace();
        }
    }

    private static StringBuilder field(final StringBuilder sb, final String name, final Object value) {
        sb.append(quote(name)).append(":");
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else {
            sb.append(quote(value.toString()));
        }
        return sb;
    }

    private static String quote(final String s) {
        final StringBuilder sb = new StringBuilder("\"");
        for (final char c : s.toCharArray()) {
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }
}
