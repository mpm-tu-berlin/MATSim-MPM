package org.matsim.mpm.routing;

import org.junit.jupiter.api.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.population.Activity;
import org.matsim.core.population.PopulationUtils;

import static org.junit.jupiter.api.Assertions.*;

/** Aufenthalt an einer Aktivitaet: Pause, Ruhezeit oder andere Arbeit (otherWork, EU 561/2006). */
public class OtherWorkTest {

    private static final double H = 3600;

    private static MpmEvNetworkRoutingModule.DriveClock nach3hFahrt() {
        var clock = new MpmEvNetworkRoutingModule.DriveClock(0, 0);
        clock.drive(3 * H);
        return clock;
    }

    @Test
    public void ohneOtherWorkZaehlen45MinAlsPause() {
        var clock = nach3hFahrt();
        MpmEvNetworkRoutingModule.stayAtActivity(clock, 0.75 * H, false);
        assertEquals(4.5 * H, clock.remaining(), 1e-9, "Pause: wieder 4,5 h bis zur naechsten");
    }

    @Test
    public void kurzerAufenthaltUnterbrichtNicht() {
        var clock = nach3hFahrt();
        MpmEvNetworkRoutingModule.stayAtActivity(clock, 0.5 * H, false);
        assertEquals(1.5 * H, clock.remaining(), 1e-9);
    }

    @Test
    public void otherWorkIstNiePauseOderRuhezeit() {
        var clock = nach3hFahrt();
        MpmEvNetworkRoutingModule.stayAtActivity(clock, 0.75 * H, true);
        assertEquals(1.5 * H, clock.remaining(), 1e-9, "50 min Umschlag sind keine Pause");
        MpmEvNetworkRoutingModule.stayAtActivity(clock, 10 * H, true);
        assertEquals(1.5 * H, clock.remaining(), 1e-9, "auch lange andere Arbeit ist keine Ruhezeit");
    }

    @Test
    public void attributAlsBooleanOderText() {
        Activity a = PopulationUtils.createActivityFromCoord("umschlag", new Coord(0, 0));
        assertFalse(MpmEvNetworkRoutingModule.isOtherWork(a));
        a.getAttributes().putAttribute(MpmEvNetworkRoutingModule.OTHER_WORK_ATTR, true);
        assertTrue(MpmEvNetworkRoutingModule.isOtherWork(a));
        a.getAttributes().putAttribute(MpmEvNetworkRoutingModule.OTHER_WORK_ATTR, "true");
        assertTrue(MpmEvNetworkRoutingModule.isOtherWork(a));
        a.getAttributes().putAttribute(MpmEvNetworkRoutingModule.OTHER_WORK_ATTR, false);
        assertFalse(MpmEvNetworkRoutingModule.isOtherWork(a));
        assertFalse(MpmEvNetworkRoutingModule.isOtherWork(null));
    }
}
