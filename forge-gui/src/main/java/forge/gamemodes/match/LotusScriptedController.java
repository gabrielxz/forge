package forge.gamemodes.match;

import java.util.ArrayList;
import java.util.List;

import forge.LobbyPlayer;
import forge.ai.ComputerUtil;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;

/**
 * A puzzle seat that plays an authored {@link LotusPuzzleScript} and nothing else. It is Forge's AI
 * controller with its decisions replaced: at priority it plays the next step when the rules allow it
 * now and passes otherwise, with the targets and X the script names; it attacks and blocks only as
 * scripted. Costs are paid by the AI's own payment code, so a step that cannot be paid fails. Choices
 * the script does not cover (an optional trigger, new targets for a copy) stay with the AI.
 *
 * The first step the engine refuses stops the script; {@link #problem()} says why, or names the step
 * the game ended before.
 */
public final class LotusScriptedController extends PlayerControllerAi {
    private final LotusPuzzleScript script;
    private int index;
    private int repeat;
    private String problem;
    private SpellAbility pending;
    /** Why the current step was last passed over, for the report when the game ends before it is played. */
    private String miss;

    public LotusScriptedController(final Game game, final Player p, final LobbyPlayer lp, final LotusPuzzleScript script) {
        super(game, p, lp);
        this.script = script;
    }

    /** How many steps were carried out. */
    public int stepsPlayed() {
        return index;
    }

    public int stepCount() {
        return script.steps.size();
    }

    /** Why the script stopped early, or, once the game is over, which step it never reached; null when every step was played. */
    public String problem() {
        if (problem != null) {
            return problem;
        }
        return index < script.steps.size() ? "step " + (index + 1) + " was never played: " + script.steps.get(index) + (miss == null ? "" : " (" + miss + ")") : null;
    }

    private LotusPuzzleScript.Step current() {
        return problem == null && index < script.steps.size() ? script.steps.get(index) : null;
    }

    private void advance() {
        repeat++;
        if (repeat >= script.steps.get(index).times) {
            index++;
            repeat = 0;
        }
    }

    private void fail(final String why) {
        if (problem == null) {
            problem = "step " + (index + 1) + " (" + script.steps.get(index) + "): " + why;
            System.out.println("[Lotus script] " + problem);
        }
    }

    private boolean myPhase(final LotusPuzzleScript.Step s) {
        final PhaseHandler ph = getGame().getPhaseHandler();
        return ph.getPlayerTurn() == player && ph.getPhase() == s.phase;
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        LotusPuzzleScript.Step s = current();
        while (s != null && s.kind == LotusPuzzleScript.Kind.WAIT && myPhase(s)) {
            advance();
            s = current();
        }
        if (s == null) {
            return null;
        }
        switch (s.kind) {
            case PASS:
                advance();
                return null;
            case CAST:
            case ACTIVATE: {
                final SpellAbility sa = find(s);
                if (sa == null) {
                    return null; // not playable yet (a sorcery while the stack resolves): pass
                }
                pending = sa;
                final List<SpellAbility> out = new ArrayList<>();
                out.add(sa);
                return out;
            }
            default:
                return null; // waits, attacks and blocks are taken when the game reaches them
        }
    }

    @Override
    public boolean playChosenSpellAbility(final SpellAbility sa) {
        final LotusPuzzleScript.Step s = current();
        if (s == null || sa != pending) {
            return super.playChosenSpellAbility(sa);
        }
        pending = null;
        if (sa.isLandAbility()) {
            sa.resolve();
            advance();
            return true;
        }
        // A mana ability floats its mana and keeps priority, so its repeats are taken together.
        final int runs = sa.isManaAbility() ? s.times - repeat : 1;
        for (int i = 0; i < runs; i++) {
            if (s.x != null) {
                sa.setXManaCostPaid(s.x);
            }
            if (!ComputerUtil.handlePlayingSpellAbility(player, sa, chosen -> target(chosen, s))) {
                fail("the engine refused it (cost, timing or targets)");
                return true;
            }
            advance();
        }
        return true;
    }

    /** The step's spell or ability, when the rules allow playing it now. */
    private SpellAbility find(final LotusPuzzleScript.Step s) {
        final List<Card> cards = new ArrayList<>();
        if (s.kind == LotusPuzzleScript.Kind.CAST) {
            cards.addAll(player.getCardsIn(ZoneType.Hand));
        } else {
            cards.addAll(player.getCardsIn(ZoneType.Battlefield));
            cards.addAll(player.getCardsIn(ZoneType.Command));
            cards.addAll(player.getCardsIn(ZoneType.Hand));
            cards.addAll(player.getCardsIn(ZoneType.Graveyard));
        }
        miss = "no card named " + s.card + "; " + names(cards);
        for (final Card c : cards) {
            if (!named(c, s.card)) {
                continue;
            }
            final List<SpellAbility> options = new ArrayList<>();
            if (s.kind == LotusPuzzleScript.Kind.CAST) {
                for (final SpellAbility sa : c.getAllPossibleAbilities(player, false)) {
                    if (sa.isSpell() || sa.isLandAbility()) {
                        options.add(sa);
                    }
                }
            } else {
                for (final SpellAbility sa : c.getSpellAbilities()) {
                    if (sa.isActivatedAbility() && !options.contains(sa)) {
                        options.add(sa);
                    }
                }
                for (final SpellAbility sa : c.getManaAbilities()) {
                    if (!options.contains(sa)) {
                        options.add(sa);
                    }
                }
            }
            if (s.ability > options.size()) {
                miss = s.card + " has " + options.size() + " abilities of that kind";
                continue;
            }
            final SpellAbility sa = options.get(s.ability - 1);
            sa.setActivatingPlayer(player);
            if (sa.isLandAbility() ? player.canPlayLand(c, false, sa) : sa.canPlay()) {
                return sa;
            }
            miss = s.card + " is not playable then (" + getGame().getPhaseHandler().getPhase() + ", stack " + getGame().getStack().size() + ")";
        }
        return null; // a card that is not there yet (an effect from a spell still on the stack) is waited for
    }

    /** Forge names an effect after its source with the source's game id ("Channel (1)'s Effect"); scripts leave the id out. */
    private static boolean named(final Card c, final String name) {
        return c.getName().replaceAll(" \\(\\d+\\)", "").equalsIgnoreCase(name);
    }

    private static String names(final List<Card> cards) {
        final List<String> out = new ArrayList<>();
        for (final Card c : cards) {
            out.add(c.getName() + " [" + c.getZone().getZoneType() + "]");
        }
        return "seen: " + String.join(", ", out);
    }

    private void target(final SpellAbility sa, final LotusPuzzleScript.Step s) {
        if (s.targets.isEmpty()) {
            return;
        }
        SpellAbility t = sa;
        while (t != null && !t.usesTargeting()) {
            t = t.getSubAbility();
        }
        if (t == null) {
            fail("it takes no targets");
            return;
        }
        t.resetTargets();
        for (final String spec : s.targets) {
            final GameObject o = resolve(spec, sa);
            if (o == null) {
                fail("no target " + spec);
                return;
            }
            if (!t.canTarget(o)) {
                fail("cannot target " + spec);
                return;
            }
            t.getTargets().add(o);
        }
    }

    private GameObject resolve(final String spec, final SpellAbility self) {
        final String lower = spec.toLowerCase();
        if (lower.equals("opponent")) {
            return player.getWeakestOpponent();
        }
        if (lower.equals("me")) {
            return player;
        }
        if (lower.startsWith("spell ")) {
            final String name = spec.substring(6).trim();
            for (final SpellAbilityStackInstance si : getGame().getStack()) {
                if (si.getSpellAbility() != self && named(si.getSourceCard(), name)) {
                    return si.getSpellAbility();
                }
            }
            return null;
        }
        final List<Card> pool = new ArrayList<>();
        String name = spec;
        if (lower.startsWith("my ")) {
            name = spec.substring(3).trim();
            pool.addAll(player.getCardsIn(ZoneType.Battlefield));
        } else if (lower.startsWith("their ")) {
            name = spec.substring(6).trim();
            for (final Player o : player.getOpponents()) {
                pool.addAll(o.getCardsIn(ZoneType.Battlefield));
            }
        } else {
            pool.addAll(getGame().getCardsIn(ZoneType.Battlefield));
        }
        for (final Card c : pool) {
            if (named(c, name)) {
                return c;
            }
        }
        return null;
    }

    @Override
    public void declareAttackers(final Player attacker, final Combat combat) {
        final LotusPuzzleScript.Step s = current();
        if (s == null || s.kind != LotusPuzzleScript.Kind.ATTACK) {
            return; // nothing attacks unless scripted
        }
        final GameEntity defender = player.getWeakestOpponent();
        final List<Card> ready = new ArrayList<>(player.getCreaturesInPlay());
        for (final String name : s.names) {
            Card found = null;
            for (final Card c : ready) {
                if (named(c, name) && CombatUtil.canAttack(c, defender)) {
                    found = c;
                    break;
                }
            }
            if (found == null) {
                fail(name + " cannot attack");
                return;
            }
            ready.remove(found);
            combat.addAttacker(found, defender);
        }
        advance();
    }

    @Override
    public void declareBlockers(final Player defender, final Combat combat) {
        LotusPuzzleScript.Step s = current();
        while (s != null && s.kind == LotusPuzzleScript.Kind.BLOCK) {
            Card blocker = null;
            for (final Card c : player.getCreaturesInPlay()) {
                if (named(c, s.card) && !combat.isBlocking(c)) {
                    blocker = c;
                    break;
                }
            }
            Card attacker = null;
            for (final Card c : combat.getAttackers()) {
                if (named(c, s.names.get(0))) {
                    attacker = c;
                    break;
                }
            }
            if (blocker == null || attacker == null || !CombatUtil.canBlock(attacker, blocker, combat)) {
                fail("that block is not possible");
                return;
            }
            combat.addBlocker(attacker, blocker);
            advance();
            s = current();
        }
    }
}
