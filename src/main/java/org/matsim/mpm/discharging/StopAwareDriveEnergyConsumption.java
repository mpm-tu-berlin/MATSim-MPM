package org.matsim.mpm.discharging;

import org.matsim.api.core.v01.network.Link;
import org.matsim.contrib.ev.discharging.DriveEnergyConsumption;

/**
 * Verbrauch je Link mit der Angabe, ob das Fahrzeug am Ende des Links anhält (Aktivität,
 * Lade- oder Ruhestopp). Der Router gibt das für den letzten Link jeder Teilfahrt an; in der
 * QSim ermittelt es das Verbrauchsmodell selbst, siehe {@link TripTracker}.
 */
public interface StopAwareDriveEnergyConsumption extends DriveEnergyConsumption {

    /** @return Batterieenergie [J]; negativ = Rekuperation */
    double calcEnergyConsumption(Link link, double travelTime, double linkEnterTime, boolean stopsAtEnd);

    /** Für Modelle ohne Halt-Logik (z. B. Konstantverbrauch): stopsAtEnd wird ignoriert. */
    static StopAwareDriveEnergyConsumption ignoringStops(DriveEnergyConsumption consumption) {
        return new StopAwareDriveEnergyConsumption() {
            @Override
            public double calcEnergyConsumption(Link link, double travelTime, double linkEnterTime, boolean stopsAtEnd) {
                return consumption.calcEnergyConsumption(link, travelTime, linkEnterTime);
            }

            @Override
            public double calcEnergyConsumption(Link link, double travelTime, double linkEnterTime) {
                return consumption.calcEnergyConsumption(link, travelTime, linkEnterTime);
            }
        };
    }
}
