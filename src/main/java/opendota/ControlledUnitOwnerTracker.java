package opendota;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Bounded replay-observation fallback for controlled-unit ownership.
 *
 * <p>This does not infer ownership from a unit, item, or ability name. It only
 * accepts recent SpectatorPlayerUnitOrders observations whose physical unit
 * raw is compatible with the combat-log actor. Conflicting controllers stay
 * unknown.</p>
 */
final class ControlledUnitOwnerTracker {
    static final String RECENT_UNIQUE_UNIT_CONTROLLER =
        "RECENT_UNIQUE_UNIT_CONTROLLER";

    record Observation(
        int tick,
        int ownerSlot,
        int entityIndex,
        String physicalEntityRaw) {}

    record Resolution(
        int ownerSlot,
        Integer entityIndex,
        String physicalEntityRaw,
        String resolution) {}

    private final ArrayDeque<Observation> observations = new ArrayDeque<>();

    void observe(int tick, int ownerSlot, int entityIndex, String physicalEntityRaw) {
        if (ownerSlot < 0 || physicalEntityRaw == null || physicalEntityRaw.isBlank()) {
            return;
        }
        observations.addLast(new Observation(
            tick, ownerSlot, entityIndex, physicalEntityRaw));
    }

    Resolution resolve(int combatTick, int maxTickGap, String combatActorRaw) {
        int oldestAcceptedTick = combatTick - Math.max(1, maxTickGap);
        while (!observations.isEmpty()
                && observations.peekFirst().tick() < oldestAcceptedTick) {
            observations.removeFirst();
        }
        if (combatActorRaw == null || combatActorRaw.isBlank()) return null;

        List<Observation> candidates = observations.stream()
            .filter(observation -> observation.tick() <= combatTick)
            .filter(observation -> actorNamesCompatible(
                combatActorRaw, observation.physicalEntityRaw()))
            .toList();
        if (candidates.isEmpty()) return null;
        long distinctOwners = candidates.stream()
            .map(Observation::ownerSlot)
            .distinct()
            .count();
        if (distinctOwners != 1) return null;

        int ownerSlot = candidates.getFirst().ownerSlot();
        Integer entityIndex = candidates.stream()
            .map(Observation::entityIndex)
            .distinct()
            .count() == 1
                ? candidates.getFirst().entityIndex() : null;
        Observation nearest = candidates.stream()
            .max(Comparator.comparingInt(Observation::tick))
            .orElseThrow();
        return new Resolution(
            ownerSlot,
            entityIndex,
            nearest.physicalEntityRaw(),
            RECENT_UNIQUE_UNIT_CONTROLLER);
    }

    static boolean shouldResolveFallback(boolean exactOrderObserved) {
        return !exactOrderObserved;
    }

    static boolean actorNamesCompatible(String combatActorRaw, String observedUnitRaw) {
        if (Objects.equals(combatActorRaw, observedUnitRaw)) return true;
        if (combatActorRaw == null || observedUnitRaw == null
                || !combatActorRaw.startsWith(observedUnitRaw)
                || combatActorRaw.length() == observedUnitRaw.length()) {
            return false;
        }
        for (int i = observedUnitRaw.length(); i < combatActorRaw.length(); i++) {
            if (!Character.isDigit(combatActorRaw.charAt(i))) return false;
        }
        return true;
    }
}
