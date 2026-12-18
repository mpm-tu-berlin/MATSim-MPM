package org.matsim.mpm.discharging;

import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.events.ActivityEndEvent;
import org.matsim.api.core.v01.events.PersonEntersVehicleEvent;
import org.matsim.api.core.v01.events.VehicleLeavesTrafficEvent;
import org.matsim.api.core.v01.events.handler.ActivityEndEventHandler;
import org.matsim.api.core.v01.events.handler.PersonEntersVehicleEventHandler;
import org.matsim.api.core.v01.events.handler.VehicleLeavesTrafficEventHandler;
import org.matsim.api.core.v01.population.Activity;
import org.matsim.api.core.v01.population.Person;
import org.matsim.api.core.v01.population.Plan;
import org.matsim.api.core.v01.population.Population;
import org.matsim.core.router.StageActivityTypeIdentifier;
import org.matsim.core.router.TripStructureUtils;
import org.matsim.core.router.TripStructureUtils.StageActivityHandling;
import org.matsim.vehicles.Vehicle;

import com.google.inject.Inject;
import com.google.inject.Singleton;

/**
 * Verfolgt in der QSim je Fahrzeug den Zustand der Fahrten, den das Verbrauchsmodell braucht:
 * <ul>
 *   <li>ab wann welche {@link TripPayload Zuladung} gilt,</li>
 *   <li>wann das Fahrzeug den Verkehr verlässt (Halt an Aktivität, Lade- oder Ruhestopp), damit
 *       es auf dem letzten Link davor auf 0 bremst.</li>
 * </ul>
 *
 * Zuladung: Endet eine Hauptaktivität (keine Stage-Aktivität wie Laden oder Ruhen), gilt ab diesem
 * Zeitpunkt deren Attribut {@value TripPayload#ATTRIBUTE}, ohne Attribut die Zuladung des
 * Fahrzeugtyps. Die Aktivität wird über ihre Reihenfolge im ausgewählten Plan gefunden.
 *
 * Abgefragt wird über die Zeit, nicht über den aktuellen Zustand: Die EV-Contrib berechnet den
 * Verbrauch erst einen Zeitschritt nach dem Link. Die QSim wartet nach jedem Zeitschritt, bis alle
 * Events verarbeitet sind (synchronizeOnSimSteps, Standard). Abfragen für frühere Zeitpunkte sehen
 * deshalb immer den vollständigen Stand.
 */
@Singleton
public final class TripTracker
        implements ActivityEndEventHandler, PersonEntersVehicleEventHandler, VehicleLeavesTrafficEventHandler,
        TripPayload.Lookup {

    private static final Logger log = LogManager.getLogger(TripTracker.class);
    private static final int MAX_WARNINGS = 10;
    /** Toleranz [s] beim Vergleich von Linkende und Zeitpunkt des Verlassens des Verkehrs. */
    private static final double TIME_TOLERANCE = 1e-6;

    private final Population population;

    // Lesen aus QSim- und Hauptthread, Schreiben aus dem Event-Thread
    private final Map<Id<Person>, NavigableMap<Double, Double>> payloadByPerson = new ConcurrentHashMap<>();
    private final Map<Id<Vehicle>, Id<Person>> driverByVehicle = new ConcurrentHashMap<>();
    private final Map<Id<Vehicle>, NavigableSet<Double>> trafficLeaveTimes = new ConcurrentHashMap<>();
    // nur im Event-Thread
    private final Map<Id<Person>, Integer> endedMainActivities = new ConcurrentHashMap<>();
    private final Map<Id<Person>, List<Activity>> mainActivities = new ConcurrentHashMap<>();
    private final AtomicInteger warnings = new AtomicInteger();

    @Inject
    public TripTracker(Population population) {
        this.population = population;
    }

    @Override
    public void handleEvent(ActivityEndEvent event) {
        if (StageActivityTypeIdentifier.isStageActivity(event.getActType())) return;

        Id<Person> personId = event.getPersonId();
        List<Activity> activities = mainActivities.computeIfAbsent(personId, this::mainActivitiesOf);
        int index = endedMainActivities.merge(personId, 1, Integer::sum) - 1;

        double payload = Double.NaN;
        if (index < activities.size() && activities.get(index).getType().equals(event.getActType())) {
            payload = TripPayload.of(activities.get(index).getAttributes());
        } else if (!activities.isEmpty()) {
            warn("Person " + personId + ": Aktivität '" + event.getActType() + "' (Nr. " + (index + 1)
                    + ") passt nicht zum Plan, Zuladung des Fahrzeugtyps wird verwendet.");
        }
        payloadByPerson.computeIfAbsent(personId, id -> new ConcurrentSkipListMap<>())
                .put(event.getTime(), payload);
    }

    @Override
    public void handleEvent(PersonEntersVehicleEvent event) {
        driverByVehicle.put(event.getVehicleId(), event.getPersonId());
    }

    @Override
    public void handleEvent(VehicleLeavesTrafficEvent event) {
        trafficLeaveTimes.computeIfAbsent(event.getVehicleId(), id -> new ConcurrentSkipListSet<>())
                .add(event.getTime());
    }

    /** true, wenn das Fahrzeug zum Zeitpunkt time den Verkehr verlässt, also am Ende des Links anhält. */
    public boolean leavesTrafficAt(Id<Vehicle> vehicleId, double time) {
        NavigableSet<Double> times = trafficLeaveTimes.get(vehicleId);
        if (times == null) return false;
        Double next = times.ceiling(time - TIME_TOLERANCE);
        return next != null && next <= time + TIME_TOLERANCE;
    }

    /** Zuladung [kg] des Fahrzeugs zum Zeitpunkt time; NaN = Zuladung des Fahrzeugtyps. */
    @Override
    public double payloadAt(Id<Vehicle> vehicleId, double time) {
        Id<Person> personId = driverByVehicle.get(vehicleId);
        if (personId == null) return Double.NaN;
        NavigableMap<Double, Double> history = payloadByPerson.get(personId);
        if (history == null) return Double.NaN;
        Map.Entry<Double, Double> entry = history.floorEntry(time);
        return entry == null ? Double.NaN : entry.getValue();
    }

    @Override
    public void reset(int iteration) {
        payloadByPerson.clear();
        driverByVehicle.clear();
        trafficLeaveTimes.clear();
        endedMainActivities.clear();
        mainActivities.clear();
    }

    private List<Activity> mainActivitiesOf(Id<Person> personId) {
        Person person = population.getPersons().get(personId);
        Plan plan = person == null ? null : person.getSelectedPlan();
        if (plan == null) return List.of();
        return TripStructureUtils.getActivities(plan, StageActivityHandling.ExcludeStageActivities);
    }

    private void warn(String message) {
        int n = warnings.incrementAndGet();
        if (n <= MAX_WARNINGS) {
            log.warn(message + (n == MAX_WARNINGS ? " Weitere Meldungen dieser Art werden unterdrückt." : ""));
        }
    }
}
