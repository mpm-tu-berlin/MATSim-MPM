package org.matsim.mpm.discharging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.network.NetworkUtils;

/** Anfahren aus dem Stand nach einem Halt und Bremsen auf 0 vor einem Halt. */
public class StopAndGoConsumptionTest {

    private static final double MASS = 16_000.0;
    private static final double PAYLOAD = 19_300.0;
    private static final double INERTIA_C = 1.02;
    private static final double TRACTION_EFF = 0.8;
    private static final double RECUP_EFF = 0.76;
    private static final double V_MAX = 22.22;

    private final Network network = NetworkUtils.createNetwork();
    private final Link warmup = link("warmup", 0, 5_000);   // lang genug, um V_MAX zu erreichen
    private final Link next = link("next", 5_000, 500);

    private Link link(String id, double x, double length) {
        Node from = NetworkUtils.createAndAddNode(network, Id.createNodeId(id + "_from"), new Coord(x, 0, 100));
        Node to = NetworkUtils.createAndAddNode(network, Id.createNodeId(id + "_to"), new Coord(x + length, 0, 100));
        return NetworkUtils.createAndAddLink(network, Id.createLinkId(id), from, to, length, V_MAX, 2000, 1);
    }

    private static MpmDynamicBetDriveEnergyConsumption model() {
        return new MpmDynamicBetDriveEnergyConsumption(MASS, PAYLOAD, TRACTION_EFF, 0.0048, 3.4, INERTIA_C,
                RECUP_EFF, 407_000.0, 0.15, 407_000.0, V_MAX, null, "1");
    }

    @Test
    public void continuousLinksKeepSpeed() {
        MpmDynamicBetDriveEnergyConsumption continuous = model();
        continuous.calcEnergyConsumption(warmup, 300, 0);
        double atSpeed = continuous.calcEnergyConsumption(next, 30, 300);

        // aus dem Stand kostet derselbe Link mehr (Beschleunigung)
        double fromStandstill = model().calcEnergyConsumption(next, 30, 0);
        assertTrue(fromStandstill > atSpeed);
    }

    @Test
    public void gapMeansStartFromStandstill() {
        MpmDynamicBetDriveEnergyConsumption afterStop = model();
        afterStop.calcEnergyConsumption(warmup, 300, 0);
        // Linkende bei 300 s, nächster Link erst bei 900 s: das Fahrzeug stand
        double restart = afterStop.calcEnergyConsumption(next, 30, 900);

        assertEquals(model().calcEnergyConsumption(next, 30, 0), restart, 0.0);
    }

    @Test
    public void stopAtEndBrakesToZeroAndRecuperates() {
        MpmDynamicBetDriveEnergyConsumption cruising = model();
        cruising.calcEnergyConsumption(warmup, 300, 0);
        double cruise = cruising.calcEnergyConsumption(next, 30, 300, false);

        MpmDynamicBetDriveEnergyConsumption stopping = model();
        stopping.calcEnergyConsumption(warmup, 300, 0);
        double braking = stopping.calcEnergyConsumption(next, 30, 300, true);

        // Auf 500 m eben überwiegt die zurückgewonnene kinetische Energie den Fahrwiderstand
        double kineticJ = 0.5 * (MASS * INERTIA_C + PAYLOAD) * V_MAX * V_MAX;
        assertTrue(braking < 0, "Bremsen auf 0 rekuperiert netto");
        assertTrue(cruise - braking > 0.5 * RECUP_EFF * kineticJ, "Gutschrift in der Größenordnung eta_r * KE");
        assertTrue(cruise - braking < kineticJ, "nie mehr als die kinetische Energie");

        // nach dem Halt startet der nächste Link aus dem Stand, auch ohne zeitliche Lücke
        double afterStop = stopping.calcEnergyConsumption(next, 30, 330);
        assertEquals(model().calcEnergyConsumption(next, 30, 0), afterStop, 0.0);
    }

    @Test
    public void trackerKnowsWhenVehicleLeavesTraffic() {
        var population = org.matsim.core.population.PopulationUtils.createPopulation(
                org.matsim.core.config.ConfigUtils.createConfig());
        TripTracker tracker = new TripTracker(population);
        var vehicle = Id.createVehicleId("1");
        tracker.handleEvent(new org.matsim.api.core.v01.events.VehicleLeavesTrafficEvent(
                1_200.0, Id.createPersonId("1"), Id.createLinkId("next"), vehicle, "car", 1.0));

        assertTrue(tracker.leavesTrafficAt(vehicle, 1_200.0));
        assertTrue(tracker.leavesTrafficAt(vehicle, (1_200.0 - 37.3) + 37.3), "Rundung aus enter + tt");
        assertTrue(!tracker.leavesTrafficAt(vehicle, 1_199.0));
        assertTrue(!tracker.leavesTrafficAt(Id.createVehicleId("2"), 1_200.0));
        tracker.reset(1);
        assertTrue(!tracker.leavesTrafficAt(vehicle, 1_200.0));
    }
}
