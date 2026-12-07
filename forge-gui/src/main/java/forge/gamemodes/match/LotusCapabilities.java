package forge.gamemodes.match;

/**
 * What this build's Lotus Ledger duel mode supports. The desktop agent runs
 * {@code java -cp <jar> forge.gamemodes.match.LotusCapabilities} before it claims a
 * match and refuses any match whose specification needs a feature missing here,
 * so the app never charges an entry for a match Forge cannot play as advertised.
 * Add a feature name here only when the launcher implements it.
 */
public final class LotusCapabilities {
    /** Bumped when the result JSON or the argument contract changes. */
    public static final int SPEC_VERSION = 4;

    static final String[] FEATURES = {
        "constructed",
        "best_of_three",
        "mana_burn",
        "ai_profile",
        "starting_life",
        "seat_life",
        "starting_hand",
        "vanguard",
        "puzzle",
        "match_log",
        "seat_hand",
        "seat_board",
    };

    private LotusCapabilities() {
    }

    public static String json() {
        final StringBuilder sb = new StringBuilder("{\"specVersion\":").append(SPEC_VERSION).append(",\"features\":[");
        for (int i = 0; i < FEATURES.length; i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append("\"").append(FEATURES[i]).append("\"");
        }
        return sb.append("]}").toString();
    }

    public static void main(final String[] args) {
        System.out.println(json());
    }
}
