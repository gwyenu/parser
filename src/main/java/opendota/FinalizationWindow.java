package opendota;

/**
 * Pure boundary rule shared by parser capture logic and its regression test.
 * A complete PlayerResource frame at Ancient destruction or the next second
 * is admissible; the newer in-window frame wins when both exist.
 *
 * <p>Provenance tags and GPM formula must stay aligned with backend
 * {@code FinalPlayerSnapshotContract} (same string values, same floor formula).</p>
 */
final class FinalizationWindow {

    static final String SNAPSHOT_TYPE = "final_player_snapshot";
    static final String SNAPSHOT_SOURCE = "PLAYER_RESOURCE_POST_GAME";
    static final String GOLD_SOURCE = "DATA_TEAM_TOTAL_EARNED_GOLD";
    static final String GPM_SOURCE = "TOTAL_EARNED_GOLD_DIVIDED_BY_ANCIENT_DESTRUCTION_TIME";

    private FinalizationWindow() {}

    static boolean isInside(Integer ancientTime, Integer observedTime) {
        return ancientTime != null && observedTime != null
            && observedTime >= ancientTime && observedTime <= ancientTime + 1;
    }

    static boolean shouldReplace(Integer currentCandidateTime, Integer observedTime) {
        // Equal game seconds are ordered by parser observation. A later tick
        // in the same second is the fresher PlayerResource state.
        return observedTime != null && (currentCandidateTime == null || observedTime >= currentCandidateTime);
    }

    /** Dota scoreboard convention: floor(total earned gold * 60 / game seconds). */
    static Integer goldPerMinute(Integer totalEarnedGold, Integer gameDurationSeconds) {
        if (totalEarnedGold == null || gameDurationSeconds == null || gameDurationSeconds <= 0) {
            return null;
        }
        return (int) (((long) totalEarnedGold * 60L) / gameDurationSeconds);
    }

    /** Build an item derived from the same absolute PlayerResource frame. */
    static Entry finalItem(
            int absoluteSnapshotTime, Integer slot, Integer heroId, Item item) {
        Entry result = new Entry(absoluteSnapshotTime);
        result.type = "final_item";
        result.slot = slot;
        result.hero_id = heroId;
        result.itemslot = item.slot;
        result.valuename = item.id;
        return result;
    }
}
