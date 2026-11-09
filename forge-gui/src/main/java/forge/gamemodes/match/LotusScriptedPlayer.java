package forge.gamemodes.match;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;
import forge.game.player.PlayerController;

/** The lobby side of a scripted puzzle seat: every in-game player it creates is driven by {@link LotusScriptedController}. */
public final class LotusScriptedPlayer extends LobbyPlayerAi {
    private final LotusPuzzleScript script;
    private LotusScriptedController controller;

    public LotusScriptedPlayer(final String name, final LotusPuzzleScript script) {
        super(name, null);
        this.script = script;
    }

    /** The controller of the game in progress, or null before the game starts. */
    public LotusScriptedController controller() {
        return controller;
    }

    @Override
    public Player createIngamePlayer(final Game game, final int id) {
        final Player p = new Player(getName(), game, id);
        controller = new LotusScriptedController(game, p, this, script);
        p.setFirstController(controller);
        return p;
    }

    @Override
    public PlayerController createMindSlaveController(final Player master, final Player slave) {
        return new LotusScriptedController(slave.getGame(), slave, this, script);
    }
}
