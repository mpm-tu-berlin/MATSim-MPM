package org.matsim.mpm;

import org.junit.jupiter.api.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.core.mobsim.qsim.qnetsimengine.QVehicleImpl;
import org.matsim.core.network.NetworkUtils;
import org.matsim.mpm.discharging.CalibrationParams;
import org.matsim.mpm.discharging.TripPayload;
import org.matsim.vehicles.Vehicle;
import org.matsim.vehicles.VehicleType;
import org.matsim.vehicles.VehicleUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Die QSim-Geschwindigkeit ist min(freespeed, maximumVelocity, Leistungsgrenze). */
public class PowerLimitedLinkSpeedCalculatorTest {

    private static double speed(double freespeed, double vehicleMax, double deltaZ) {
        return speed(freespeed, vehicleMax, deltaZ, null);
    }

    private static double speed(double freespeed, double vehicleMax, double deltaZ, Double speedFactor) {
        return speed(freespeed, vehicleMax, deltaZ, speedFactor, TripPayload.Lookup.NONE);
    }

    private static double speed(double freespeed, double vehicleMax, double deltaZ, Double speedFactor,
                                TripPayload.Lookup tripPayload) {
        Network network = NetworkUtils.createNetwork();
        var from = NetworkUtils.createAndAddNode(network, Id.createNodeId("a"), new Coord(0, 0, 100));
        var to = NetworkUtils.createAndAddNode(network, Id.createNodeId("b"), new Coord(1000, 0, 100 + deltaZ));
        Link link = NetworkUtils.createAndAddLink(network, Id.createLinkId("ab"), from, to, 1000, freespeed, 2000, 2);
        if (speedFactor != null) {
            link.getAttributes().putAttribute(LinkSpeedFactor.ATTRIBUTE, speedFactor);
        }

        VehicleType type = VehicleUtils.createVehicleType(Id.create("bet", VehicleType.class));
        type.setMaximumVelocity(vehicleMax);
        type.getEngineInformation().getAttributes().putAttribute("mass", 16_000.0);
        type.getEngineInformation().getAttributes().putAttribute("payload", 24_000.0);
        type.getEngineInformation().getAttributes().putAttribute("maxMotorPowerW", 407_000.0);
        Vehicle vehicle = VehicleUtils.createVehicle(Id.createVehicleId("1"), type);

        return new PowerLimitedLinkSpeedCalculator(CalibrationParams.defaults(), tripPayload)
                .getMaximumVelocity(new QVehicleImpl(vehicle), link, 0);
    }

    @Test
    public void tripPayloadReplacesVehicleTypePayload() {
        double typePayload = speed(33.33, 22.22, 60);  // 24 t aus dem VehicleType
        assertEquals(typePayload, speed(33.33, 22.22, 60, null, (id, t) -> Double.NaN), 0.0);
        assertEquals(typePayload, speed(33.33, 22.22, 60, null, (id, t) -> 24_000.0), 0.0);
        assertTrue(speed(33.33, 22.22, 60, null, (id, t) -> 0.0) > typePayload, "leer bergauf schneller");
    }

    @Test
    public void vehicleMaximumLimitsOnFlatAndDownhill() {
        assertEquals(22.22, speed(33.33, 22.22, 0), 1e-9);
        assertEquals(22.22, speed(33.33, 22.22, -30), 1e-9);
    }

    @Test
    public void freespeedLimitsBelowVehicleMaximum() {
        assertEquals(13.89, speed(13.89, 22.22, 0), 1e-9);
    }

    @Test
    public void speedFactorScalesDrivingSpeed() {
        assertEquals(22.22 * 0.9, speed(33.33, 22.22, 0, 0.9), 1e-9);
        assertEquals(speed(33.33, 22.22, 60) * 0.9, speed(33.33, 22.22, 60, 0.9), 1e-9);
    }

    @Test
    public void invalidSpeedFactorIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> speed(33.33, 22.22, 0, 0.0));
        assertThrows(IllegalArgumentException.class, () -> speed(33.33, 22.22, 0, 93.0));
    }

    @Test
    public void motorPowerLimitsUphill() {
        assertTrue(speed(33.33, 22.22, 60) < 22.22);
    }
}
