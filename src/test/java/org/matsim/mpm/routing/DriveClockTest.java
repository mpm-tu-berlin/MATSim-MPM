package org.matsim.mpm.routing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Lenkzeit: 45 min Pause nach 4,5 h, 11 h Ruhezeit nach 9 h Tageslenkzeit. */
public class DriveClockTest {

    private static final double H = 3600;

    @Test
    public void freshDayBreakThenRest() {
        var clock = new MpmEvNetworkRoutingModule.DriveClock(0, 0);
        assertEquals(4.5 * H, clock.remaining(), 1e-9);
        assertFalse(clock.restIsNext());

        clock.drive(4.5 * H);
        clock.stop("Timing");
        assertEquals(4.5 * H, clock.remaining(), 1e-9);
        assertTrue(clock.restIsNext(), "nach 4,5 + 4,5 h ist die Tageslenkzeit erreicht");

        clock.drive(4.5 * H);
        clock.stop("Rest");
        assertEquals(4.5 * H, clock.remaining(), 1e-9);
        assertFalse(clock.restIsNext());
    }

    @Test
    public void breakAtActivityKeepsDailyDrivingTime() {
        // 2 h gefahren, dann 1 h an einer Aktivität: Pause, aber die Tageslenkzeit läuft weiter
        var clock = new MpmEvNetworkRoutingModule.DriveClock(0, 0);
        clock.drive(2 * H);
        clock.stop("Timing");
        assertEquals(4.5 * H, clock.remaining(), 1e-9);
        assertFalse(clock.restIsNext());

        clock.drive(4.5 * H);
        clock.stop("Timing");
        assertEquals(2.5 * H, clock.remaining(), 1e-9, "nur noch 9 - 6,5 h bis zur Ruhezeit");
        assertTrue(clock.restIsNext());
    }

    @Test
    public void shortStopsDoNotInterrupt() {
        var clock = new MpmEvNetworkRoutingModule.DriveClock(0, 0);
        clock.drive(3 * H);   // Be- und Entladen ist keine Pause: kein stop()
        clock.drive(1 * H);
        assertEquals(0.5 * H, clock.remaining(), 1e-9);
        clock.drive(1 * H);
        assertEquals(0.0, clock.remaining(), 0.0);
    }
}
