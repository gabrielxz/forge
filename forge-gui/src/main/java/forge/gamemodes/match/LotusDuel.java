package forge.gamemodes.match;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.function.Consumer;

import com.google.common.collect.ImmutableMap;

import forge.LobbyPlayer;
import forge.deck.Deck;
import forge.deck.io.DeckSerializer;
import forge.game.GameOutcome;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.PlayerOutcome;
import forge.game.player.PlayerStatistics;
import forge.game.player.RegisteredPlayer;
import forge.gamemodes.puzzle.Puzzle;
import forge.gamemodes.puzzle.PuzzleIO;
import forge.gui.FThreads;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.item.IPaperCard;
import forge.item.PaperCard;
import forge.model.FModel;
import forge.player.GamePlayerUtil;

/**
 * Lotus Ledger duel mode, shared by both UI ports. The port boots itself the
 * normal way, waits for its home screen, and then calls {@link #start}. One
 * match between the human seat and one AI opponent is played, and when the
 * match ends the outcome is written as JSON for the agent that launched Forge.
 *
 * <pre>
 * duel -id ID -h human.dck -a ai.dck -o outDir [-n "Opponent"] [-p AiProfile] [-m games]
 *      [-manaburn] [-life N] [-lifeh N] [-lifea N] [-hand N] [-handh N] [-handa N]
 *      [-boardh "Card;Card"] [-boarda "Card;Card"] [-vanguard] [-auto [-ph AiProfile]] [-exit SECONDS]
 * duel -id ID -puzzle file.pzl -o outDir [-n "Opponent"] [-p AiProfile] [-auto | -script steps.txt] [-exit SECONDS]
 * </pre>
 *
 * {@code -life} sets both seats' starting life; {@code -lifeh} and {@code -lifea} set one
 * seat each. {@code -hand} sets both opening hand sizes; {@code -handh} and {@code -handa}
 * set one seat each. {@code -boardh} and {@code -boarda} name cards a seat starts with on the
 * battlefield, separated by semicolons. {@code -vanguard} plays the
 * Vanguard variant: each deck's [Avatar] section is that seat's avatar, and the avatar's
 * life and hand modifiers apply on top of the starting values. {@code -puzzle} plays a Forge
 * puzzle file instead of two decks; the human seat solves it when the human wins.
 * {@link LotusCapabilities} lists what this build supports, for the app's version check.
 * Every entry in {@code gameOutcomes} carries a {@code log} ({@link LotusMatchLog}): per seat,
 * the cards cast, activated, triggered, attacking and dealing damage, life and the final board.
 *
 * {@code -script} (puzzles only) gives the human seat to {@link LotusScriptedController}, which plays an
 * authored solution ({@link LotusPuzzleScript}) instead of searching for one; the result reports
 * {@code script} with the steps played and the first problem, so a puzzle can be verified when
 * Forge's AI does not find its plan.
 *
 * {@code -ph} (with {@code -auto}) gives the human seat's AI its own profile; the result's
 * {@code profileHuman} reports it.
 *
 * {@code -m 3} plays a best-of-three with Forge's own sideboarding between games.
 * {@code -manaburn} turns on 1993 mana burn. {@code -auto} gives the human seat to
 * the AI as well, so the whole pipeline can be exercised without anyone at the
 * keyboard. {@code -exit} closes Forge that many seconds after the result is
 * written; without it Forge stays on its own match screen until closed by hand.
 */
public final class LotusDuel {
    private static Map<String, String> params;
    private static Consumer<String> resultListener;
    /** One log per game of the match, in order. */
    private static final List<LotusMatchLog> logs = new ArrayList<>();
    /** The scripted puzzle seat, when {@code -script} was given. */
    private static LotusScriptedPlayer scripted;
    /** Cards each seat starts with on the battlefield ({@code -boardh}, {@code -boarda}), reported in the result. */
    private static List<String> boardHuman = new ArrayList<>();
    private static List<String> boardAi = new ArrayList<>();

    private LotusDuel() {
    }

    /** Receives the result JSON once it is written. The Android port posts it over HTTPS; the desktop agent reads the file. */
    public static void setResultListener(final Consumer<String> listener) {
        resultListener = listener;
    }

    /** True once a duel's arguments are parsed: this process exists to play that one match. */
    public static boolean isActive() {
        return params != null;
    }

    public static boolean isDuel(final String[] args) {
        return args.length > 0 && "duel".equalsIgnoreCase(args[0]);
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
        final String[] needed = params.containsKey("puzzle") ? new String[] { "id", "o", "puzzle" } : new String[] { "id", "h", "a", "o" };
        for (final String required : needed) {
            if (params.get(required) == null || params.get(required).isEmpty()) {
                System.out.println("Syntax: forge duel -id <duelId> -h <human.dck> -a <ai.dck> -o <outDir> [-n <opponent name>] [-p <AI profile>] [-m <games>] [-manaburn] [-life <N>] [-auto] [-exit <seconds>]");
                return false;
            }
        }
        return true;
    }

    /**
     * Starts the match. Safe to call from any thread once the UI is up; the
     * match itself is started on the UI thread. `exitAction` runs when the
     * result has been written and {@code -exit} was given.
     */
    public static void start(final Runnable exitAction) {
        try {
            startMatch(exitAction);
        } catch (final RuntimeException ex) {
            ex.printStackTrace();
            writeFailure(ex.toString());
            // A match that could not start leaves nothing to play: close as a finished one does, so the launcher is not left waiting.
            scheduleExit(exitAction);
        }
    }

    private static int intParam(final String key) {
        return Integer.parseInt(params.get(key));
    }

    /** The card names of a {@code -boardh} or {@code -boarda} argument, separated by semicolons. */
    private static List<String> startingBoard(final String key) {
        final List<String> names = new ArrayList<>();
        final String raw = params.get(key);
        if (raw == null) {
            return names;
        }
        for (final String part : raw.split(";")) {
            final String name = part.trim();
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    private static List<IPaperCard> papers(final List<String> names) {
        final List<IPaperCard> cards = new ArrayList<>();
        for (final String name : names) {
            final PaperCard card = FModel.getMagicDb().getCommonCards().getCard(name);
            if (card == null) {
                throw new IllegalArgumentException("No such card for a starting board: " + name);
            }
            cards.add(card);
        }
        return cards;
    }

    private static void names(final StringBuilder sb, final String key, final List<String> names) {
        sb.append(quote(key)).append(":[");
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(quote(names.get(i)));
        }
        sb.append("]");
    }

    private static void startMatch(final Runnable exitAction) {
        if (params.containsKey("puzzle")) {
            startPuzzle(exitAction);
            return;
        }
        final Deck human = DeckSerializer.fromFile(new File(params.get("h")));
        final Deck ai = DeckSerializer.fromFile(new File(params.get("a")));
        if (human == null || ai == null) {
            throw new IllegalArgumentException("Could not load a deck: " + params.get("h") + " / " + params.get("a"));
        }
        final boolean auto = params.containsKey("auto");
        final String opponentName = params.getOrDefault("n", ai.getName());
        final String profile = params.getOrDefault("p", "");

        final RegisteredPlayer humanSeat = new RegisteredPlayer(human);
        // -ph gives the auto human seat its own profile, so two profiles can be compared on the same decks.
        final LobbyPlayer humanPlayer = auto ? GamePlayerUtil.createAiPlayer("Lotus (auto)", params.getOrDefault("ph", profile)) : GamePlayerUtil.getGuiPlayer();
        humanSeat.setPlayer(humanPlayer);
        final RegisteredPlayer aiSeat = new RegisteredPlayer(ai);
        aiSeat.setPlayer(GamePlayerUtil.createAiPlayer(opponentName, profile));
        if (params.containsKey("life")) {
            final int life = intParam("life");
            humanSeat.setStartingLife(life);
            aiSeat.setStartingLife(life);
        }
        if (params.containsKey("lifeh")) {
            humanSeat.setStartingLife(intParam("lifeh"));
        }
        if (params.containsKey("lifea")) {
            aiSeat.setStartingLife(intParam("lifea"));
        }
        if (params.containsKey("hand")) {
            humanSeat.setStartingHand(intParam("hand"));
            aiSeat.setStartingHand(intParam("hand"));
        }
        if (params.containsKey("handh")) {
            humanSeat.setStartingHand(intParam("handh"));
        }
        if (params.containsKey("handa")) {
            aiSeat.setStartingHand(intParam("handa"));
        }
        // House rules: cards a seat starts with on the battlefield, by name. An unknown name fails the match before it starts.
        boardHuman = startingBoard("boardh");
        boardAi = startingBoard("boarda");
        if (!boardHuman.isEmpty()) {
            humanSeat.addExtraCardsOnBattlefield(papers(boardHuman));
        }
        if (!boardAi.isEmpty()) {
            aiSeat.addExtraCardsOnBattlefield(papers(boardAi));
        }
        final boolean vanguard = params.containsKey("vanguard");
        if (vanguard) {
            // Avatars add their life and hand modifiers to whatever the seat starts with.
            humanSeat.assignVanguardAvatar();
            aiSeat.assignVanguardAvatar();
            if (humanSeat.getVanguardAvatars() == null || humanSeat.getVanguardAvatars().isEmpty()
                    || aiSeat.getVanguardAvatars() == null || aiSeat.getVanguardAvatars().isEmpty()) {
                throw new IllegalArgumentException("Vanguard needs an [Avatar] section in both decks.");
            }
        }

        final List<RegisteredPlayer> seats = new ArrayList<>();
        seats.add(humanSeat);
        seats.add(aiSeat);

        final int games = params.containsKey("m") && !params.get("m").isEmpty() ? Integer.parseInt(params.get("m")) : 1;
        final GameRules rules = new GameRules(GameType.Constructed);
        rules.setAppliedVariants(vanguard ? EnumSet.of(GameType.Constructed, GameType.Vanguard) : EnumSet.of(GameType.Constructed));
        rules.setGamesPerMatch(games);
        rules.setPlayForAnte(false);
        rules.setMatchAnteRarity(false);
        rules.setManaBurn(params.containsKey("manaburn"));
        rules.setSideboardForAI(games > 1);

        final HostedMatch hostedMatch = GuiBase.getInterface().hostMatch();
        final IGuiGame gui = GuiBase.getInterface().getNewGuiGame();
        logs.clear();
        hostedMatch.setStartGameHook(() -> logs.add(LotusMatchLog.begin(hostedMatch.getGame(), humanSeat, aiSeat)));
        hostedMatch.setEndGameHook(() -> {
            finishLog();
            final Match match = hostedMatch.getMatch();
            if (match != null && !match.isMatchOver()) {
                System.out.println("Duel game over; match continues (" + match.getOutcomes().size() + " of " + games + ")");
                return;
            }
            try {
                writeResult(hostedMatch, humanSeat, aiSeat, games, null);
            } catch (final RuntimeException ex) {
                ex.printStackTrace();
                writeFailure(ex.toString());
            }
            scheduleExit(exitAction);
        });
        final Map<RegisteredPlayer, IGuiGame> guis = ImmutableMap.of(humanSeat, gui);
        FThreads.invokeInEdtNowOrLater(() -> hostedMatch.startMatch(rules, null, seats, guis, null));
    }

    private static void scheduleExit(final Runnable exitAction) {
        if (!params.containsKey("exit")) {
            return;
        }
        final int seconds = params.get("exit").isEmpty() ? 5 : intParam("exit");
        new Thread(() -> {
            sleep(seconds * 1000L);
            // The port's exit path can wait on its UI thread while the match screen is up; halt if it stalls.
            new Thread(() -> {
                sleep(10_000L);
                Runtime.getRuntime().halt(0);
            }, "lotus-halt").start();
            exitAction.run();
        }, "lotus-exit").start();
    }

    /** A Forge puzzle: empty libraries, the puzzle's board applied when the game starts, solved when the human wins. */
    private static void startPuzzle(final Runnable exitAction) {
        final File file = new File(params.get("puzzle"));
        final Puzzle puzzle = loadPuzzle(file);
        final boolean auto = params.containsKey("auto");
        final String profile = params.getOrDefault("p", "");
        final RegisteredPlayer humanSeat = new RegisteredPlayer(new Deck());
        if (params.containsKey("script")) {
            scripted = new LotusScriptedPlayer("Lotus (script)", LotusPuzzleScript.load(new File(params.get("script"))));
            scripted.setAiProfile(profile.isEmpty() ? "Default" : profile);
            humanSeat.setPlayer(scripted);
        } else {
            humanSeat.setPlayer(auto ? GamePlayerUtil.createAiPlayer("Lotus (auto)", profile) : GamePlayerUtil.getGuiPlayer());
        }
        humanSeat.setStartingHand(0);
        final RegisteredPlayer aiSeat = new RegisteredPlayer(new Deck());
        aiSeat.setPlayer(GamePlayerUtil.createAiPlayer(params.getOrDefault("n", "Puzzle"), profile));
        aiSeat.setStartingHand(0);
        final List<RegisteredPlayer> seats = new ArrayList<>();
        seats.add(humanSeat);
        seats.add(aiSeat);
        final GameRules rules = new GameRules(GameType.Puzzle);
        rules.setGamesPerMatch(1);
        final HostedMatch hostedMatch = GuiBase.getInterface().hostMatch();
        logs.clear();
        hostedMatch.setStartGameHook(() -> {
            puzzle.applyToGame(hostedMatch.getGame());
            logs.add(LotusMatchLog.begin(hostedMatch.getGame(), humanSeat, aiSeat));
        });
        hostedMatch.setEndGameHook(() -> {
            finishLog();
            try {
                writeResult(hostedMatch, humanSeat, aiSeat, 1, puzzle);
            } catch (final RuntimeException ex) {
                ex.printStackTrace();
                writeFailure(ex.toString());
            }
            scheduleExit(exitAction);
        });
        final Map<RegisteredPlayer, IGuiGame> guis = ImmutableMap.of(humanSeat, GuiBase.getInterface().getNewGuiGame());
        FThreads.invokeInEdtNowOrLater(() -> hostedMatch.startMatch(rules, null, seats, guis, null));
    }

    private static void finishLog() {
        if (logs.isEmpty()) {
            return;
        }
        try {
            logs.get(logs.size() - 1).finish();
        } catch (final RuntimeException ex) {
            ex.printStackTrace();
        }
    }

    static Puzzle loadPuzzle(final File file) {
        if (!file.isFile()) {
            throw new IllegalArgumentException("No puzzle file at " + file);
        }
        final Map<String, List<String>> sections = forge.util.FileSection.parseSections(forge.util.FileUtil.readFile(file));
        return new Puzzle(sections, file.getName().replace(PuzzleIO.SUFFIX_DATA, ""), false);
    }

    private static void writeResult(final HostedMatch hostedMatch, final RegisteredPlayer humanSeat, final RegisteredPlayer aiSeat, final int games, final Puzzle puzzle) {
        final Match match = hostedMatch.getMatch();
        final List<GameOutcome> outcomes = match == null ? new ArrayList<>() : new ArrayList<>(match.getOutcomes());
        if (outcomes.isEmpty()) {
            writeFailure("Match ended without an outcome.");
            return;
        }
        int humanWins = 0;
        int aiWins = 0;
        for (final GameOutcome o : outcomes) {
            if (o.isDraw()) {
                continue;
            }
            if (o.isWinner(humanSeat)) {
                humanWins++;
            } else if (o.isWinner(aiSeat)) {
                aiWins++;
            }
        }
        final GameOutcome last = outcomes.get(outcomes.size() - 1);
        final StringBuilder sb = new StringBuilder();
        sb.append("{");
        field(sb, "duelId", params.get("id")).append(",");
        field(sb, "specVersion", LotusCapabilities.SPEC_VERSION).append(",");
        field(sb, "games", games).append(",");
        field(sb, "humanWins", humanWins).append(",");
        field(sb, "aiWins", aiWins).append(",");
        field(sb, "draw", humanWins == aiWins).append(",");
        field(sb, "humanWon", humanWins > aiWins).append(",");
        field(sb, "winner", humanWins == aiWins ? null : (humanWins > aiWins ? humanSeat : aiSeat).getPlayer().getName()).append(",");
        field(sb, "winCondition", last.getWinCondition() == null ? null : last.getWinCondition().name()).append(",");
        field(sb, "lastTurn", last.getLastTurnNumber()).append(",");
        field(sb, "lifeDelta", last.getLifeDelta()).append(",");
        field(sb, "winSpellEffect", last.getWinSpellEffect()).append(",");
        field(sb, "manaBurn", params.containsKey("manaburn")).append(",");
        field(sb, "auto", params.containsKey("auto")).append(",");
        field(sb, "profile", params.getOrDefault("p", "")).append(",");
        field(sb, "profileHuman", params.containsKey("auto") ? params.getOrDefault("ph", params.getOrDefault("p", "")) : null).append(",");
        field(sb, "vanguard", params.containsKey("vanguard")).append(",");
        field(sb, "startingLifeHuman", humanSeat.getStartingLife()).append(",");
        field(sb, "startingLifeAi", aiSeat.getStartingLife()).append(",");
        field(sb, "startingHandHuman", humanSeat.getStartingHand()).append(",");
        field(sb, "startingHandAi", aiSeat.getStartingHand()).append(",");
        names(sb, "boardHuman", boardHuman);
        sb.append(",");
        names(sb, "boardAi", boardAi);
        sb.append(",");
        if (puzzle != null) {
            field(sb, "puzzle", puzzle.getName()).append(",");
            field(sb, "puzzleSolved", humanWins > aiWins).append(",");
            final LotusScriptedController sc = scripted == null ? null : scripted.controller();
            if (sc != null) {
                sb.append("\"script\":{");
                field(sb, "steps", sc.stepCount()).append(",");
                field(sb, "played", sc.stepsPlayed()).append(",");
                field(sb, "problem", sc.problem());
                sb.append("},");
            }
        }
        sb.append("\"gameOutcomes\":[");
        boolean firstGame = true;
        for (int i = 0; i < outcomes.size(); i++) {
            final GameOutcome o = outcomes.get(i);
            if (!firstGame) {
                sb.append(",");
            }
            firstGame = false;
            sb.append("{");
            field(sb, "draw", o.isDraw()).append(",");
            field(sb, "humanWon", !o.isDraw() && o.isWinner(humanSeat)).append(",");
            field(sb, "winCondition", o.getWinCondition() == null ? null : o.getWinCondition().name()).append(",");
            field(sb, "lastTurn", o.getLastTurnNumber()).append(",");
            field(sb, "lifeDelta", o.getLifeDelta()).append(",");
            sb.append("\"log\":");
            appendLog(sb, i < logs.size() ? logs.get(i) : null, o, humanSeat, aiSeat);
            sb.append("}");
        }
        sb.append("],");
        sb.append("\"players\":[");
        boolean first = true;
        for (final Entry<RegisteredPlayer, PlayerStatistics> e : last) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            sb.append("{");
            field(sb, "name", e.getKey().getPlayer().getName()).append(",");
            field(sb, "seat", e.getKey() == humanSeat ? "human" : e.getKey() == aiSeat ? "ai" : "other").append(",");
            field(sb, "outcome", last.getOutcomeString(e.getKey()));
            sb.append("}");
        }
        sb.append("],");
        sb.append("\"outcomeStrings\":[");
        first = true;
        for (final String s : last.getOutcomeStrings()) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            sb.append(quote(s));
        }
        sb.append("]}");
        write(sb.toString());
    }

    /** A game's {@link LotusMatchLog} as JSON, or null when the game was not logged. */
    private static void appendLog(final StringBuilder sb, final LotusMatchLog log, final GameOutcome o, final RegisteredPlayer humanSeat, final RegisteredPlayer aiSeat) {
        if (log == null) {
            sb.append("null");
            return;
        }
        String lossReason = null;
        for (final Entry<RegisteredPlayer, PlayerStatistics> e : o) {
            log.setMulligans(e.getKey() == humanSeat ? "human" : e.getKey() == aiSeat ? "ai" : "other", e.getValue().getMulliganCount());
            final PlayerOutcome po = e.getValue().getOutcome();
            if (po != null && po.lossState != null && !o.isDraw() && !o.isWinner(e.getKey())) {
                lossReason = po.lossState.name();
            }
        }
        sb.append("{");
        field(sb, "lossReason", lossReason).append(",");
        final String loser = o.isDraw() ? null : o.isWinner(humanSeat) ? "ai" : "human";
        final String[] blow = loser == null ? null : log.finalBlow(loser);
        sb.append("\"finalBlow\":");
        if (blow == null) {
            sb.append("null");
        } else {
            sb.append("{");
            field(sb, "seat", blow[0]).append(",");
            field(sb, "card", blow[1]);
            sb.append("}");
        }
        for (final Entry<String, LotusMatchLog.Seat> e : log.seats.entrySet()) {
            final LotusMatchLog.Seat s = e.getValue();
            sb.append(",").append(quote(e.getKey())).append(":{");
            field(sb, "startingLife", s.startingLife).append(",");
            field(sb, "finalLife", s.finalLife).append(",");
            field(sb, "maxLife", s.maxLife).append(",");
            field(sb, "minLife", s.minLife).append(",");
            field(sb, "lifeGained", s.lifeGained).append(",");
            field(sb, "lifeLost", s.lifeLost).append(",");
            field(sb, "poison", s.poison).append(",");
            field(sb, "library", s.library).append(",");
            field(sb, "hand", s.hand).append(",");
            field(sb, "mulligans", s.mulligans).append(",");
            field(sb, "landsPlayed", s.landsPlayed).append(",");
            field(sb, "tokensCreated", s.tokensCreated).append(",");
            field(sb, "landAttacks", s.landAttacks).append(",");
            field(sb, "artifactAttacks", s.artifactAttacks).append(",");
            field(sb, "tokenAttacks", s.tokenAttacks).append(",");
            counts(sb, "cast", s.cast).append(",");
            counts(sb, "activated", s.activated).append(",");
            counts(sb, "triggered", s.triggered).append(",");
            counts(sb, "attacked", s.attacked).append(",");
            counts(sb, "combatDamage", s.combatDamage).append(",");
            counts(sb, "otherDamage", s.otherDamage).append(",");
            counts(sb, "died", s.died).append(",");
            counts(sb, "battlefield", s.battlefield);
            sb.append("}");
        }
        sb.append("}");
    }

    private static StringBuilder counts(final StringBuilder sb, final String name, final Map<String, Integer> m) {
        sb.append(quote(name)).append(":{");
        boolean first = true;
        for (final Entry<String, Integer> e : m.entrySet()) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            sb.append(quote(e.getKey())).append(":").append(e.getValue());
        }
        return sb.append("}");
    }

    public static void writeFailure(final String message) {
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
            Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            System.out.println("Duel result written to " + out.getAbsolutePath());
        } catch (final IOException ex) {
            ex.printStackTrace();
        }
        if (resultListener != null) {
            resultListener.accept(json);
        }
    }

    private static void sleep(final long ms) {
        try {
            Thread.sleep(ms);
        } catch (final InterruptedException ignored) {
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
