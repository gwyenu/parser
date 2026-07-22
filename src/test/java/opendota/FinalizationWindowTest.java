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
}
