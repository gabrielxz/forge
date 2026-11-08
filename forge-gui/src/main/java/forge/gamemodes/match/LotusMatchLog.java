package forge.gamemodes.match;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import com.google.common.eventbus.Subscribe;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventPlayerDamaged;
import forge.game.event.GameEventPlayerLivesChanged;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;

/**
 * One game's record for Lotus Ledger challenge conditions: per seat, what was cast,
 * activated and triggered, what attacked and what dealt damage (by card name), life
 * gained and lost with the highest and lowest totals, and at the end the final life,
 * poison, library size and battlefield. Subscribed to the game's event bus when the
 * first turn starts, so mulligans come from the outcome's statistics instead.
 */
final class LotusMatchLog {
    static final class Seat {
        int startingLife;
        int finalLife;
        int maxLife;
        int minLife;
        int lifeGained;
        int lifeLost;
        int poison;
        int library;
        int hand;
        int mulligans;
        int landsPlayed;
        int tokensCreated;
        int landAttacks;
        int artifactAttacks;
        int tokenAttacks;
        final Map<String, Integer> cast = new TreeMap<>();
        final Map<String, Integer> activated = new TreeMap<>();
        final Map<String, Integer> triggered = new TreeMap<>();
        final Map<String, Integer> attacked = new TreeMap<>();
        final Map<String, Integer> combatDamage = new TreeMap<>();
        final Map<String, Integer> otherDamage = new TreeMap<>();
        final Map<String, Integer> died = new TreeMap<>();
        final Map<String, Integer> battlefield = new TreeMap<>();
    }

    private final Game game;
    private final Map<Integer, String> seatOfPlayer = new HashMap<>();
    final Map<String, Seat> seats = new TreeMap<>();
    /** The card that last dealt damage to each seat, and whose it was. */
    private final Map<String, String[]> lastDamage = new HashMap<>();

    private LotusMatchLog(final Game game) {
        this.game = game;
    }

    /** Starts a log for the game that is about to take its first turn. */
    static LotusMatchLog begin(final Game game, final RegisteredPlayer human, final RegisteredPlayer ai) {
        final LotusMatchLog log = new LotusMatchLog(game);
        for (final Player p : game.getRegisteredPlayers()) {
            final String seat = p.getRegisteredPlayer() == human ? "human" : p.getRegisteredPlayer() == ai ? "ai" : "other";
            log.seatOfPlayer.put(p.getView().getId(), seat);
            final Seat s = log.seats.computeIfAbsent(seat, k -> new Seat());
            s.startingLife = p.getStartingLife();
            s.maxLife = p.getLife();
            s.minLife = p.getLife();
        }
        game.subscribeToEvents(log);
        return log;
    }

    private Seat seat(final PlayerView p) {
        if (p == null) {
            return null;
        }
        final String seat = seatOfPlayer.get(p.getId());
        return seat == null ? null : seats.get(seat);
    }

    private String seatName(final PlayerView p) {
        return p == null ? null : seatOfPlayer.get(p.getId());
    }

    private static String name(final CardView c) {
        if (c == null) {
            return null;
        }
        final String n = c.getName();
        return n == null || n.isEmpty() ? "(face down)" : n;
    }

    private static void add(final Map<String, Integer> m, final String key, final int n) {
        if (key != null) {
            m.merge(key, n, Integer::sum);
        }
    }

    @Subscribe
    public void receive(final GameEvent ev) {
        try {
            record(ev);
        } catch (final RuntimeException ex) {
            // The log never interrupts a game; a gap in it fails only the conditions that need it.
            ex.printStackTrace();
        }
    }

    private void record(final GameEvent ev) {
        if (ev instanceof GameEventSpellAbilityCast e) {
            final StackItemView si = e.si();
            final SpellAbilityView sa = e.sa();
            final Seat s = si == null ? null : seat(si.getActivatingPlayer());
            if (s == null || sa == null) {
                return;
            }
            final String n = name(sa.getHostCard());
            add(si.isTrigger() ? s.triggered : sa.isSpell() ? s.cast : s.activated, n, 1);
        } else if (ev instanceof GameEventAttackersDeclared e) {
            final Seat s = seat(e.player());
            if (s == null) {
                return;
            }
            for (final CardView c : e.attackersMap().values()) {
                add(s.attacked, name(c), 1);
                if (c.getCurrentState().isLand()) {
                    s.landAttacks++;
                }
                if (c.getCurrentState().isArtifact()) {
                    s.artifactAttacks++;
                }
                if (c.isToken()) {
                    s.tokenAttacks++;
                }
            }
        } else if (ev instanceof GameEventPlayerDamaged e) {
            if (e.source() == null) {
                return;
            }
            final Seat s = seat(e.source().getController());
            if (s != null) {
                add(e.combat() ? s.combatDamage : s.otherDamage, name(e.source()), e.amount());
            }
            final String target = seatName(e.target());
            if (target != null && e.amount() > 0) {
                lastDamage.put(target, new String[] { seatName(e.source().getController()), name(e.source()) });
            }
        } else if (ev instanceof GameEventPlayerLivesChanged e) {
            final Seat s = seat(e.player());
            if (s == null) {
                return;
            }
            final int delta = e.newLives() - e.oldLives();
            if (delta > 0) {
                s.lifeGained += delta;
            } else {
                s.lifeLost -= delta;
            }
            s.maxLife = Math.max(s.maxLife, e.newLives());
            s.minLife = Math.min(s.minLife, e.newLives());
        } else if (ev instanceof GameEventLandPlayed e) {
            final Seat s = seat(e.player());
            if (s != null) {
                s.landsPlayed++;
            }
        } else if (ev instanceof GameEventCardChangeZone e) {
            final CardView c = e.card();
            if (c == null || e.to() == null) {
                return;
            }
            if (e.to().zoneType() == ZoneType.Battlefield && c.isToken() && (e.from() == null || e.from().zoneType() != ZoneType.Battlefield)) {
                final Seat s = seat(e.to().player());
                if (s != null) {
                    s.tokensCreated++;
                }
            }
            if (e.from() != null && e.from().zoneType() == ZoneType.Battlefield && e.to().zoneType() == ZoneType.Graveyard && c.getCurrentState().isCreature()) {
                final Seat s = seat(e.from().player());
                if (s != null) {
                    add(s.died, name(c), 1);
                }
            }
        }
    }

    /** Takes the end-of-game state. Called once the game is over, before the result is written. */
    void finish() {
        // Every registered player: getPlayers() drops the seat that lost.
        for (final Player p : game.getRegisteredPlayers()) {
            final Seat s = seat(p.getView());
            if (s == null) {
                continue;
            }
            s.finalLife = p.getLife();
            s.maxLife = Math.max(s.maxLife, s.finalLife);
            s.minLife = Math.min(s.minLife, s.finalLife);
            s.poison = p.getPoisonCounters();
            s.library = p.getCardsIn(ZoneType.Library).size();
            s.hand = p.getCardsIn(ZoneType.Hand).size();
            for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                add(s.battlefield, name(c.getView()), 1);
            }
        }
    }

    void setMulligans(final String seat, final int n) {
        final Seat s = seats.get(seat);
        if (s != null) {
            s.mulligans = n;
        }
    }

    /** The card that dealt the last damage to `loser`, and the seat it belonged to. */
    String[] finalBlow(final String loser) {
        return lastDamage.get(loser);
    }
}
