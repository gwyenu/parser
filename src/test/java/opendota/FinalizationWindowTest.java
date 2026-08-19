package opendota;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FinalizationWindowTest {

    @Test
    void acceptsAncientSecondAndFollowingSecondOnly() {
        assertTrue(FinalizationWindow.isInside(100, 100));
        assertTrue(FinalizationWindow.isInside(100, 101));
        assertFalse(FinalizationWindow.isInside(100, 99));
        assertFalse(FinalizationWindow.isInside(100, 102));
    }

    @Test
    void prefersLaterCompleteFrameInsideWindow() {
        assertTrue(FinalizationWindow.shouldReplace(100, 101));
        assertTrue(FinalizationWindow.shouldReplace(100, 100));
        assertFalse(FinalizationWindow.shouldReplace(101, 100));
    }

    @Test
    void derivesScoreboardGpmFromTotalEarnedGoldAndAncientTime() {
        // Frozen against 8808244407: 25,882 / 2,901s = 535.3 -> 535.
        assertEquals(535, FinalizationWindow.goldPerMinute(25_882, 2_901));
        assertEquals(374, FinalizationWindow.goldPerMinute(18_107, 2_901));
    }

    @Test
    void finalItemKeepsAbsoluteFrameTimeUntilOutputConvertsItOnce() {
        Item item = new Item();
        item.id = "item_black_king_bar";
        item.slot = 2;

        Entry result = FinalizationWindow.finalItem(3_850, 1, 59, item);

        assertEquals(3_850, result.time);
        assertEquals("final_item", result.type);
        assertEquals(1, result.slot);
        assertEquals(59, result.hero_id);
        assertEquals(2, result.itemslot);
        assertEquals("item_black_king_bar", result.valuename);
    }
}
