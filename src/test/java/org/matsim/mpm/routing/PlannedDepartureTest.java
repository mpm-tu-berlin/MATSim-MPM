package org.matsim.mpm.routing;

import org.junit.jupiter.api.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.population.Activity;
import org.matsim.core.population.PopulationUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Geplante Abfahrt an der Startaktivitaet einer Fahrt, wie die QSim (tryEndTimeThenDuration). */
public class PlannedDepartureTest {

    private static final double H = 3600;

    private static Activity act() {
        return PopulationUtils.createActivityFromCoord("a", new Coord(0, 0));
    }

    @Test
    public void endTimeWaitsUntilEndTimeOrLeavesAtOnceWhenLate() {
        Activity a = act();
        a.setEndTime(10 * H);
        assertEquals(10 * H, MpmEvNetworkRoutingModule.plannedDeparture(a, 10 * H, 8 * H), 0.0, "frueh: Endzeit");
        assertEquals(12 * H, MpmEvNetworkRoutingModule.plannedDeparture(a, 10 * H, 12 * H), 0.0, "spaet: sofort");
    }

    @Test
    public void durationOnlyCountsFromPlannedArrival() {
        // Umschlag mit max_dur 15 min: Der PlanRouter liefert eine Abfahrt ohne die eingefuegte
        // Ruhezeit (hier 5 h); die Aktivitaet dauert trotzdem 15 min ab der geplanten Ankunft
        Activity a = act();
        a.setMaximumDuration(0.25 * H);
        assertEquals(16.25 * H, MpmEvNetworkRoutingModule.plannedDeparture(a, 5 * H, 16 * H), 1e-9);
    }

    @Test
    public void endTimeWinsOverDuration() {
        Activity a = act();
        a.setEndTime(10 * H);
        a.setMaximumDuration(0.25 * H);
        assertEquals(10 * H, MpmEvNetworkRoutingModule.plannedDeparture(a, 10 * H, 8 * H), 0.0);
    }

    @Test
    public void withoutOriginLikeEndTime() {
        assertEquals(9 * H, MpmEvNetworkRoutingModule.plannedDeparture(null, 7 * H, 9 * H), 0.0);
    }
}
