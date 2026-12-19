package org.matsim.mpm.discharging;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.events.LinkLeaveEvent;
import org.matsim.api.core.v01.events.VehicleEntersTrafficEvent;
import org.matsim.api.core.v01.events.VehicleLeavesTrafficEvent;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.network.Node;
import org.matsim.api.core.v01.population.Person;
import org.matsim.contrib.ev.discharging.DrivingEnergyConsumptionEvent;
import org.matsim.contrib.ev.discharging.DrivingEnergyConsumptionEventHandler;
import org.matsim.contrib.ev.fleet.ElectricFleetUtils;
import org.matsim.contrib.ev.fleet.ElectricVehicle;
import org.matsim.core.api.experimental.events.EventsManager;
import org.matsim.core.events.EventsUtils;
import org.matsim.core.network.NetworkUtils;
import org.matsim.vehicles.Vehicle;
import org.matsim.vehicles.VehicleType;
import org.matsim.vehicles.VehicleUtils;

import com.google.common.collect.ImmutableMap;

/**
 * Faehrt ein Fahrzeug in der Sekunde nach der Ankunft wieder los, darf die gepufferte Ankunft die
 * neue Fahrt nicht beenden (Wettlauf im DriveDischargingHandler der EV-Contrib).
 */
public class MpmDriveDischargingHandlerTest {

    private static final Id<Vehicle> VEHICLE = Id.createVehicleId("lkw");
    private static final Id<Person> DRIVER = Id.createPersonId("lkw");

    private final Network network = NetworkUtils.createNetwork();
    private final Link a = link("a", 0);
    private final Link b = link("b", 1_000);
    private final Link c = link("c", 2_000);

    private Link link(String id, double x) {
        Node from = NetworkUtils.createAndAddNode(network, Id.createNodeId(id + "_from"), new Coord(x, 0));
        Node to = NetworkUtils.createAndAddNode(network, Id.createNodeId(id + "_to"), new Coord(x + 1_000, 0));
        return NetworkUtils.createAndAddLink(network, Id.createLinkId(id), from, to, 1_000, 20, 2000, 1);
    }

    private static ElectricVehicle ev() {
        VehicleType type = VehicleUtils.createVehicleType(Id.create("bet", VehicleType.class));
        VehicleUtils.setHbefaTechnology(type.getEngineInformation(), ElectricFleetUtils.EV_ENGINE_HBEFA_TECHNOLOGY);
        VehicleUtils.setEnergyCapacity(type.getEngineInformation(), 600.0);
        ElectricFleetUtils.setChargerTypes(type.getEngineInformation(), List.of("default"));
        Vehicle vehicle = VehicleUtils.createVehicle(VEHICLE, type);
        ElectricFleetUtils.setInitialSoc(vehicle, 1.0);
        return ElectricFleetUtils.create(ElectricFleetUtils.createElectricVehicleSpecificationDefaultImpl(vehicle),
                v -> (link, travelTime, linkEnterTime) -> 1_000.0, // 1 kJ je Link
                v -> (beginTime, duration, linkId) -> 0.0,
                v -> charger -> 0.0);
    }

    @Test
    public void immediateRedepartureKeepsNewDrive() {
        ElectricVehicle ev = ev();
        EventsManager events = EventsUtils.createEventsManager();
        List<DrivingEnergyConsumptionEvent> booked = new ArrayList<>();
        events.addHandler((DrivingEnergyConsumptionEventHandler) booked::add);
        events.initProcessing();
        MpmDriveDischargingHandler handler = new MpmDriveDischargingHandler(null,
                () -> ImmutableMap.of(VEHICLE, ev), network, events);

        // Fahrt 1: a (erster Link, ohne Verbrauch) -> b, Ankunft auf b um 100 s
        handler.handleEvent(new VehicleEntersTrafficEvent(0, DRIVER, a.getId(), VEHICLE, "car", 1.0));
        handler.handleEvent(new LinkLeaveEvent(50, VEHICLE, a.getId()));
        handler.handleEvent(new VehicleLeavesTrafficEvent(100, DRIVER, b.getId(), VEHICLE, "car", 1.0));
        // Fahrt 2 startet um 101 s; ihr EntersTraffic kommt vor der Verbuchung der Ankunft an
        handler.handleEvent(new VehicleEntersTrafficEvent(101, DRIVER, b.getId(), VEHICLE, "car", 1.0));
        handler.doSimStep(101);
        handler.handleEvent(new LinkLeaveEvent(150, VEHICLE, b.getId()));
        handler.handleEvent(new VehicleLeavesTrafficEvent(250, DRIVER, c.getId(), VEHICLE, "car", 1.0));
        handler.doSimStep(251);

        // Fahrt 1: Link b; Fahrt 2: Link c (b ist ihr erster Link)
        assertEquals(List.of(b.getId(), c.getId()), booked.stream().map(DrivingEnergyConsumptionEvent::getLinkId).toList());
        assertEquals(ev.getBattery().getCapacity() - 2_000.0, ev.getBattery().getCharge(), 1e-6);
    }
}
