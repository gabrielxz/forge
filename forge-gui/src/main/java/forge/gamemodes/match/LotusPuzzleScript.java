package forge.gamemodes.match;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import forge.game.phase.PhaseType;
import forge.util.FileUtil;

/**
 * An authored solution for a puzzle seat, played step by step by {@link LotusScriptedController}.
 * One step per line; blank lines and lines starting with {@code #} are ignored.
 *
 * <pre>
 * cast Lightning Bolt -> opponent
 * cast Fork -> spell Lightning Bolt
 * cast Fireball x=3 -> opponent; their Craw Wurm
 * activate Channel's Effect times=14
 * activate Prodigal Sorcerer #1 -> opponent
 * wait combat_declare_blockers
 * attack Craw Wurm, Hill Giant
 * block Grizzly Bears = Craw Wurm
 * pass
 * </pre>
 *
 * Targets: {@code opponent}, {@code me}, {@code spell <name>} (on the stack), {@code my <name>},
 * {@code their <name>}, or a bare card name on the battlefield. {@code x=} fixes X; {@code times=}
 * repeats the step; {@code #n} picks the card's n-th ability of that kind (from 1). {@code wait}
 * passes priority until the named phase of the scripted player's turn. {@code pass} passes once.
 */
public final class LotusPuzzleScript {
    public enum Kind { CAST, ACTIVATE, ATTACK, BLOCK, WAIT, PASS }

    public static final class Step {
        public final Kind kind;
        public final String line;
        public final String card;
        public final int ability;
        public final Integer x;
        public final int times;
        public final List<String> targets;
        public final List<String> names;
        public final PhaseType phase;

        Step(final Kind kind, final String line, final String card, final int ability, final Integer x, final int times,
                final List<String> targets, final List<String> names, final PhaseType phase) {
            this.kind = kind;
            this.line = line;
            this.card = card;
            this.ability = ability;
            this.x = x;
            this.times = times;
            this.targets = targets;
            this.names = names;
            this.phase = phase;
        }

        @Override
        public String toString() {
            return line;
        }
    }

    public final List<Step> steps;

    private LotusPuzzleScript(final List<Step> steps) {
        this.steps = Collections.unmodifiableList(steps);
    }

    public static LotusPuzzleScript load(final File file) {
        if (!file.isFile()) {
            throw new IllegalArgumentException("No puzzle script at " + file);
        }
        final List<Step> steps = new ArrayList<>();
        int n = 0;
        for (final String raw : FileUtil.readFile(file)) {
            n++;
            final String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            try {
                steps.add(parse(line));
            } catch (final RuntimeException ex) {
                throw new IllegalArgumentException("Puzzle script line " + n + " (" + line + "): " + ex.getMessage(), ex);
            }
        }
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("Puzzle script " + file + " has no steps");
        }
        return new LotusPuzzleScript(steps);
    }

    static Step parse(final String line) {
        final int space = line.indexOf(' ');
        final String verb = (space < 0 ? line : line.substring(0, space)).toLowerCase();
        final String rest = space < 0 ? "" : line.substring(space + 1).trim();
        switch (verb) {
            case "pass":
                return new Step(Kind.PASS, line, null, 0, null, 1, List.of(), List.of(), null);
            case "wait":
                return new Step(Kind.WAIT, line, null, 0, null, 1, List.of(), List.of(), PhaseType.smartValueOf(rest));
            case "attack":
                return new Step(Kind.ATTACK, line, null, 0, null, 1, List.of(), names(rest), null);
            case "block": {
                final String[] pair = rest.split("=");
                if (pair.length != 2) {
                    throw new IllegalArgumentException("block needs <blocker> = <attacker>");
                }
                return new Step(Kind.BLOCK, line, pair[0].trim(), 0, null, 1, List.of(), List.of(pair[1].trim()), null);
            }
            case "cast":
            case "activate":
                return play(verb.equals("cast") ? Kind.CAST : Kind.ACTIVATE, line, rest);
            default:
                throw new IllegalArgumentException("unknown step '" + verb + "'");
        }
    }

    private static Step play(final Kind kind, final String line, final String rest) {
        final int arrow = rest.indexOf("->");
        final String head = (arrow < 0 ? rest : rest.substring(0, arrow)).trim();
        final List<String> targets = new ArrayList<>();
        if (arrow >= 0) {
            for (final String t : rest.substring(arrow + 2).split(";")) {
                if (!t.trim().isEmpty()) {
                    targets.add(t.trim());
                }
            }
        }
        Integer x = null;
        int times = 1;
        int ability = 1;
        final List<String> words = new ArrayList<>();
        for (final String w : head.split("\\s+")) {
            if (w.startsWith("x=")) {
                x = Integer.parseInt(w.substring(2));
            } else if (w.startsWith("times=")) {
                times = Integer.parseInt(w.substring(6));
            } else if (w.matches("#\\d+")) {
                ability = Integer.parseInt(w.substring(1));
            } else {
                words.add(w);
            }
        }
        if (words.isEmpty()) {
            throw new IllegalArgumentException("no card named");
        }
        return new Step(kind, line, String.join(" ", words), ability, x, times, targets, List.of(), null);
    }

    private static List<String> names(final String list) {
        final List<String> out = new ArrayList<>();
        for (final String s : list.split(",")) {
            if (!s.trim().isEmpty()) {
                out.add(s.trim());
            }
        }
        return out;
    }
}
