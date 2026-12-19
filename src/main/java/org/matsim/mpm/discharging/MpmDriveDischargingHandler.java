package org.matsim.mpm.discharging;

import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.events.Event;
import org.matsim.api.core.v01.events.HasLinkId;
import org.matsim.api.core.v01.events.HasVehicleId;
import org.matsim.api.core.v01.events.LinkLeaveEvent;
import org.matsim.api.core.v01.events.VehicleEntersTrafficEvent;
import org.matsim.api.core.v01.events.VehicleLeavesTrafficEvent;
import org.matsim.api.core.v01.events.handler.LinkLeaveEventHandler;
import org.matsim.api.core.v01.events.handler.VehicleEntersTrafficEventHandler;
import org.matsim.api.core.v01.events.handler.VehicleLeavesTrafficEventHandler;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.contrib.ev.discharging.DrivingEnergyConsumptionEvent;
import org.matsim.contrib.ev.discharging.MissingEnergyEvent;
import org.matsim.contrib.ev.fleet.ElectricFleet;
import org.matsim.contrib.ev.fleet.ElectricVehicle;
import org.matsim.core.api.experimental.events.EventsManager;
import org.matsim.core.events.MobsimScopeEventHandler;
import org.matsim.core.mobsim.qsim.InternalInterface;
import org.matsim.core.mobsim.qsim.QSim;
import org.matsim.core.mobsim.qsim.interfaces.MobsimEngine;
import org.matsim.vehicles.Vehicle;

import com.google.inject.Inject;

/**
 * Fahrverbrauch in der QSim, wie {@code org.matsim.contrib.ev.discharging.DriveDischargingHandler}
 * (EV-Contrib 2024.0), aber ohne dessen Wettlauf bei sofortiger Weiterfahrt.
 *
 * Die Contrib puffert LinkLeave- und VehicleLeavesTraffic-Events und verbucht sie erst im
 * naechsten Zeitschritt im Hauptthread. Faehrt ein Fahrzeug in der Sekunde nach seiner Ankunft
 * wieder los (Aktivitaet, deren Endzeit schon vorbei ist), kann das VehicleEntersTraffic-Event
 * der neuen Fahrt vor der gepufferten Ankunft verarbeitet werden. Die Contrib entfernt dann beim
 * Verbuchen der Ankunft die neue Fahrt; deren Verbrauch fehlt komplett, je nach Thread-Timing.
 *
 * Hier merkt sich jedes gepufferte Event die Fahrt, zu der es gehoert. Eine Ankunft entfernt nur
 * ihre eigene Fahrt. Sonst unveraendert: erster Link einer Fahrt ohne Fahrverbrauch, Verbuchung
 * im Zeitschritt nach dem Event.
 */
public final class MpmDriveDischargingHandler
        implements LinkLeaveEventHandler, VehicleEntersTrafficEventHandler, VehicleLeavesTrafficEventHandler,
        MobsimScopeEventHandler, MobsimEngine {

    private static final class EvDrive {
        private final Id<Vehicle> vehicleId;
        private final ElectricVehicle ev;
        private double movedOverNodeTime = Double.NaN;

        private EvDrive(Id<Vehicle> vehicleId, ElectricVehicle ev) {
            this.vehicleId = vehicleId;
            this.ev = ev;
        }

        private boolean isOnFirstLink() {
            return Double.isNaN(movedOverNodeTime);
        }
    }

    /** Gepuffertes Event mit der Fahrt, zu der es beim Eintreffen gehoerte. */
    private record Pending<E>(E event, EvDrive drive) {
    }

    private final Network network;
    private final EventsManager eventsManager;
    private final Map<Id<Vehicle>, ? extends ElectricVehicle> eVehicles;
    private final Map<Id<Vehicle>, EvDrive> evDrives;
    private final Queue<Pending<LinkLeaveEvent>> linkLeaveEvents = new ConcurrentLinkedQueue<>();
    private final Queue<Pending<VehicleLeavesTrafficEvent>> trafficLeaveEvents = new ConcurrentLinkedQueue<>();
    private final QSim qsim;

    @Inject
    MpmDriveDischargingHandler(QSim qsim, ElectricFleet data, Network network, EventsManager eventsManager) {
        this.qsim = qsim;
        this.network = network;
        this.eventsManager = eventsManager;
        eVehicles = data.getElectricVehicles();
        evDrives = new ConcurrentHashMap<>(eVehicles.size() / 10);
    }

    @Override
    public void handleEvent(VehicleEntersTrafficEvent event) {
        ElectricVehicle ev = eVehicles.get(event.getVehicleId());
        if (ev != null) {// handle only our EVs
            evDrives.put(event.getVehicleId(), new EvDrive(event.getVehicleId(), ev));
        }
    }

    @Override
    public void handleEvent(LinkLeaveEvent event) {
        EvDrive drive = evDrives.get(event.getVehicleId());
        if (drive != null) {// handle only our EVs
            linkLeaveEvents.add(new Pending<>(event, drive));
        }
    }

    @Override
    public void handleEvent(VehicleLeavesTrafficEvent event) {
        EvDrive drive = evDrives.get(event.getVehicleId());
        if (drive != null) {// handle only our EVs
            trafficLeaveEvents.add(new Pending<>(event, drive));
        }
    }

    @Override
    public void onPrepareSim() {
    }

    @Override
    public void afterSim() {
        // process remaining events
        doSimStep(this.qsim.getSimTimer().getTimeOfDay());
    }

    @Override
    public void setInternalInterface(InternalInterface internalInterface) {
    }

    @Override
    public void doSimStep(double time) {
        handleQueuedEvents(linkLeaveEvents, time, false);
        handleQueuedEvents(trafficLeaveEvents, time, true);
    }

    private <E extends Event & HasVehicleId & HasLinkId> void handleQueuedEvents(Queue<Pending<E>> queue, double time,
                                                                                  boolean leftTraffic) {
        // Im Hauptthread verbuchen, damit die Batterie nur von einem Thread geaendert wird.
        while (!queue.isEmpty()) {
            Pending<E> pending = queue.peek();
            E event = pending.event();
            if (event.getTime() == time) {
                // Nur Events aus vorigen Zeitschritten, damit das Ergebnis deterministisch ist.
                break;
            }
            EvDrive drive = pending.drive();
            discharge(drive, event.getLinkId(), event.getTime(), time);
            if (leftTraffic) {
                evDrives.remove(drive.vehicleId, drive); // nur die eigene Fahrt, nicht eine schon neue
            } else {
                drive.movedOverNodeTime = event.getTime();
            }
            queue.remove();
        }
    }

    private void discharge(EvDrive drive, Id<Link> linkId, double eventTime, double now) {
        if (drive.isOnFirstLink()) {
            return; // skip the first link
        }
        Link link = network.getLinks().get(linkId);
        double tt = eventTime - drive.movedOverNodeTime;
        ElectricVehicle ev = drive.ev;
        double energy = ev.getDriveEnergyConsumption().calcEnergyConsumption(link, tt, eventTime - tt)
                + ev.getAuxEnergyConsumption().calcEnergyConsumption(eventTime - tt, tt, linkId);
        //Energy consumption may be negative on links with negative slope
        ev.getBattery().dischargeEnergy(energy,
                missingEnergy -> eventsManager.processEvent(new MissingEnergyEvent(now, ev.getId(), link.getId(), missingEnergy)));
        eventsManager.processEvent(new DrivingEnergyConsumptionEvent(now, drive.vehicleId, linkId, energy,
                ev.getBattery().getCharge()));
    }
}
