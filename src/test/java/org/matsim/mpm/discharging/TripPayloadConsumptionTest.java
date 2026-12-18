package org.matsim.mpm.discharging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.network.Node;
import org.matsim.contrib.ev.discharging.DriveEnergyConsumption;
import org.matsim.contrib.ev.fleet.ElectricFleetUtils;
import org.matsim.contrib.ev.fleet.ElectricVehicle;
import org.matsim.core.network.NetworkUtils;
import org.matsim.vehicles.Vehicle;
import org.matsim.vehicles.VehicleType;
import org.matsim.vehicles.VehicleUtils;

/** Die Zuladung je Fahrt ändert Masse und c_r im Verbrauchsmodell; ohne Angabe gilt der Fahrzeugtyp. */
public class TripPayloadConsumptionTest {

    private static final CalibrationParams CALIB = CalibrationParams.defaults();
    private static final double MASS = 16_000.0;

    private final Network network = NetworkUtils.createNetwork();
    private final Link flat = link("flat", 0, 5_000, 0);      // lang genug, um vTarget zu erreichen
    private final Link uphill = link("up", 5_000, 1_000, 30);  // 3 %

    private Link link(String id, double x, double length, double deltaZ) {
        Node from = node(id + "_from", x, 100);
        Node to = node(id + "_to", x + length, 100 + deltaZ);
        return NetworkUtils.createAndAddLink(network, Id.createLinkId(id), from, to, length, 22.22, 2000, 1);
    }

    private Node node(String id, double x, double z) {
        return NetworkUtils.createAndAddNode(network, Id.createNodeId(id), new Coord(x, 0, z));
    }

    private static ElectricVehicle ev(double typePayload) {
        VehicleType type = VehicleUtils.createVehicleType(Id.create("bet", VehicleType.class));
        type.setMaximumVelocity(22.22);
        VehicleUtils.setHbefaTechnology(type.getEngineInformation(), ElectricFleetUtils.EV_ENGINE_HBEFA_TECHNOLOGY);
        VehicleUtils.setEnergyCapacity(type.getEngineInformation(), 600.0);
        var attrs = type.getEngineInformation().getAttributes();
        attrs.putAttribute("mass", MASS);
        attrs.putAttribute("payload", typePayload);
        attrs.putAttribute("maxMotorPowerW", 407_000.0);
        attrs.putAttribute("cdXA", 5.79);
        attrs.putAttribute("rollingC", 0.0048);
        Vehicle vehicle = VehicleUtils.createVehicle(Id.createVehicleId("1"), type);
        ElectricFleetUtils.setInitialSoc(vehicle, 0.5);
        ElectricFleetUtils.setChargerTypes(type.getEngineInformation(), java.util.List.of("default"));
        return ElectricFleetUtils.create(ElectricFleetUtils.createElectricVehicleSpecificationDefaultImpl(vehicle),
                v -> (link, travelTime, linkEnterTime) -> 0.0,
                v -> (beginTime, duration, linkId) -> 0.0,
                v -> charger -> 0.0);
    }

    private static DriveEnergyConsumption consumption(double typePayload,
                                                      MpmDischargingModule.PayloadSource tripPayload) {
        return MpmDischargingModule.createConsumption(CALIB, ev(typePayload), null, tripPayload,
                MpmDischargingModule.StopSource.NONE);
    }

    /** Energie [J] auf flat (0 bis 300 s) und direkt anschließend uphill (ab 300 s, ohne Halt) */
    private double[] drive(DriveEnergyConsumption consumption) {
        return new double[]{
                consumption.calcEnergyConsumption(flat, 300.0, 0.0),
                consumption.calcEnergyConsumption(uphill, 50.0, 300.0)};
    }

    @Test
    public void withoutTripPayloadVehicleTypeApplies() {
        double[] typeOnly = drive(consumption(19_300, t -> Double.NaN));
        double[] explicit = drive(consumption(0, t -> 19_300));
        assertEquals(typeOnly[0], explicit[0], 0.0);
        assertEquals(typeOnly[1], explicit[1], 0.0);
    }

    /** Wechsel zwischen zwei Links: der zweite Link rechnet exakt wie ein Fahrzeug, das von Anfang an so beladen war. */
    @Test
    public void payloadChangeMatchesVehicleLoadedThatWay() {
        double[] switched = drive(consumption(0, t -> t < 250 ? 2_600 : 19_300));
        double[] heavy = drive(consumption(19_300, t -> Double.NaN));
        double[] light = drive(consumption(2_600, t -> Double.NaN));

        assertEquals(light[0], switched[0], 0.0);
        // beide erreichen auf dem 5-km-Link vTarget, haben also denselben Zustand vor uphill
        assertEquals(heavy[1], switched[1], 0.0);
        assertTrue(heavy[1] > light[1] * 1.3, "Steigung mit 19,3 t kostet deutlich mehr als mit 2,6 t");
    }

    /** QSim-Variante ohne stopsAtEnd: der Halt kommt aus der StopSource (Tracker). */
    @Test
    public void qsimVariantTakesStopsFromStopSource() {
        StopAwareDriveEnergyConsumption qsim = MpmDischargingModule.createConsumption(CALIB, ev(19_300), null,
                t -> Double.NaN, exitTime -> exitTime == 1_001.0);
        StopAwareDriveEnergyConsumption explicit = MpmDischargingModule.createConsumption(CALIB, ev(19_300), null,
                t -> Double.NaN, MpmDischargingModule.StopSource.NONE);

        assertEquals(explicit.calcEnergyConsumption(flat, 1.0, 0.0, false), qsim.calcEnergyConsumption(flat, 1.0, 0.0), 0.0);
        assertEquals(explicit.calcEnergyConsumption(uphill, 1.0, 1_000.0, true),
                qsim.calcEnergyConsumption(uphill, 1.0, 1_000.0), 0.0);
    }

    /** setPayload ist gleichwertig zu einem neu gebauten Modell mit dieser Zuladung. */
    @Test
    public void setPayloadEqualsFreshModel() {
        double cr = 0.0048;
        MpmDynamicBetDriveEnergyConsumption changed = model(0, cr);
        MpmDynamicBetDriveEnergyConsumption fresh = model(19_300, cr);
        changed.calcEnergyConsumption(flat, 300.0, 0.0);
        fresh.calcEnergyConsumption(flat, 300.0, 0.0);

        changed.setPayload(19_300, cr);
        assertEquals(fresh.calcEnergyConsumption(uphill, 50.0, 300.0),
                changed.calcEnergyConsumption(uphill, 50.0, 300.0), 0.0);
    }

    private static MpmDynamicBetDriveEnergyConsumption model(double payload, double rollingC) {
        return new MpmDynamicBetDriveEnergyConsumption(MASS, payload, 0.8, rollingC, 3.4, 1.02,
                0.76, 407_000.0, 0.15, 407_000.0, 22.22, null, "1");
    }
}
