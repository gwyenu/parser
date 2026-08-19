package opendota;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ControlledUnitOwnerTrackerTest {
    @Test
    void exactOrderIdentityAlwaysWinsOverFallback() {
        assertEquals(false,
            ControlledUnitOwnerTracker.shouldResolveFallback(true));
        assertEquals(true,
            ControlledUnitOwnerTracker.shouldResolveFallback(false));
    }

    @Test
    void uniqueRecentControllerCanOwnPhysicalUnitWithoutAbilityMatch() {
        var tracker = new ControlledUnitOwnerTracker();
        tracker.observe(100, 5, 296, "npc_dota_lone_druid_bear");
        tracker.observe(110, 5, 296, "npc_dota_lone_druid_bear");

        var resolved = tracker.resolve(
            120, 30, "npc_dota_lone_druid_bear1");

        assertEquals(5, resolved.ownerSlot());
        assertEquals(296, resolved.entityIndex());
        assertEquals(
            ControlledUnitOwnerTracker.RECENT_UNIQUE_UNIT_CONTROLLER,
            resolved.resolution());
    }

    @Test
    void conflictingControllersRemainUnknown() {
        var tracker = new ControlledUnitOwnerTracker();
        tracker.observe(100, 2, 296, "npc_dota_controlled_unit");
        tracker.observe(110, 5, 296, "npc_dota_controlled_unit");

        assertNull(tracker.resolve(120, 30, "npc_dota_controlled_unit"));
    }

    @Test
    void expiredObservationRemainsUnknown() {
        var tracker = new ControlledUnitOwnerTracker();
        tracker.observe(10, 5, 296, "npc_dota_controlled_unit");

        assertNull(tracker.resolve(100, 30, "npc_dota_controlled_unit"));
    }
}
