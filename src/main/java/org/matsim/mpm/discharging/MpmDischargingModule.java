/*
 * *********************************************************************** *
 * project: org.matsim.*
 * *********************************************************************** *
 *                                                                         *
 * copyright       : (C) 2019 by the members listed in the COPYING,        *
 *                   LICENSE and WARRANTY file.                            *
 * email           : info at matsim dot org                                *
 *                                                                         *
 * *********************************************************************** *
 *                                                                         *
 *   This program is free software; you can redistribute it and/or modify  *
 *   it under the terms of the GNU General Public License as published by  *
 *   the Free Software Foundation; either version 2 of the License, or     *
 *   (at your option) any later version.                                   *
 *   See also COPYING, LICENSE and WARRANTY file                           *
 *                                                                         *
 * *********************************************************************** *
 */

package org.matsim.mpm.discharging;

import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.contrib.ev.EvModule;
import org.matsim.contrib.ev.discharging.*;
import org.matsim.contrib.ev.fleet.ElectricVehicle;
import org.matsim.contrib.ev.temperature.TemperatureService;
import org.matsim.core.controler.AbstractModule;
import org.matsim.core.mobsim.qsim.AbstractQSimModule;
import org.matsim.mpm.LinkSpeedFactor;
import org.matsim.mpm.PowerLimitedLinkSpeedCalculator;
import org.matsim.vehicles.Vehicle;

import com.google.inject.Provider;
import com.google.inject.Singleton;

import java.nio.file.Path;

/**
 * @author Michal Maciejewski (michalm)
 */
public final class MpmDischargingModule extends AbstractModule {

    /**
     * Verbrauchsmodell fuer die Schaetzung im EV-Router: physikalisch identisch zur QSim, aber ohne
     * Debug-CSV (C1), mit der Zuladung der geplanten Fahrt statt der aus der QSim und mit Halten,
     * die der Router selbst angibt (letzter Link jeder Teilfahrt).
     */
    @FunctionalInterface
    public interface RoutingConsumptionFactory {
        /** @param payloadKg Zuladung der Fahrt [kg]; NaN = Zuladung des Fahrzeugtyps */
        StopAwareDriveEnergyConsumption create(ElectricVehicle ev, double payloadKg);
    }

    @Override
    public void install() {
        // Kalibrierungsparameter einmalig laden (aus Datei oder Standardwerte)
        CalibrationParams calib = CalibrationParams.loadOrDefault();
        System.out.println("[MpmDischargingModule] " + calib);
        bind(CalibrationParams.class).toInstance(calib); // auch fuer das Fahrtempo im EV-Router

        // Debug-CSV-Pfad im Output-Verzeichnis (wird lazy geoeffnet, da
        // OutputDirectoryHierarchy das Verzeichnis beim Start loescht/neu anlegt)
        String outputDir = getConfig().controller().getOutputDirectory();
        // Benchmark-Schalter: -Dmpm.resistanceDebugCsv=off unterdrueckt die
        // Debug-CSV (Wall-Clock-Messung; bei Flottenlaeufen dominiert sonst IO)
        Path debugCsvPath = "off".equals(System.getProperty("mpm.resistanceDebugCsv"))
                ? null : Path.of(outputDir).resolve("resistance_debug.csv");

        // Zuladung je Fahrt (Aktivitaets-Attribut "payload", siehe TripPayload) und Halte:
        // der Tracker liefert beides der QSim; der Router liest die Zuladung aus den
        // Trip-Attributen und kennt die Halte aus der eigenen Planung.
        bind(TripTracker.class).in(Singleton.class);
        addEventHandlerBinding().to(TripTracker.class);
        Provider<TripTracker> tripTrackerProvider = binder().getProvider(TripTracker.class);

        // QSim-Factory schreibt die Debug-CSV. Die Routing-Factory (injiziert in
        // MpmEvNetworkRoutingProvider) ist physikalisch identisch, aber OHNE CSV
        // -> Router-Schaetzrows kontaminieren die Debug-Datei nicht mehr mit
        // identischer vehicleId (C1).
        // Benchmark-Schalter: -Dmpm.energyModel=constant bindet das einfache
        // Konstantverbrauchsmodell als Wall-Clock-Referenz (Discussion-Kap.)
        if ("constant".equals(System.getProperty("mpm.energyModel"))) {
            bind(DriveEnergyConsumption.Factory.class).toInstance(ev -> new BetDriveEnergyConsumption());
            bind(RoutingConsumptionFactory.class).toInstance((ev, payloadKg) ->
                    StopAwareDriveEnergyConsumption.ignoringStops(new BetDriveEnergyConsumption()));
        } else {
            bind(DriveEnergyConsumption.Factory.class).toInstance(ev -> {
                TripTracker trips = tripTrackerProvider.get();
                return createConsumption(calib, ev, debugCsvPath,
                        time -> trips.payloadAt(ev.getId(), time),
                        time -> trips.leavesTrafficAt(ev.getId(), time));
            });
            bind(RoutingConsumptionFactory.class).toInstance((ev, payloadKg) ->
                    createConsumption(calib, ev, null, time -> payloadKg, StopSource.NONE));
        }

        bind(TemperatureService.class).toInstance(linkId -> 15);// XXX fixed temperature 15 oC
        // Nebenverbrauch: kalibrierte Konstantleistung P_aux [W] fuer alle Fahrzeuge der Gruppe.
        // Entspricht dem VECTO-Modell: E_aux = P_aux * t (direkt von der Batterie).
        //
        // WICHTIG: Wir verwenden die *physikalische* Linkdurchfahrtzeit
        //   tPhysical = L / min(freespeed, vehicleMaxSpeed)
        // statt der von der QSim gemeldeten duration. Letztere ist auf
        // Vielfache von qsim.timeStepSize aufgerundet (1m-Link bei 23 m/s,
        // timestep=0.04s: 0.043s -> 0.08s, ~86 % Aux-Ueberschaetzung) und
        // wuerde den Aux-Anteil resolutions- und timestep-abhaengig machen.
        // Konsistent zu MpmDynamicBetDriveEnergyConsumption, das ebenfalls
        // tPhysical aus Linklaenge und Geschwindigkeit ableitet.
        //
        // Lambda-Signatur ist (beginTime, duration, linkId) -> Joule.
        // Network wird via Guice-Provider injiziert, damit der Link aus der
        // linkId rekonstruierbar ist.
        Provider<Network> networkProvider = binder().getProvider(Network.class);
        bind(AuxEnergyConsumption.Factory.class).toInstance(ev -> {
            final Network network = networkProvider.get();
            final double vehicleMaxSpeedMs =
                    ev.getVehicleSpecification().getMatsimVehicle().getType().getMaximumVelocity();
            return (beginTime, duration, linkId) -> {
                Link link = network.getLinks().get(linkId);
                if (link == null) {
                    // Fallback: ohne Linkinfo nehmen wir die QSim-duration.
                    return calib.auxPowerW * duration;
                }
                double v = Math.min(link.getFreespeed(), vehicleMaxSpeedMs);
                if (v <= 0.0) v = 1e-3; // numerische Absicherung
                // Nebenverbraucher laufen auch im Stau weiter -> Zeitfaktor des Links anwenden
                double tPhysical = link.getLength() / (v * LinkSpeedFactor.of(link));
                return calib.auxPowerW * tPhysical; // Joule
            };
        });

        installQSimModule(new AbstractQSimModule() {
            @Override
            protected void configureQSim() {
                // Leistungsbegrenzte Hoechstgeschwindigkeit pro Link:
                // v = min(freespeed, v_power_limited). MUSS in der QSim per
                // Multibinder registriert werden — das fruehere Controler-Binding
                // (bind(LinkSpeedCalculator.class)) kam dort nie an (C2).
                this.addLinkSpeedCalculator().toInstance(new PowerLimitedLinkSpeedCalculator(calib,
                        getConfig().qsim().getTimeStepSize(),
                        (vehicleId, time) -> tripTrackerProvider.get().payloadAt(vehicleId, time)));

                // Statt DriveDischargingHandler der Contrib: ohne deren Wettlauf bei sofortiger Weiterfahrt
                this.bind(MpmDriveDischargingHandler.class).in(Singleton.class);
                addMobsimScopeEventHandlerBinding().to(MpmDriveDischargingHandler.class);
                this.addQSimComponentBinding(EvModule.EV_COMPONENT).to(MpmDriveDischargingHandler.class);
                // event handlers are not qsim components

                this.bind(IdleDischargingHandler.class).in(Singleton.class);
                addMobsimScopeEventHandlerBinding().to(IdleDischargingHandler.class);
                this.addQSimComponentBinding(EvModule.EV_COMPONENT).to(IdleDischargingHandler.class);

                //by default, no vehicle will be AUX-discharged when not moving
                this.bind(IdleDischargingHandler.VehicleProvider.class).toInstance(event -> null);
            }
        });
    }

    /** Zuladung [kg] zum Zeitpunkt des Linkeintritts; NaN = Zuladung des Fahrzeugtyps. */
    @FunctionalInterface
    interface PayloadSource {
        double payloadAt(double linkEnterTime);
    }

    /** true, wenn das Fahrzeug zum Zeitpunkt linkExitTime am Linkende anhaelt. */
    @FunctionalInterface
    interface StopSource {
        StopSource NONE = linkExitTime -> false;

        boolean stopsAt(double linkExitTime);
    }

    /**
     * Baut das Verbrauchsmodell eines Fahrzeugs. debugCsvPath null = keine Debug-CSV und kein
     * Vehicle-Logging (Routing-Variante); sonst identische Physik. Die Zuladung kommt je Link
     * aus tripPayload, ohne Angabe gilt die des Fahrzeugtyps. Halte am Linkende kommen bei der
     * Variante ohne stopsAtEnd-Argument (QSim) aus stopSource.
     */
    static StopAwareDriveEnergyConsumption createConsumption(CalibrationParams calib, ElectricVehicle ev,
            Path debugCsvPath, PayloadSource tripPayload, StopSource stopSource) {
        // Fahrzeugspezifische Parameter aus Vehicle-Type-Attributen lesen
        Vehicle vehicle = ev.getVehicleSpecification().getMatsimVehicle();
        var attrs = vehicle.getType().getEngineInformation().getAttributes();

        double mass = attrOrDefault(attrs, "mass", 12_000.0);
        double payload = attrOrDefault(attrs, "payload", 0.0);
        // cdXA/rollingC: kalibrierter Wert hat Vorrang, sonst Fahrzeugwert aus vehicles.xml.
        double cdXA = Double.isFinite(calib.cdXA)
                ? calib.cdXA : attrOrDefault(attrs, "cdXA", 5.5);  // Cd*A [m^2]
        double rollingC = Double.isFinite(calib.rollingC)
                ? calib.rollingC : attrOrDefault(attrs, "rollingC", 0.01);
        double maxMotorPowerW = attrOrDefault(attrs, "maxMotorPowerW", 400_000.0);

        // Lastabhaengiger Rollwiderstand (VECTO-Form, Default beta=1.0 = wie bisher);
        // aendert sich nur mit der Zuladung -> Neuberechnung nur beim Be-/Entladen.
        double rollingCEff = MpmDynamicBetDriveEnergyConsumption.effectiveRollingC(
                rollingC, mass + payload, calib.rollingRefMassKg, calib.rollingLoadExponent);
        logRollingSummaryOnce(calib, rollingC, mass, payload);

        // CdxA (m^2) -> aerodynamischer Kraftbeiwert: F_aero = fa * v^2
        // fa = 0.5 * rho * CdxA; rho aus CalibrationParams (Default 1.225 = 15 C,
        // 1013 hPa; VECTO-Deklarationsbedingung waere 1.188 bei +20 C, 100 kPa).
        // Bewusst NICHT modelliert (in kalibriertem cdXA absorbiert): VECTOs
        // Seitenwind-Korrektur (3 m/s in 4 m Hoehe, gleichverteilt) und die
        // Temperaturabhaengigkeit des RRC (ISO-Deklaration bei 25 C).
        double aeroFa = 0.5 * calib.airDensity * cdXA;

        // Max. Rekuperationsleistung: fahrzeugspezifische RatedPower * kalibrierter Anteil
        double maxRecupPowerW = calib.maxRecupPowerFraction * maxMotorPowerW;

        // Fahrzeug-Hoechstgeschwindigkeit aus VehicleType (identisch zu QSim-Limit)
        double vehicleMaxSpeedMs = vehicle.getType().getMaximumVelocity();
        if (debugCsvPath != null) {
            System.out.printf("[MpmDischargingModule] vehicleId=%s  vehicleTypeId=%s  maximumVelocity=%.4f m/s (%.2f km/h)%n",
                    ev.getId(), vehicle.getType().getId(), vehicleMaxSpeedMs, vehicleMaxSpeedMs * 3.6);
        }

        MpmDynamicBetDriveEnergyConsumption base = new MpmDynamicBetDriveEnergyConsumption(
                mass, payload, calib.tractionEfficiency, rollingCEff, aeroFa,
                calib.inertiaC,
                calib.recupEfficiency, maxRecupPowerW, 0.15,
                maxMotorPowerW,
                vehicleMaxSpeedMs,
                debugCsvPath, ev.getId().toString()
        );
        final double typePayload = payload;
        return new StopAwareDriveEnergyConsumption() {
            private double currentPayload = typePayload;

            /** QSim: ob das Fahrzeug am Linkende anhaelt, liefert stopSource. */
            @Override
            public double calcEnergyConsumption(Link link, double travelTime, double linkEnterTime) {
                return calcEnergyConsumption(link, travelTime, linkEnterTime,
                        stopSource.stopsAt(linkEnterTime + travelTime));
            }

            @Override
            public double calcEnergyConsumption(Link link, double travelTime, double linkEnterTime,
                                                boolean stopsAtEnd) {
                // Zuladung der aktuellen Fahrt (Be-/Entladen zwischen Fahrten)
                double tripPayloadKg = tripPayload.payloadAt(linkEnterTime);
                double newPayload = Double.isNaN(tripPayloadKg) ? typePayload : tripPayloadKg;
                if (newPayload != currentPayload) {
                    base.setPayload(newPayload, MpmDynamicBetDriveEnergyConsumption.effectiveRollingC(
                            rollingC, mass + newPayload, calib.rollingRefMassKg, calib.rollingLoadExponent));
                    currentPayload = newPayload;
                }

                double energyJ = base.calcEnergyConsumption(link, travelTime, linkEnterTime, stopsAtEnd);
                // Rekuperation auf freien Batterie-Headroom klemmen: eine volle
                // Batterie kann bergab nichts aufnehmen (Rest in die Reibbremse).
                // Ohne Klemme wirft der EV-Contrib "Charge outside allowed range",
                // sobald ein voll geladenes Fahrzeug rekuperiert.
                if (energyJ < 0) {
                    double headroomJ = ev.getBattery().getCapacity() - ev.getBattery().getCharge();
                    if (-energyJ > headroomJ) {
                        energyJ = -Math.max(headroomJ, 0.0);
                    }
                }
                return energyJ;
            }
        };
    }

    /** Einmalige Plausibilitaets-Zeile: effektives c_r leer/halb/voll (erste Fahrzeugklasse). */
    private static final java.util.concurrent.atomic.AtomicBoolean ROLLING_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void logRollingSummaryOnce(CalibrationParams calib, double rollingC,
                                              double mass, double payload) {
        if (calib.rollingLoadExponent == 1.0 || !ROLLING_LOGGED.compareAndSet(false, true)) return;
        double leer = MpmDynamicBetDriveEnergyConsumption.effectiveRollingC(
                rollingC, mass, calib.rollingRefMassKg, calib.rollingLoadExponent);
        double halb = MpmDynamicBetDriveEnergyConsumption.effectiveRollingC(
                rollingC, mass + 0.5 * payload, calib.rollingRefMassKg, calib.rollingLoadExponent);
        double voll = MpmDynamicBetDriveEnergyConsumption.effectiveRollingC(
                rollingC, mass + payload, calib.rollingRefMassKg, calib.rollingLoadExponent);
        System.out.printf(
                "[MpmDischargingModule] c_r lastabhaengig (beta=%.2f, mRef=%.0f kg, c_r_ref=%.5f): "
                        + "leer %.0f kg -> %.5f | halb %.0f kg -> %.5f | voll %.0f kg -> %.5f%n",
                calib.rollingLoadExponent, calib.rollingRefMassKg, rollingC,
                mass, leer, mass + 0.5 * payload, halb, mass + payload, voll);
    }

    /** Liest ein Double-Attribut oder gibt den Standardwert zurueck. */
    private static double attrOrDefault(org.matsim.utils.objectattributes.attributable.Attributes attrs,
                                        String name, double defaultValue) {
        Object val = attrs.getAttribute(name);
        if (val instanceof Number) return ((Number) val).doubleValue();
        return defaultValue;
    }

}
