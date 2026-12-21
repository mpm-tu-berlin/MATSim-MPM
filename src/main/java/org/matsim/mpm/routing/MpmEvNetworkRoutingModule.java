/* *********************************************************************** *
 * project: org.matsim.*
 *                                                                         *
 * *********************************************************************** *
 *                                                                         *
 * copyright       : (C) 2015 by the members listed in the COPYING,        *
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
 * *********************************************************************** */
package org.matsim.mpm.routing;

import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.population.Activity;
import org.matsim.api.core.v01.population.Leg;
import org.matsim.api.core.v01.population.Person;
import org.matsim.api.core.v01.population.Plan;
import org.matsim.api.core.v01.population.PlanElement;
import org.matsim.contrib.common.util.StraightLineKnnFinder;
import org.matsim.contrib.ev.EvConfigGroup;
import org.matsim.contrib.ev.charging.ChargingPower;
import org.matsim.contrib.ev.charging.VehicleChargingHandler;
import org.matsim.contrib.ev.discharging.AuxEnergyConsumption;
import org.matsim.contrib.ev.fleet.ElectricFleetSpecification;
import org.matsim.contrib.ev.fleet.ElectricFleetUtils;
import org.matsim.contrib.ev.fleet.ElectricVehicle;
import org.matsim.contrib.ev.fleet.ElectricVehicleSpecification;
import org.matsim.contrib.ev.infrastructure.ChargerSpecification;
import org.matsim.contrib.ev.infrastructure.ChargingInfrastructureSpecification;
import org.matsim.contrib.ev.infrastructure.ImmutableChargerSpecification;
import org.matsim.core.gbl.Gbl;
import org.matsim.core.gbl.MatsimRandom;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.population.PopulationUtils;
import org.matsim.core.population.routes.NetworkRoute;
import org.matsim.core.population.routes.RouteUtils;
import org.matsim.core.router.DefaultRoutingRequest;
import org.matsim.core.router.LinkWrapperFacility;
import org.matsim.core.router.RoutingModule;
import org.matsim.core.router.RoutingRequest;
import org.matsim.core.router.util.LeastCostPathCalculator;
import org.matsim.core.router.util.TravelTime;
import org.matsim.mpm.PowerLimitedLinkSpeedCalculator;
import org.matsim.mpm.discharging.MpmDischargingModule.RoutingConsumptionFactory;
import org.matsim.mpm.discharging.StopAwareDriveEnergyConsumption;
import org.matsim.mpm.discharging.TripPayload;
import org.matsim.facilities.Facility;
import org.matsim.utils.objectattributes.attributable.Attributes;
import org.matsim.vehicles.Vehicle;

import java.util.*;
import java.util.Comparator;
import java.util.stream.Collectors;

import org.matsim.mpm.stats.ChargerWaitingTimeTracker;
import org.matsim.mpm.stats.RouteDetourTracker;

import static org.matsim.api.core.v01.TransportMode.car;

/**
 * This network Routing module adds stages for re-charging into the Route.
 * This wraps a "computer science" {@link LeastCostPathCalculator}, which routes from a node to another node, into something that
 * routes from a {@link Facility} to another {@link Facility}, as we need in MATSim.
 *
 * <p>Timing-first design: mandatory regulatory stops (4.5 h driving → 45-min break; 9 h daily driving →
 * 11-h rest, see {@link DriveClock}) are inserted wherever the driving clock, carried over from the
 * previous trip of the plan, runs out. Energy stops are supplemental and only inserted when SoC would
 * drop below MIN_SOC within a segment.
 *
 * @author jfbischoff
 */

final class MpmEvNetworkRoutingModule implements RoutingModule {

    private final String mode;

    private final Network network;
    private final RoutingModule delegate;
    private final ElectricFleetSpecification electricFleet;
    private final ChargingInfrastructureSpecification chargingInfrastructureSpecification;
    private final Random random = MatsimRandom.getLocalInstance();
    private final TravelTime travelTime;
    private final RoutingConsumptionFactory routingConsumptionFactory;
    private final AuxEnergyConsumption.Factory auxConsumptionFactory;
    private final ChargingPower.Factory chargingPowerFactory;
    private final String stageActivityModePrefix;
    private final String vehicleSuffix;
    private final EvConfigGroup evConfigGroup;
    private final ChargerWaitingTimeTracker waitingTimeTracker;
    private final RouteDetourTracker routeDetourTracker;
    private final Set<Id<Link>> restAreaLinks;
    /** false = mpmRouting.charging: keine Energiestopps, Pausen nie an einer Ladesaeule. */
    private final boolean chargingEnabled;
    /** Fahrtempo wie in der QSim, fuer Fahrzeiten, Lenkzeit und Verbrauchsschaetzung. */
    private final PowerLimitedLinkSpeedCalculator speedCalculator;
    private static final double MIN_SOC = 0.2; // Minimum State of Charge
    private static final double MAX_DRIVE_TIME_WITHOUT_BREAK = 4.5 * 60 * 60; // Maximum driving time without a break in seconds
    private static final double MAX_OVERALL_DRIVE_TIME_PER_DAY = 9 * 60 * 60; // Tageslenkzeit (EU 561/2006, ohne die zweimal je Woche erlaubten 10 h)
    private static final double BREAK_DURATION = 45 * 60; // in seconds
    private static final double REST_DURATION = 11 * 60 * 60; // in seconds
    /** Mindestaufenthalt an einer Aktivitaet, der als taegliche Ruhezeit zaehlt (verkuerzte Ruhezeit, EU 561/2006). */
    private static final double MIN_DAILY_REST_AT_ACTIVITY = 9 * 60 * 60; // in seconds
    /** Endet die Tageslenkzeit hoechstens so viel Lenkzeit nach der faelligen Pause, gleich Ruhezeit statt Pause. */
    static final double REST_INSTEAD_OF_BREAK_WINDOW = 0.5 * 60 * 60; // in seconds
    private static final double CHARGING_OVERHEAD = 5 * 60; // seconds for plug/unplug/payment
    /** Planning-only charger used in {@code computeStops()} to approximate SoC after a timing break,
     *  limited by the vehicle's charging power like a real charger (see {@link #chargingPower}).
     *  The selected charger's power is used in {@code calcRoute()}. */
    private static final double PLANNING_CHARGER_POWER = 720_000; // W
    private static final ChargerSpecification PLANNING_CHARGER = ImmutableChargerSpecification.newBuilder()
            .id(Id.create("planning", org.matsim.contrib.ev.infrastructure.Charger.class))
            .linkId(Id.createLinkId("planning"))
            .chargerType("DC_fast")
            .plugPower(PLANNING_CHARGER_POWER)
            .plugCount(1)
            .build();
    /** Leg-Attribut am letzten Leg jeder Fahrt: geplanter SoC [0..1] bei Ankunft. Die naechste
     *  Fahrt desselben Plans startet die Planung mit diesem Ladestand statt mit initialSoc. */
    public static final String PLANNED_ARRIVAL_SOC_ATTR = "plannedArrivalSoc";
    /** Leg-Attribute am letzten Leg jeder Fahrt fuer die Lenkzeit ueber Fahrten hinweg:
     *  geplante Ankunftszeit [s], Lenkzeit seit der letzten Pause und seit der letzten
     *  Ruhezeit (Tageslenkzeit) bei Ankunft [s]. */
    public static final String PLANNED_ARRIVAL_TIME_ATTR = "plannedArrivalTime";
    public static final String DRIVING_TIME_SINCE_BREAK_ATTR = "drivingTimeSinceBreak";
    public static final String DRIVING_TIME_TODAY_ATTR = "drivingTimeToday";
    /** Aktivitaets-Attribut (Boolean): der Aufenthalt ist andere Arbeit nach EU 561/2006, z. B.
     *  Be- und Entladen, und zaehlt nie als Pause oder Ruhezeit, auch ab 45 min nicht. */
    public static final String OTHER_WORK_ATTR = "otherWork";

    /**
     * Lenkzeit eines Fahrers (vereinfacht nach EU 561/2006): Lenkzeit seit der letzten Pause
     * (hoechstens {@value #MAX_DRIVE_TIME_WITHOUT_BREAK} s, dann 45 min Pause) und seit der letzten
     * Ruhezeit (hoechstens {@value #MAX_OVERALL_DRIVE_TIME_PER_DAY} s, dann 11 h Ruhezeit).
     * Faellig ist der Stopp, dessen Grenze zuerst erreicht wird.
     */
    static final class DriveClock {
        double sinceBreak;
        double today;

        DriveClock(double sinceBreak, double today) {
            this.sinceBreak = sinceBreak;
            this.today = today;
        }

        DriveClock copy() {
            return new DriveClock(sinceBreak, today);
        }

        /** Lenkzeit [s] bis zum naechsten Pflichtstopp. */
        double remaining() {
            return Math.max(0.0, Math.min(MAX_DRIVE_TIME_WITHOUT_BREAK - sinceBreak,
                    MAX_OVERALL_DRIVE_TIME_PER_DAY - today));
        }

        /**
         * true: der naechste Pflichtstopp ist eine Ruhezeit. Das gilt, wenn die Tageslenkzeit zuerst endet,
         * aber auch, wenn sie hoechstens {@link #REST_INSTEAD_OF_BREAK_WINDOW} nach der faelligen Pause endet:
         * Dann nimmt der Fahrer an der Stelle der Pause gleich die Ruhezeit (sie zaehlt auch als Pause) statt
         * 45 min Pause und kurz danach 11 h Ruhezeit. Die Ruhezeit kommt so bis zu 30 min Lenkzeit frueher;
         * weil das Fenster kuerzer ist als die Pause, kommt der Lkw dadurch nie spaeter an.
         */
        boolean restIsNext() {
            return MAX_OVERALL_DRIVE_TIME_PER_DAY - today
                    <= MAX_DRIVE_TIME_WITHOUT_BREAK - sinceBreak + REST_INSTEAD_OF_BREAK_WINDOW;
        }

        void drive(double seconds) {
            sinceBreak += seconds;
            today += seconds;
        }

        /** Pflichtstopp nach dem Grund "Timing" (Pause) oder "Rest" (Ruhezeit). */
        void stop(String reason) {
            sinceBreak = 0.0;
            if ("Rest".equals(reason)) today = 0.0;
        }

        @Override
        public String toString() {
            return String.format("DriveClock[sinceBreak=%.0fs, today=%.0fs]", sinceBreak, today);
        }
    }
    private static final String TRIP_MARKER_ATTR = "mpmTripMarker";
    private static final java.util.concurrent.atomic.AtomicLong TRIP_MARKER_COUNTER = new java.util.concurrent.atomic.AtomicLong();
    private static final double CHARGER_SEARCH_BUFFER = 10 * 60; // in seconds, additional time buffer to consider for charger search to not exceed 4,5h driving limit
    private static final double REST_AREA_GRACE = 15 * 60; // in seconds, grace period past 4.5h limit to still accept a rest area (Rastplatz)
    private static final double CHARGER_SELECTION_MAX_DETOUR = 10_000.0; // 10 km in meters — max allowed detour for charger candidate selection
    /** Zeitfenster um die faellige Pause/Ruhezeit, in dem ein Lader dafuer in Frage kommt (bei 4,5 h: 4 h bis 5 h). */
    private static final double CHARGER_WINDOW_BEFORE = 0.5 * 3600; // don't stop too early in segment
    private static final double CHARGER_WINDOW_AFTER = 0.5 * 3600;  // max grace beyond the limit
    /** Nur noch Rückfallwert für Personen ohne E-Fahrzeug; BETs nutzen maximumVelocity ihres VehicleType. */
    static final double DEFAULT_MAX_VEHICLE_SPEED = 18.056; // in m/s (65 km/h)
    private static final double MAX_FAST_SOC = 0.9; // Schnellladen nur bis 90% SoC
    /** Safety buffer added to energy-stop charging to absorb extra consumption caused by the
     *  off-route charger detour. Max detour = 10 km × 4320 J/m ≈ 43 MJ → 50 MJ gives margin. */
    private static final double ENERGY_STOP_BUFFER_J = 50_000_000; // J ≈ 14 kWh
    /** Attribute key used to persist activity duration across XML round-trips (workaround for
     *  MATSim core bug: PopulationReaderMatsimV6 loses maxDuration on stage activities). */
    static final String DURATION_ATTR = "mpm_duration";

    /**
     * Result of the stop-computation pass — the maps used by sub-leg routing plus energy data.
     *
     * <p>Energy fields (for dynamic charging time of energy stops):
     * <ul>
     *   <li>{@code totalTripConsumption}: sum of all link energy consumptions on the route.</li>
     *   <li>{@code cumulativeConsumptionToStop[i]}: cumulative energy from trip start up to stop i.</li>
     * </ul>
     * For an energy stop at index i, the minimum charging time is computed from these values
     * plus {@code ev.getInitialCharge()} in {@code calcRoute()}.
     */
    private static final class StopPlan {
        final List<Link> stopLocations;
        final Map<Link, Link> stopLocationToSearchLink;
        final Map<Link, String> stopReasons;
        final Map<Link, Link> stopLocationToRestAreaLink; // timingLink → rest area link on route (null = none found)
        final double totalTripConsumption;
        final double[] cumulativeConsumptionToStop; // length == stopLocations.size()

        StopPlan(List<Link> stopLocations, Map<Link, Link> stopLocationToSearchLink,
                 Map<Link, String> stopReasons, Map<Link, Link> stopLocationToRestAreaLink,
                 double totalTripConsumption, double[] cumulativeConsumptionToStop) {
            this.stopLocations = stopLocations;
            this.stopLocationToSearchLink = stopLocationToSearchLink;
            this.stopReasons = stopReasons;
            this.stopLocationToRestAreaLink = stopLocationToRestAreaLink;
            this.totalTripConsumption = totalTripConsumption;
            this.cumulativeConsumptionToStop = cumulativeConsumptionToStop;
        }

        boolean isEmpty() {
            return stopLocations.isEmpty();
        }
    }

    MpmEvNetworkRoutingModule(final String mode, final Network network, RoutingModule delegate,
                              ElectricFleetSpecification electricFleet,
                              ChargingInfrastructureSpecification chargingInfrastructureSpecification, TravelTime travelTime,
                              RoutingConsumptionFactory routingConsumptionFactory, AuxEnergyConsumption.Factory auxConsumptionFactory,
                              ChargingPower.Factory chargingPowerFactory, EvConfigGroup evConfigGroup, ChargerWaitingTimeTracker waitingTimeTracker,
                              List<RestAreaSpecification> restAreas,
                              RouteDetourTracker routeDetourTracker, boolean chargingEnabled,
                              PowerLimitedLinkSpeedCalculator speedCalculator) {
        this.travelTime = travelTime;
        Gbl.assertNotNull(network);
        this.delegate = delegate;
        this.network = network;
        this.mode = mode;
        this.electricFleet = electricFleet;
        this.chargingInfrastructureSpecification = chargingInfrastructureSpecification;
        this.routingConsumptionFactory = routingConsumptionFactory;
        this.auxConsumptionFactory = auxConsumptionFactory;
        this.chargingPowerFactory = chargingPowerFactory;
        stageActivityModePrefix = mode + VehicleChargingHandler.CHARGING_IDENTIFIER;
        this.evConfigGroup = evConfigGroup;
        this.waitingTimeTracker = waitingTimeTracker;
        this.routeDetourTracker = routeDetourTracker;
        this.chargingEnabled = chargingEnabled;
        this.speedCalculator = speedCalculator;
        this.restAreaLinks = restAreas.stream()
                .map(RestAreaSpecification::linkId)
                .collect(Collectors.toSet());
        this.vehicleSuffix = mode.equals(car) ? "" : "_" + mode;
    }

    @Override
    public List<? extends PlanElement> calcRoute(RoutingRequest request) {
        final Facility fromFacility = request.getFromFacility();
        final Facility toFacility = request.getToFacility();
        final double departureTime = request.getDepartureTime();
        final Person person = request.getPerson();

        List<? extends PlanElement> basicRoute = delegate.calcRoute(request);
        Id<Vehicle> evId = Id.create(person.getId() + vehicleSuffix, Vehicle.class);
        if (!electricFleet.getVehicleSpecifications().containsKey(evId)) {
            return basicRoute;
        } else {
            Leg basicLeg = (Leg) basicRoute.get(0);
            double basicDistance = basicLeg.getRoute().getDistance();
            double basicTime = basicLeg.getTravelTime().seconds();
            ElectricVehicleSpecification ev = electricFleet.getVehicleSpecifications().get(evId);
            // Zuladung dieser Fahrt [kg] aus der Startaktivitaet (Trip-Attribute); NaN = Fahrzeugtyp
            final double payload = TripPayload.of(request.getAttributes());
            // Ladestand und Lenkzeit zu Beginn dieser Fahrt: aus der vorigen Fahrt des Plans
            final TripStart start = tripStart(person, request.getAttributes(), ev, departureTime);
            final double startEnergy = start.energy();

            StopPlan stopPlan = computeStops(basicLeg, ev, payload, startEnergy, start.clock());
            if (stopPlan.isEmpty()) {
                double drive = drivingTime(ev, payload, basicLeg);
                DriveClock atArrival = start.clock().copy();
                atArrival.drive(drive);
                setArrivalState(basicLeg, ev, startEnergy - stopPlan.totalTripConsumption,
                        start.departure() + drive, atArrival);
                return basicRoute;
            }

            // Depotlader: Fahrzeuge mit initialSoc = 100 % laden in Pausen nur, wenn sie sonst
            // nicht ans Ziel kommen (Eigenschaft des Fahrzeugs, nicht des aktuellen Ladestands).
            boolean starts100 = ev.getInitialSoc() >= 1.0 - 1e-9;

            //////////////////////////////////////////////////////////////////////////////////////////////
            // Iterative sub-leg routing: after each stop, recompute the remaining route from the
            // actual stop location so the next timing window is measured from the true charger position.
            List<PlanElement> stagedRoute = new ArrayList<>();
            Facility lastFrom = fromFacility;
            double lastArrivaltime = start.departure();
            double currentEnergy = startEnergy;
            DriveClock clock = start.clock().copy(); // Lenkzeit seit Pause und Ruhezeit

            int whileLoopCount = 0;
            while (true) {
                if (++whileLoopCount > 500) {
                    throw new RuntimeException("MpmEvNetworkRoutingModule: while-loop exceeded 500 iterations"
                            + " for person=" + person.getId()
                            + " lastFrom=" + lastFrom.getLinkId()
                            + " toFacility=" + toFacility.getLinkId()
                            + " currentEnergy=" + currentEnergy
                            + " " + clock);
                }
                // Recompute remaining basic route from current position to destination.
                List<? extends PlanElement> remainingBasicRoute = delegate.calcRoute(
                        DefaultRoutingRequest.of(lastFrom, toFacility, lastArrivaltime, person, request.getAttributes()));
                Leg remainingBasicLeg = (Leg) remainingBasicRoute.get(0);

                StopPlan plan = computeStops(remainingBasicLeg, ev, payload, currentEnergy, clock);

                if (plan.isEmpty()) {
                    stagedRoute.addAll(remainingBasicRoute); // final direct leg — no more stops needed
                    double drive = drivingTime(ev, payload, remainingBasicLeg);
                    clock.drive(drive);
                    setArrivalState(remainingBasicLeg, ev, currentEnergy - plan.totalTripConsumption,
                            lastArrivaltime + drive, clock);
                    break;
                }

                // Process only the first stop from this plan.
                Link stopLocation = plan.stopLocations.get(0);
                String stopReason = plan.stopReasons.get(stopLocation);

                // Promote late energy stops: if the agent has been driving >= 4h by the time
                // it reaches this energy stop, combine it with the mandatory timing/rest break.
                // This avoids a separate timing stop a few minutes later.
                if ("Energy".equals(stopReason)) {
                    double timeToStop = 0.0;
                    for (Map.Entry<Link, Double> ttEntry : estimateTravelTime(ev, payload, remainingBasicLeg).entrySet()) {
                        timeToStop += ttEntry.getValue();
                        if (ttEntry.getKey().equals(stopLocation)) break;
                    }
                    if (timeToStop >= clock.remaining() - CHARGER_WINDOW_BEFORE) {
                        stopReason = clock.restIsNext() ? "Rest" : "Timing";
                    }
                }

                // TODO: Promote energy stop to timing/rest when the next timing stop would land on
                //  the same charger link. Currently, if an energy stop fires at e.g. 3–3.5 h of
                //  driving (below CHARGER_MIN_SEGMENT_TIME), it stays "Energy" and the driving clock
                //  keeps running. In the next while-loop iteration, computeStops() is called with the
                //  accumulated timeInCurrentSegment (~3.5 h) and finds a timingLink only ~1 h further.
                //  KNN charger selection then picks the same charger again → back-to-back Energy +
                //  Timing interactions at the same location. Fix: after selecting the charger for an
                //  energy stop, peek ahead (recompute stops or estimate remaining segment time) and
                //  promote to Timing/Rest if the next mandatory stop would use the same charger link.

                // Decide: charging stop or resting stop?
                boolean isChargingStop;
                if (!chargingEnabled) {
                    isChargingStop = false;
                } else if ("Energy".equals(stopReason)) {
                    isChargingStop = true;
                } else if (starts100) {
                    // 100% agent: charge only if remaining route would drop below MIN_SOC without charging.
                    double consumptionToStop = plan.cumulativeConsumptionToStop[0];
                    double energyAtStop = Math.max(0.0, currentEnergy - consumptionToStop);
                    double remaining = plan.totalTripConsumption - consumptionToStop;
                    isChargingStop = remaining > energyAtStop - MIN_SOC * ev.getBatteryCapacity();
                } else {
                    isChargingStop = true; // non-100% agents always charge
                }

                if (isChargingStop) {
                    // Route to nearest charger of the appropriate type for this stop category.
                    String chargerType = "Rest".equals(stopReason) ? "DC_slow" : "DC_fast";
                    Link chargerSearchLink = plan.stopLocationToSearchLink.getOrDefault(stopLocation, stopLocation);
                    List<ChargerSpecification> chargerCandidates = selectChargerCandidates(chargerSearchLink, ev, chargerType);
                    double referenceDistance = remainingBasicLeg.getRoute().getDistance();
                    double referenceTime = remainingBasicLeg.getTravelTime().seconds();

                    List<ChargerSpecification> feasibleChargers = new ArrayList<>();
                    List<Leg> feasibleLegs = new ArrayList<>();
                    List<Double> feasibleScores = new ArrayList<>();
                    List<Double> feasibleD1Times = new ArrayList<>();
                    // detourFallback: best candidate passing only the detour check (restores pre-filter behaviour).
                    ChargerSpecification detourFallbackCharger = null;
                    Leg detourFallbackLeg = null;
                    double detourFallbackScore = Double.MAX_VALUE;
                    // globalFallback: absolute last resort — never picks a charger at the current position
                    // (co-located chargers would produce subLeg==null and stall the while-loop).
                    ChargerSpecification fallbackCharger = null;
                    Leg fallbackLeg = null;
                    double fallbackScore = Double.MAX_VALUE;

                    for (ChargerSpecification candidate : chargerCandidates) {
                        Link candLink = network.getLinks().get(candidate.getLinkId());
                        Facility candFacility = new LinkWrapperFacility(candLink);

                        // d1: lastFrom → Charger
                        double d1, d1Time;
                        Leg toChargerLeg = null;
                        if (candFacility.getLinkId().equals(lastFrom.getLinkId())) {
                            d1 = 0.0;
                            d1Time = 0.0;
                        } else {
                            List<? extends PlanElement> seg1 = delegate.calcRoute(DefaultRoutingRequest.of(
                                    lastFrom, candFacility, lastArrivaltime, person, request.getAttributes()));
                            toChargerLeg = (Leg) seg1.get(0);
                            d1 = toChargerLeg.getRoute().getDistance();
                            d1Time = toChargerLeg.getTravelTime().seconds();
                        }

                        // d2: Charger → toFacility
                        double d2, d2Time;
                        if (candFacility.getLinkId().equals(toFacility.getLinkId())) {
                            d2 = 0.0;
                            d2Time = 0.0;
                        } else {
                            List<? extends PlanElement> seg2 = delegate.calcRoute(DefaultRoutingRequest.of(
                                    candFacility, toFacility, lastArrivaltime, person, request.getAttributes()));
                            Leg seg2Leg = (Leg) seg2.get(0);
                            d2 = seg2Leg.getRoute().getDistance();
                            d2Time = seg2Leg.getTravelTime().seconds();
                        }

                        double detour = (d1 + d2) - referenceDistance;
                        double estimatedArrivalAtCharger = lastArrivaltime + d1Time;
                        double score = (d1Time + d2Time - referenceTime)
                                + waitingTimeTracker.getAverageWaitingTime(candidate.getId(), estimatedArrivalAtCharger);

                        boolean isAtCurrentPosition = candFacility.getLinkId().equals(lastFrom.getLinkId());
                        boolean withinTimeWindow = "Energy".equals(stopReason)
                                || (d1Time >= clock.remaining() - CHARGER_WINDOW_BEFORE
                                    && d1Time <= clock.remaining() + CHARGER_WINDOW_AFTER);
                        if (detour <= CHARGER_SELECTION_MAX_DETOUR && withinTimeWindow) {
                            feasibleChargers.add(candidate);
                            feasibleLegs.add(toChargerLeg);
                            feasibleScores.add(score);
                            feasibleD1Times.add(d1Time);
                        }
                        // Detour-only fallback: restores original pre-filter behaviour when time window excludes all.
                        if (detour <= CHARGER_SELECTION_MAX_DETOUR && !isAtCurrentPosition && score < detourFallbackScore) {
                            detourFallbackScore = score;
                            detourFallbackCharger = candidate;
                            detourFallbackLeg = toChargerLeg;
                        }
                        // Global fallback: never pick a charger at the current position (subLeg==null → no progress).
                        if (!isAtCurrentPosition && score < fallbackScore) {
                            fallbackScore = score;
                            fallbackCharger = candidate;
                            fallbackLeg = toChargerLeg;
                        }
                    }

                    // Choose best candidate: minimum score (detour time + waiting time).
                    ChargerSpecification selectedCharger;
                    Leg subLeg;
                    if (!feasibleChargers.isEmpty()) {
                        int bestIdx = 0;
                        for (int i = 1; i < feasibleChargers.size(); i++) {
                            double scoreI    = feasibleScores.get(i);
                            double scoreBest = feasibleScores.get(bestIdx);
                            if (scoreI < scoreBest) {
                                bestIdx = i;
                            } else if (scoreI == scoreBest) {
                                // Tiebreak: prefer charger closest to the driving limit
                                double timediffI    = Math.abs(feasibleD1Times.get(i)       - clock.remaining());
                                double timediffBest = Math.abs(feasibleD1Times.get(bestIdx) - clock.remaining());
                                if (timediffI < timediffBest) bestIdx = i;
                            }
                        }
                        selectedCharger = feasibleChargers.get(bestIdx);
                        subLeg = feasibleLegs.get(bestIdx);
                    } else if (detourFallbackCharger != null) {
                        // Detour-only fallback: time-window too strict for all candidates.
                        selectedCharger = detourFallbackCharger;
                        subLeg = detourFallbackLeg;
                    } else {
                        // Global fallback: no detour or time-window filter (never co-located = always subLeg!=null).
                        selectedCharger = fallbackCharger;
                        subLeg = fallbackLeg;
                    }
                    double subLegTime = (subLeg != null) ? drivingTime(ev, payload, subLeg) : 0.0;

                    double chargerPower = chargingPower(ev, selectedCharger); // min(plug_power, Fahrzeug)
                    Link selectedChargerLink = network.getLinks().get(selectedCharger.getLinkId());
                    Facility nextFacility = new LinkWrapperFacility(selectedChargerLink);
                    boolean isFastCharger = "DC_fast".equals(selectedCharger.getChargerType());
                    double maxEnergyAtStop = isFastCharger ? ev.getBatteryCapacity() * MAX_FAST_SOC : ev.getBatteryCapacity();

                    if (subLeg == null) {
                        // Charger is at current position — no sub-leg needed; update state to avoid infinite loop.
                        double chargingDurationNull;
                        if ("Energy".equals(stopReason)) {
                            // Charge enough to reach the next timing/rest stop (same logic as normal flow).
                            int nextTimingIdxNull = -1;
                            for (int j = 1; j < plan.stopLocations.size(); j++) {
                                String r = plan.stopReasons.get(plan.stopLocations.get(j));
                                if ("Timing".equals(r) || "Rest".equals(r)) { nextTimingIdxNull = j; break; }
                            }
                            double consumptionToNextNull = (nextTimingIdxNull >= 0)
                                    ? plan.cumulativeConsumptionToStop[nextTimingIdxNull] - plan.cumulativeConsumptionToStop[0]
                                    : plan.totalTripConsumption - plan.cumulativeConsumptionToStop[0];
                            double maxChargeableNull = Math.max(0.0, maxEnergyAtStop - currentEnergy);
                            double energyChargedNull = Math.min(consumptionToNextNull + ENERGY_STOP_BUFFER_J, maxChargeableNull);
                            currentEnergy = Math.min(currentEnergy + energyChargedNull, maxEnergyAtStop);
                            chargingDurationNull = Math.max(1.0, energyChargedNull) / chargerPower + CHARGING_OVERHEAD;
                            // clock unchanged (zero travel time to charger)
                        } else if ("Rest".equals(stopReason)) {
                            currentEnergy = ev.getBatteryCapacity();
                            clock.stop(stopReason);
                            chargingDurationNull = REST_DURATION;
                        } else { // "Timing"
                            currentEnergy = Math.min(
                                    currentEnergy + (BREAK_DURATION - CHARGING_OVERHEAD) * chargerPower,
                                    maxEnergyAtStop);
                            clock.stop(stopReason);
                            chargingDurationNull = BREAK_DURATION;
                        }

                        // Insert zero-length leg to maintain MATSim's Leg-Activity alternation.
                        stagedRoute.add(createZeroLengthLeg(lastFrom.getLinkId(), lastArrivaltime));

                        // Add charging activity to stagedRoute (same pattern as normal flow).
                        String chargeActivityPrefixNull = mode + " " + stopReason + VehicleChargingHandler.CHARGING_IDENTIFIER;
                        Activity chargeActNull = PopulationUtils.createStageActivityFromCoordLinkIdAndModePrefix(
                                selectedChargerLink.getCoord(), selectedChargerLink.getId(), chargeActivityPrefixNull);
                        chargeActNull = PopulationUtils.createActivity(chargeActNull);
                        chargeActNull.setMaximumDuration(chargingDurationNull);
                        chargeActNull.getAttributes().putAttribute(DURATION_ATTR, chargingDurationNull);
                        stagedRoute.add(chargeActNull);

                        lastArrivaltime += "Rest".equals(stopReason) ? REST_DURATION : BREAK_DURATION;
                        continue;
                    }

                    // Actual energy consumed on this sub-leg for accurate state tracking.
                    double subLegConsumption = estimateConsumption(ev, payload, subLeg)
                            .values().stream().mapToDouble(Double::doubleValue).sum();
                    double energyAtCharger = Math.max(0.0, currentEnergy - subLegConsumption);

                    lastArrivaltime = subLeg.getDepartureTime().seconds() + subLegTime;
                    stagedRoute.add(subLeg);

                    // Charging duration based on stop type.
                    double chargingDuration;
                    if ("Energy".equals(stopReason)) {
                        // Charge only enough to reach the next timing/rest stop (or destination)
                        // so the agent arrives there with at least MIN_SOC.
                        int nextTimingIdx = -1;
                        for (int j = 1; j < plan.stopLocations.size(); j++) {
                            String r = plan.stopReasons.get(plan.stopLocations.get(j));
                            if ("Timing".equals(r) || "Rest".equals(r)) { nextTimingIdx = j; break; }
                        }
                        double consumptionToNext = (nextTimingIdx >= 0)
                                ? plan.cumulativeConsumptionToStop[nextTimingIdx] - plan.cumulativeConsumptionToStop[0]
                                : plan.totalTripConsumption - plan.cumulativeConsumptionToStop[0];
                        double maxChargeable = ev.getBatteryCapacity() * (1.0 - MIN_SOC);
                        chargingDuration = Math.max(1.0, Math.min(consumptionToNext + ENERGY_STOP_BUFFER_J, maxChargeable)) / chargerPower + CHARGING_OVERHEAD;
                    } else if ("Rest".equals(stopReason)) {
                        chargingDuration = REST_DURATION;
                    } else { // "Timing"
                        chargingDuration = BREAK_DURATION;
                    }

                    // Encode the stop reason in the stage-activity type so MpmVehicleChargingHandler
                    // can select the correct charger deterministically (avoids findAny() ambiguity)
                    // and MpmChargingProceduresCSVWriter can write the stop type to chargingStats.csv.
                    String chargeActivityPrefix = mode + " " + stopReason + VehicleChargingHandler.CHARGING_IDENTIFIER;
                    Activity chargeAct = PopulationUtils.createStageActivityFromCoordLinkIdAndModePrefix(
                            selectedChargerLink.getCoord(), selectedChargerLink.getId(), chargeActivityPrefix);
                    chargeAct = PopulationUtils.createActivity(chargeAct);
                    chargeAct.setMaximumDuration(chargingDuration);
                    chargeAct.getAttributes().putAttribute(DURATION_ATTR, chargingDuration);
                    lastArrivaltime += chargingDuration;
                    stagedRoute.add(chargeAct);
                    lastFrom = nextFacility;

                    // Update energy and timing state after this stop.
                    if ("Energy".equals(stopReason)) {
                        double energyCharged = (chargingDuration - CHARGING_OVERHEAD) * chargerPower;
                        currentEnergy = Math.min(energyAtCharger + energyCharged, maxEnergyAtStop);
                        clock.drive(subLegTime);                           // driving clock does NOT reset for energy stop
                    } else if ("Rest".equals(stopReason)) {
                        currentEnergy = ev.getBatteryCapacity();           // assume full after 11-h rest
                        clock.drive(subLegTime);
                        clock.stop(stopReason);                            // driving clock resets
                    } else { // "Timing"
                        currentEnergy = Math.min(
                                energyAtCharger + (BREAK_DURATION - CHARGING_OVERHEAD) * chargerPower,
                                maxEnergyAtStop);
                        clock.drive(subLegTime);
                        clock.stop(stopReason);                            // driving clock resets
                    }

                } else {
                    // Resting stop (no charging): drive to rest area identified by computeStops(),
                    // or fall back to timingLink if no rest area was found in this segment.
                    Link restLink = plan.stopLocationToRestAreaLink.get(stopLocation);
                    if (restLink == null) restLink = stopLocation; // fallback: timingLink

                    Facility stopFacility = new LinkWrapperFacility(restLink);
                    if (!stopFacility.getLinkId().equals(lastFrom.getLinkId())) {
                        List<? extends PlanElement> seg = delegate.calcRoute(DefaultRoutingRequest.of(
                                lastFrom, stopFacility, lastArrivaltime, person, request.getAttributes()));
                        Leg leg = (Leg) seg.get(0);
                        // Update energy from actual sub-leg consumption.
                        double legConsumption = estimateConsumption(ev, payload, leg)
                                .values().stream().mapToDouble(Double::doubleValue).sum();
                        currentEnergy = Math.max(0.0, currentEnergy - legConsumption);
                        double legTime = drivingTime(ev, payload, leg);
                        clock.drive(legTime);
                        lastArrivaltime = leg.getDepartureTime().seconds() + legTime;
                        stagedRoute.add(leg);
                    } else {
                        // Rest area is co-located: insert zero-length leg for Leg-Activity alternation.
                        stagedRoute.add(createZeroLengthLeg(lastFrom.getLinkId(), lastArrivaltime));
                    }
                    double restDuration = "Rest".equals(stopReason) ? REST_DURATION : BREAK_DURATION;
                    Activity restAct = PopulationUtils.createStageActivityFromCoordLinkIdAndModePrefix(
                            restLink.getCoord(), restLink.getId(), "resting");
                    restAct = PopulationUtils.createActivity(restAct);
                    restAct.setMaximumDuration(restDuration);
                    restAct.getAttributes().putAttribute(DURATION_ATTR, restDuration);
                    lastArrivaltime += restDuration;
                    stagedRoute.add(restAct);
                    lastFrom = stopFacility;

                    // Resting break resets the regulatory driving clock.
                    clock.stop(stopReason);
                }
            }
            // Record route detour data for statistics.
            if (routeDetourTracker != null) {
                double stagedDistance = 0.0;
                double stagedTime = 0.0;
                int numStops = 0;
                for (PlanElement pe : stagedRoute) {
                    if (pe instanceof Leg leg) {
                        stagedDistance += leg.getRoute().getDistance();
                        stagedTime += leg.getTravelTime().seconds();
                    } else if (pe instanceof Activity) {
                        numStops++;
                    }
                }
                routeDetourTracker.recordRoute(person.getId().toString(),
                        basicDistance, basicTime, stagedDistance, stagedTime, numStops);
            }
            return stagedRoute;
        }
    }

    /**
     * Computes charging and rest stop locations for the given route leg using a timing-first loop.
     *
     * <p>The outer loop processes one driving segment per iteration, up to the next mandatory stop
     * of the {@link DriveClock} (at most 4.5 h, less if the daily driving time ends first):
     * <ol>
     *   <li>Find the next timing/rest stop.</li>
     *   <li>Find an energy stop within that segment if SoC would drop below MIN_SOC.</li>
     *   <li>Append stops to the plan and advance the segment-start pointer.</li>
     * </ol>
     *
     * <p>Timing stops use reason {@code "Timing"} (45-min break) and rest stops use {@code "Rest"}
     * (11-h overnight rest), whichever limit of the clock is reached first. Energy stops use reason {@code "Energy"}.
     * All stops carry their cumulative energy consumption from trip start in
     * {@link StopPlan#cumulativeConsumptionToStop}.
     *
     * @param payload Zuladung der Fahrt [kg]; NaN = Zuladung des Fahrzeugtyps
     * @param startClock Lenkzeit zu Beginn des Legs (wird nicht veraendert)
     */
    private StopPlan computeStops(Leg basicLeg, ElectricVehicleSpecification ev, double payload,
                                   double initialEnergy, DriveClock startClock) {
        Map<Link, Double> estimatedEnergyConsumption = estimateConsumption(ev, payload, basicLeg);
        Map<Link, Double> estimatedTravelTime = estimateTravelTime(ev, payload, basicLeg);

        double totalConsumption = estimatedEnergyConsumption.values().stream()
                .mapToDouble(Double::doubleValue).sum();

        List<Link> stopLocations = new ArrayList<>();
        Map<Link, Link> stopLocationToSearchLink = new LinkedHashMap<>();
        Map<Link, String> stopReasons = new LinkedHashMap<>();
        Map<Link, Link> stopLocationToRestAreaLink = new LinkedHashMap<>();
        List<Double> cumulativeList = new ArrayList<>();

        // Loop state
        Link segmentStart = null;   // null = trip origin
        double currentEnergy = initialEnergy;
        DriveClock clock = startClock.copy();
        double cumConsFromStart = 0.0;

        while (true) {
            // A. Find the next timing/rest stop (limit = remaining driving time of the clock, <= 4.5 h).
            // candidateLink           = last link with cumulative time <= limit - buffer (charger search reference).
            // timingLink              = first link where cumulative time >= limit (the regulatory limit).
            // lastRestAreaInSegment   = last route link within the timing window that has a rest area.
            final double limit = clock.remaining();
            final boolean nextIsRest = clock.restIsNext();
            boolean segStartFoundT = (segmentStart == null);
            double runningTime = 0.0;
            double timeAtCandidate = 0.0;
            double timeAt415 = 0.0, timeAt430 = 0.0, timeAt445 = 0.0;
            Link candidateLink = null;
            Link timingLink = null;
            Link lastRestAreaBefore415 = null;  // last rest area within 4:30h − grace  (< 4:15h)
            Link lastRestAreaBefore430 = null;  // last rest area within standard 4:30h window
            Link lastRestAreaBefore445 = null;  // last rest area within 4:30h + grace   (< 4:45h)

            for (Map.Entry<Link, Double> e : estimatedTravelTime.entrySet()) {
                if (!segStartFoundT) {
                    if (e.getKey().equals(segmentStart)) {
                        segStartFoundT = true;
                    }
                    continue;   // skip segmentStart and all links before it
                }
                runningTime += e.getValue();
                if (runningTime <= limit - CHARGER_SEARCH_BUFFER) {
                    candidateLink = e.getKey();
                    timeAtCandidate = runningTime;
                }
                if (timingLink == null && runningTime >= limit) {
                    timingLink = e.getKey();
                }
                if (restAreaLinks.contains(e.getKey().getId())) {
                    if (runningTime <= limit - REST_AREA_GRACE) {
                        lastRestAreaBefore415 = e.getKey();
                        timeAt415 = runningTime;
                    }
                    if (runningTime <= limit) {
                        lastRestAreaBefore430 = e.getKey();
                        timeAt430 = runningTime;
                    }
                    if (runningTime <= limit + REST_AREA_GRACE) {
                        lastRestAreaBefore445 = e.getKey();
                        timeAt445 = runningTime;
                    }
                }
                if (timingLink != null && runningTime > limit + REST_AREA_GRACE) {
                    break;
                }
            }

            // Grace applies only when no rest area was found in the [4:15h, 4:30h] band.
            boolean applyGrace = (lastRestAreaBefore430 == lastRestAreaBefore415);
            // Grace is only useful if it actually finds a better (further) rest area.
            boolean graceFindsBetter = applyGrace && (lastRestAreaBefore445 != lastRestAreaBefore415);

            Link lastRestAreaInSegment;
            double timeAtRestArea;
            if (!applyGrace) {
                lastRestAreaInSegment = lastRestAreaBefore430;       // rest area in [4:15h, 4:30h]
                timeAtRestArea = timeAt430;
            } else if (graceFindsBetter) {
                lastRestAreaInSegment = lastRestAreaBefore445;       // grace improved result
                timeAtRestArea = timeAt445;
            } else {
                lastRestAreaInSegment = null;                        // no improvement → fall back to timingLink
                timeAtRestArea = timeAt415;                          // unused
            }

            if (timingLink == null) {
                if (!chargingEnabled) break;
                // Final segment energy check: insert energy stop(s) if needed.
                Link localSegStart = segmentStart;
                double localCumFromStart = cumConsFromStart;
                double localEnergy = currentEnergy;

                while (true) {
                    double localUsable = localEnergy - MIN_SOC * ev.getBatteryCapacity();
                    double localCumCons = 0.0;
                    Link finalEnergyStop = null;
                    double cumConsToStop = 0.0;
                    boolean startFound = (localSegStart == null);

                    for (Map.Entry<Link, Double> e : estimatedEnergyConsumption.entrySet()) {
                        if (!startFound) {
                            if (e.getKey().equals(localSegStart)) startFound = true;
                            continue;
                        }
                        localCumCons += e.getValue();
                        if (localCumCons >= localUsable) {
                            finalEnergyStop = e.getKey();
                            cumConsToStop = localCumCons;
                            break;
                        }
                    }

                    if (finalEnergyStop == null) break; // enough energy — done

                    stopLocations.add(finalEnergyStop);
                    stopLocationToSearchLink.put(finalEnergyStop, finalEnergyStop);
                    stopReasons.put(finalEnergyStop, "Energy");
                    cumulativeList.add(localCumFromStart + cumConsToStop);

                    // Estimate post-charge energy (same assumptions as existing code)
                    double energyAtStop = MIN_SOC * ev.getBatteryCapacity();
                    double remainingCons = totalConsumption - (localCumFromStart + cumConsToStop);
                    double maxChargeable = ev.getBatteryCapacity() * MAX_FAST_SOC - energyAtStop;
                    double charged = Math.min(remainingCons + ENERGY_STOP_BUFFER_J, Math.max(0, maxChargeable));
                    localEnergy = energyAtStop + charged;

                    localSegStart = finalEnergyStop;
                    localCumFromStart += cumConsToStop;
                }
                break;
            }

            // B. Find energy stop within this segment (segmentStart → timingLink).
            // Also record the cumulative consumption to the rest area for correct next-segment accounting.
            double usableCapacity = chargingEnabled
                    ? currentEnergy - MIN_SOC * ev.getBatteryCapacity() : Double.POSITIVE_INFINITY;
            double cumSegmentCons = 0.0;
            double cumConsToEnergyStop = 0.0;
            double cumConsToRestArea = 0.0;
            Link energyStop = null;
            boolean segStartFoundE = (segmentStart == null);
            boolean restAreaConsumed = false;
            boolean passedTimingLink = false;

            for (Map.Entry<Link, Double> e : estimatedEnergyConsumption.entrySet()) {
                if (!segStartFoundE) {
                    if (e.getKey().equals(segmentStart)) {
                        segStartFoundE = true;
                    }
                    continue;   // skip segmentStart and all links before it
                }
                cumSegmentCons += e.getValue();
                // Only record energy stops before the timing link — not in the grace period.
                if (!passedTimingLink && energyStop == null && cumSegmentCons >= usableCapacity) {
                    energyStop = e.getKey();
                    cumConsToEnergyStop = cumSegmentCons;
                }
                if (!restAreaConsumed && lastRestAreaInSegment != null
                        && e.getKey().equals(lastRestAreaInSegment)) {
                    cumConsToRestArea = cumSegmentCons;
                    restAreaConsumed = true;
                }
                if (e.getKey().equals(timingLink)) {
                    if (lastRestAreaInSegment == null || restAreaConsumed) {
                        break; // rest area already found (or none exists) — done
                    }
                    passedTimingLink = true; // rest area is in grace period — keep scanning
                } else if (passedTimingLink && restAreaConsumed) {
                    break; // found rest area in grace period — done
                }
            }

            // Avoid adding energyStop at the same link as timingLink (would create a duplicate).
            if (energyStop != null && energyStop.equals(timingLink)) {
                energyStop = null;
            }

            // C. Append stops to the plan lists.
            if (energyStop != null) {
                stopLocations.add(energyStop);
                stopLocationToSearchLink.put(energyStop, energyStop);
                stopReasons.put(energyStop, "Energy");
                cumulativeList.add(cumConsFromStart + cumConsToEnergyStop);
            }
            stopLocations.add(timingLink);
            stopLocationToSearchLink.put(timingLink, candidateLink != null ? candidateLink : timingLink);
            stopReasons.put(timingLink, nextIsRest ? "Rest" : "Timing");
            stopLocationToRestAreaLink.put(timingLink, lastRestAreaInSegment); // null if none found
            cumulativeList.add(cumConsFromStart + cumSegmentCons);

            // D. Update loop state for the next segment.
            // If a rest area was found: the agent stops there (< 4.5h, no detour).
            // The next segment starts from the rest area so the next 4.5h window is measured correctly.
            boolean stopsAtRestArea = (lastRestAreaInSegment != null);

            // Energy arriving at the actual stop location (rest area or timing link).
            double energyAtStop;
            if (energyStop != null) {
                // After an energy top-up, battery arrives at timing/rest stop at MIN_SOC.
                energyAtStop = MIN_SOC * ev.getBatteryCapacity();
            } else {
                energyAtStop = currentEnergy - (stopsAtRestArea ? cumConsToRestArea : cumSegmentCons);
            }

            if (!chargingEnabled) {
                currentEnergy = energyAtStop; // Pause ohne Laden
            } else if (nextIsRest) {
                // After an 11-h rest, conservatively assume full charge (upper bound for planning).
                currentEnergy = ev.getBatteryCapacity();
            } else {
                // After a 45-min break: charge up from energyAtStop.
                // Use PLANNING_CHARGER here — computeStops() is a geometric planning pass
                // and does not know which charger will actually be selected in calcRoute().
                currentEnergy = Math.min(
                        energyAtStop + (BREAK_DURATION - CHARGING_OVERHEAD) * chargingPower(ev, PLANNING_CHARGER),
                        ev.getBatteryCapacity() * MAX_FAST_SOC);
            }

            // Next segment starts from the rest area (if found) to correctly enforce the 4.5h window.
            // Falls back to candidateLink (charger search reference) if no rest area is available.
            segmentStart = stopsAtRestArea ? lastRestAreaInSegment : candidateLink;
            cumConsFromStart += stopsAtRestArea ? cumConsToRestArea : cumSegmentCons;
            clock.drive(stopsAtRestArea ? timeAtRestArea : timeAtCandidate);
            clock.stop(nextIsRest ? "Rest" : "Timing");
        }

        double[] cumulative = cumulativeList.stream().mapToDouble(Double::doubleValue).toArray();
        return new StopPlan(stopLocations, stopLocationToSearchLink, stopReasons,
                stopLocationToRestAreaLink, totalConsumption, cumulative);
    }

    /**
     * Selects the charger with the lowest expected waiting time from the 5 nearest chargers
     * to {@code chargerSearchLink} that are compatible with {@code ev} and match {@code chargerType}.
     */
    private ChargerSpecification selectCharger(Link chargerSearchLink, ElectricVehicleSpecification ev,
                                               String chargerType, double arrivalTimeSeconds) {
        StraightLineKnnFinder<Link, ChargerSpecification> finder = new StraightLineKnnFinder<>(
                5, Link::getCoord, s -> network.getLinks().get(s.getLinkId()).getCoord());
        List<ChargerSpecification> nearest = finder.findNearest(chargerSearchLink,
                chargingInfrastructureSpecification.getChargerSpecifications().values().stream()
                        .filter(c -> c.getChargerType().equals(chargerType)
                                     && ev.getChargerTypes().contains(c.getChargerType())));
        return nearest.stream()
                .min(Comparator.comparingDouble(c -> waitingTimeTracker.getAverageWaitingTime(c.getId(), arrivalTimeSeconds)))
                .orElse(nearest.get(0));
    }

    /**
     * Returns up to 5 nearest compatible chargers sorted by ascending KNN distance (closest first).
     */
    private List<ChargerSpecification> selectChargerCandidates(Link chargerSearchLink,
                                                               ElectricVehicleSpecification ev,
                                                               String chargerType) {
        StraightLineKnnFinder<Link, ChargerSpecification> finder = new StraightLineKnnFinder<>(
                5, Link::getCoord, s -> network.getLinks().get(s.getLinkId()).getCoord());
        List<ChargerSpecification> nearest = finder.findNearest(chargerSearchLink,
                chargingInfrastructureSpecification.getChargerSpecifications().values().stream()
                        .filter(c -> c.getChargerType().equals(chargerType)
                                     && ev.getChargerTypes().contains(c.getChargerType())));
        return nearest; // KNN-order = closest first
    }

    private Map<Link, Double> estimateConsumption(ElectricVehicleSpecification ev, double payload, Leg basicLeg) {
        Map<Link, Double> consumptions = new LinkedHashMap<>();
        NetworkRoute route = (NetworkRoute)basicLeg.getRoute();
        List<Link> links = NetworkUtils.getLinks(network, route.getLinkIds());
        ElectricVehicle pseudoVehicle = ElectricFleetUtils.create(ev,
                v -> routingConsumptionFactory.create(v, payload), auxConsumptionFactory, chargingPowerFactory);
        StopAwareDriveEnergyConsumption driveEnergyConsumption =
                (StopAwareDriveEnergyConsumption) pseudoVehicle.getDriveEnergyConsumption();
        AuxEnergyConsumption auxEnergyConsumption = pseudoVehicle.getAuxEnergyConsumption();
        double linkEnterTime = basicLeg.getDepartureTime().seconds();
        for (int i = 0; i < links.size(); i++) {
            Link l = links.get(i);
            //double travelT = travelTime.getLinkTravelTime(l, basicLeg.getDepartureTime().seconds(), null, null);
            double travelT = linkTravelTime(ev, l, linkEnterTime, payload);
            // Jede (Teil-)Fahrt endet mit einem Halt (Ziel, Lade- oder Ruhestopp): auf dem
            // letzten Link bremst das Fahrzeug auf 0, wie in der QSim.
            boolean stopsAtEnd = i == links.size() - 1;

            double consumption = driveEnergyConsumption.calcEnergyConsumption(l, travelT, linkEnterTime, stopsAtEnd)
                    + auxEnergyConsumption.calcEnergyConsumption(basicLeg.getDepartureTime().seconds(), travelT, l.getId());
            // to accomodate for ERS, where energy charge is directly implemented in the consumption model
            consumptions.put(l, consumption);
            linkEnterTime += travelT;
        }
        return consumptions;
    }

    /**
     * Leistung [W], mit der das Fahrzeug am Lader laedt: das gebundene {@link ChargingPower}-Modell
     * der EV-Contrib (Standard: min(plug_power, 1C)), identisch zum Laden in der QSim.
     */
    private double chargingPower(ElectricVehicleSpecification ev, ChargerSpecification charger) {
        ElectricVehicle pseudoVehicle = ElectricFleetUtils.create(ev,
                v -> (link, travelTime, linkEnterTime) -> 0.0,
                v -> (beginTime, duration, linkId) -> 0.0,
                chargingPowerFactory);
        return pseudoVehicle.getChargingPower().calcChargingPower(charger);
    }

    /** Zustand zu Beginn einer Fahrt: geplante Abfahrt [s], Ladestand [J] und Lenkzeit. */
    private record TripStart(double departure, double energy, DriveClock clock) {}

    /**
     * Zustand zu Beginn einer Fahrt aus dem letzten Leg der vorigen Fahrt im Plan (Leg-Attribute
     * {@value #PLANNED_ARRIVAL_SOC_ATTR} usw.); ohne vorige Fahrt: initialSoc, Lenkzeit 0.
     *
     * <p>Abfahrt: die Endzeit der Aktivitaet, frueherstens aber die geplante Ankunft der vorigen
     * Fahrt. Kommt der Lkw zu spaet, faehrt er in der QSim sofort weiter; so pflanzt sich die
     * Verspaetung (z. B. nach einer eingefuegten Ruhezeit) ueber die folgenden Fahrten fort.
     * Aktivitaeten nur mit Dauer enden Dauer nach der geplanten Ankunft ({@link #plannedDeparture}).
     *
     * <p>Lenkzeit: Die geplante Zeit an der Aktivitaet zwischen den Fahrten ist die Abfahrt dieser
     * Fahrt minus die geplante Ankunft der vorigen. Mindestens {@value #MIN_DAILY_REST_AT_ACTIVITY} s zaehlen als taegliche
     * Ruhezeit (beide Lenkzeiten auf 0), mindestens {@value #BREAK_DURATION} s als Pause (nur die
     * Lenkzeit seit der Pause auf 0); kuerzere Aufenthalte (Be- und
     * Entladen ist nach EU 561/2006 andere Arbeit, keine Pause) unterbrechen die Lenkzeit nicht.
     * Traegt die Startaktivitaet {@value #OTHER_WORK_ATTR} = true, unterbricht der Aufenthalt die
     * Lenkzeit nie, auch ab 45 min nicht (z. B. ein Umschlag von vielen Pkw).
     *
     * <p>Der PlanRouter routet die Fahrten eines Plans in Reihenfolge, die vorige Fahrt traegt also
     * schon ihre neuen Attribute. Die Fahrt wird ueber die Reihenfolge im Plan gefunden, nicht
     * ueber Uhrzeiten: Endzeiten aus Daten liegen oft vor der berechneten Ankunft.
     */
    private static TripStart tripStart(Person person, Attributes tripAttributes,
                                       ElectricVehicleSpecification ev, double departureTime) {
        PreviousTrip prev = previousTrip(person, tripAttributes);
        if (prev == null) return new TripStart(departureTime, ev.getInitialCharge(), new DriveClock(0.0, 0.0));
        var attrs = prev.lastLeg().getAttributes();

        double energy = attrs.getAttribute(PLANNED_ARRIVAL_SOC_ATTR) instanceof Number soc
                ? soc.doubleValue() * ev.getBatteryCapacity() : ev.getInitialCharge();
        if (!(attrs.getAttribute(PLANNED_ARRIVAL_TIME_ATTR) instanceof Number arrival)) {
            return new TripStart(departureTime, energy, new DriveClock(0.0, 0.0));
        }
        double departure = plannedDeparture(prev.origin(), departureTime, arrival.doubleValue());
        DriveClock clock = new DriveClock(
                attrs.getAttribute(DRIVING_TIME_SINCE_BREAK_ATTR) instanceof Number b ? b.doubleValue() : 0.0,
                attrs.getAttribute(DRIVING_TIME_TODAY_ATTR) instanceof Number d ? d.doubleValue() : 0.0);

        stayAtActivity(clock, departure - arrival.doubleValue(), isOtherWork(prev.origin()));
        return new TripStart(departure, energy, clock);
    }

    /**
     * Aufenthalt an einer Aktivitaet zwischen zwei Fahrten auf die Lenkzeit anrechnen: ab
     * {@value #MIN_DAILY_REST_AT_ACTIVITY} s Ruhezeit (neuer Tag), ab {@value #BREAK_DURATION} s Pause
     * (die Tageslenkzeit laeuft weiter), kuerzer nichts. Ist der Aufenthalt andere Arbeit
     * ({@value #OTHER_WORK_ATTR}), unterbricht er die Lenkzeit nie, egal wie lang.
     */
    static void stayAtActivity(DriveClock clock, double stay, boolean otherWork) {
        if (otherWork) return;       // Be-/Entladen: andere Arbeit, keine Pause
        if (stay >= MIN_DAILY_REST_AT_ACTIVITY) {
            clock.stop("Rest");      // Ruhezeit: neuer Tag
        } else if (stay >= BREAK_DURATION) {
            clock.stop("Timing");    // Pause: die Tageslenkzeit laeuft weiter
        }
    }

    /** true, wenn die Aktivitaet {@value #OTHER_WORK_ATTR} = true traegt (Boolean oder Text). */
    static boolean isOtherWork(Activity activity) {
        if (activity == null) return false;
        Object v = activity.getAttributes().getAttribute(OTHER_WORK_ATTR);
        return Boolean.TRUE.equals(v) || (v instanceof String s && Boolean.parseBoolean(s.trim()));
    }

    /**
     * Geplante Abfahrt an der Startaktivitaet einer Fahrt, wenn die vorige Fahrt dort zur Zeit
     * plannedArrival ankommt; wie die QSim mit activityDurationInterpretation tryEndTimeThenDuration.
     *
     * <p>Mit Endzeit: die Endzeit (routerDeparture), frueherstens die Ankunft; ein verspaeteter Lkw
     * faehrt sofort weiter. Nur mit Dauer (z. B. Umschlag mit max_dur): Ankunft plus Dauer. Die
     * Abfahrtszeit des PlanRouters taugt dafuer nicht, er rechnet ab der letzten Endzeit ohne die
     * eingefuegten Pausen und Ruhezeiten; der Aufenthalt fehlte sonst bei verspaeteten Lkw in der
     * Planung, die Ankuenfte lagen zu frueh und Standzeiten an der naechsten Endzeit zaehlten als
     * Pause, die es in der QSim nicht gibt.
     */
    static double plannedDeparture(Activity origin, double routerDeparture, double plannedArrival) {
        if (origin != null && origin.getEndTime().isUndefined() && origin.getMaximumDuration().isDefined()) {
            return plannedArrival + origin.getMaximumDuration().seconds();
        }
        return Math.max(routerDeparture, plannedArrival);
    }

    /** Startaktivitaet dieser Fahrt und letztes Leg der vorigen. */
    private record PreviousTrip(Activity origin, Leg lastLeg) {}

    /**
     * Letztes Leg der vorigen Fahrt im Plan, also das letzte Leg mit
     * {@value #PLANNED_ARRIVAL_SOC_ATTR} vor der Startaktivitaet dieser Fahrt, mit dieser
     * Startaktivitaet; null fuer die erste.
     *
     * <p>Die Trip-Attribute sind die Attribute der Startaktivitaet. Fuer Aktivitaeten ohne Attribute
     * liefert MATSim aber bei jedem Aufruf ein neues Objekt, ein Vergleich der Objekte findet sie
     * nicht. Deshalb kurz eine Marke setzen, die Aktivitaet daran erkennen und die Marke entfernen.
     */
    private static PreviousTrip previousTrip(Person person, Attributes tripAttributes) {
        if (person == null || tripAttributes == null) return null;
        String marker = "trip-" + TRIP_MARKER_COUNTER.incrementAndGet();
        tripAttributes.putAttribute(TRIP_MARKER_ATTR, marker);
        try {
            for (Plan plan : person.getPlans()) {
                List<PlanElement> elements = plan.getPlanElements();
                for (int i = 0; i < elements.size(); i++) {
                    if (elements.get(i) instanceof Activity origin
                            && marker.equals(origin.getAttributes().getAttribute(TRIP_MARKER_ATTR))) {
                        origin.getAttributes().removeAttribute(TRIP_MARKER_ATTR);
                        for (int j = i - 1; j >= 0; j--) {
                            if (elements.get(j) instanceof Leg leg
                                    && leg.getAttributes().getAttribute(PLANNED_ARRIVAL_SOC_ATTR) != null) {
                                return new PreviousTrip(origin, leg);
                            }
                        }
                        return null;
                    }
                }
            }
            return null;
        } finally {
            tripAttributes.removeAttribute(TRIP_MARKER_ATTR);
        }
    }

    /** Schreibt den geplanten Zustand bei Ankunft an das letzte Leg einer Fahrt (siehe {@link #tripStart}). */
    private static void setArrivalState(Leg lastLeg, ElectricVehicleSpecification ev, double arrivalEnergy,
                                        double arrivalTime, DriveClock clock) {
        double soc = Math.max(0.0, Math.min(arrivalEnergy, ev.getBatteryCapacity())) / ev.getBatteryCapacity();
        var attrs = lastLeg.getAttributes();
        attrs.putAttribute(PLANNED_ARRIVAL_SOC_ATTR, soc);
        attrs.putAttribute(PLANNED_ARRIVAL_TIME_ATTR, arrivalTime);
        attrs.putAttribute(DRIVING_TIME_SINCE_BREAK_ATTR, clock.sinceBreak);
        attrs.putAttribute(DRIVING_TIME_TODAY_ATTR, clock.today);
    }

    /** Geschaetzte Fahrzeit [s] eines Legs, wie sie {@link #computeStops} fuer die Lenkzeit zaehlt. */
    private double drivingTime(ElectricVehicleSpecification ev, double payload, Leg leg) {
        return estimateTravelTime(ev, payload, leg).values().stream().mapToDouble(Double::doubleValue).sum();
    }

    /** Höchstgeschwindigkeit des Fahrzeugs [m/s], identisch zur Begrenzung in der QSim. */
    static double maxVehicleSpeed(ElectricVehicleSpecification ev) {
        return ev.getMatsimVehicle().getType().getMaximumVelocity();
    }

    private Map<Link, Double> estimateTravelTime(ElectricVehicleSpecification ev, double payload, Leg basicLeg) {
        NetworkRoute route = (NetworkRoute)basicLeg.getRoute();
        List<Link> links = NetworkUtils.getLinks(network, route.getLinkIds());
        Map<Link, Double> travelTimes = new LinkedHashMap<>();
        double time = basicLeg.getDepartureTime().seconds();
        for (Link l : links) {
            double travelT = linkTravelTime(ev, l, time, payload);
            travelTimes.put(l, travelT);
            time += travelT;
        }
        return travelTimes;
    }

    /** Fahrzeit [s] auf dem Link mit dem Fahrtempo der QSim (ohne deren Rundung auf Zeitschritte). */
    private double linkTravelTime(ElectricVehicleSpecification ev, Link link, double time, double payload) {
        return link.getLength() / speedCalculator.drivingSpeed(ev.getMatsimVehicle().getType(), link, time, payload);
    }

    private Leg createZeroLengthLeg(Id<Link> linkId, double departureTime) {
        Leg leg = PopulationUtils.createLeg(mode);
        leg.setDepartureTime(departureTime);
        leg.setTravelTime(0.0);
        leg.setRoute(RouteUtils.createLinkNetworkRouteImpl(linkId, List.of(), linkId));
        leg.getRoute().setDistance(0.0);
        leg.getRoute().setTravelTime(0.0);
        return leg;
    }

    @Override
    public String toString() {
        return "[NetworkRoutingModule: mode=" + this.mode + "]";
    }

}

