package org.matsim.mpm.discharging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.TransportMode;
import org.matsim.api.core.v01.events.ActivityEndEvent;
import org.matsim.api.core.v01.events.PersonEntersVehicleEvent;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.population.Activity;
import org.matsim.api.core.v01.population.Person;
import org.matsim.api.core.v01.population.Plan;
import org.matsim.api.core.v01.population.Population;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.population.PopulationUtils;
import org.matsim.utils.objectattributes.attributable.AttributesImpl;
import org.matsim.vehicles.Vehicle;

/** Zuladung je Fahrt: gilt ab dem Ende der Startaktivität, Stage-Aktivitäten zählen nicht. */
public class TripPayloadTrackerTest {

    private static final Id<Person> PERSON = Id.createPersonId("truck");
    private static final Id<Vehicle> VEHICLE = Id.createVehicleId("truck");
    private static final Id<Link> LINK = Id.createLinkId("l");

    /** Plan: depot (20 t) -> laden -> dealer (5 t) -> ruhen -> yard (ohne Attribut) -> depot */
    private static Population population() {
        Population population = PopulationUtils.createPopulation(ConfigUtils.createConfig());
        Person person = population.getFactory().createPerson(PERSON);
        Plan plan = population.getFactory().createPlan();
        plan.addActivity(activity("depot", 20_000.0));
        plan.addLeg(PopulationUtils.createLeg(TransportMode.car));
        plan.addActivity(PopulationUtils.createStageActivityFromCoordLinkIdAndModePrefix(null, LINK,
                "car Energy charging"));
        plan.addLeg(PopulationUtils.createLeg(TransportMode.car));
        plan.addActivity(activity("dealer", 5_000.0));
        plan.addLeg(PopulationUtils.createLeg(TransportMode.car));
        plan.addActivity(PopulationUtils.createStageActivityFromCoordLinkIdAndModePrefix(null, LINK, "resting"));
        plan.addLeg(PopulationUtils.createLeg(TransportMode.car));
        plan.addActivity(activity("yard", null));
        plan.addLeg(PopulationUtils.createLeg(TransportMode.car));
        plan.addActivity(activity("depot", null));
        person.addPlan(plan);
        population.addPerson(person);
        return population;
    }

    private static Activity activity(String type, Double payload) {
        Activity activity = PopulationUtils.createActivityFromLinkId(type, LINK);
        if (payload != null) activity.getAttributes().putAttribute(TripPayload.ATTRIBUTE, payload);
        return activity;
    }

    private static void end(TripPayloadTracker tracker, double time, String type) {
        tracker.handleEvent(new ActivityEndEvent(time, PERSON, LINK, null, type, null));
    }

    @Test
    public void payloadFollowsTripsAcrossStageActivities() {
        TripPayloadTracker tracker = new TripPayloadTracker(population());

        end(tracker, 100, "depot");
        tracker.handleEvent(new PersonEntersVehicleEvent(100, PERSON, VEHICLE));
        end(tracker, 1_000, "car Energy charging interaction");
        end(tracker, 2_000, "dealer");
        end(tracker, 2_500, "resting interaction");
        end(tracker, 3_000, "yard");

        assertTrue(Double.isNaN(tracker.payloadAt(VEHICLE, 50)), "vor der ersten Fahrt: Fahrzeugtyp");
        assertEquals(20_000.0, tracker.payloadAt(VEHICLE, 100), 0.0);
        assertEquals(20_000.0, tracker.payloadAt(VEHICLE, 1_500), 0.0, "Ladestopp ändert nichts");
        assertEquals(5_000.0, tracker.payloadAt(VEHICLE, 2_000), 0.0);
        assertEquals(5_000.0, tracker.payloadAt(VEHICLE, 2_900), 0.0, "Ruhestopp ändert nichts");
        assertTrue(Double.isNaN(tracker.payloadAt(VEHICLE, 3_500)), "ohne Attribut: Fahrzeugtyp");
        // Abfrage für eine frühere Zeit nach späteren Events (verzögerte Verbrauchsberechnung)
        assertEquals(20_000.0, tracker.payloadAt(VEHICLE, 1_999), 0.0);
    }

    @Test
    public void unknownVehicleAndMismatchFallBackToVehicleType() {
        TripPayloadTracker tracker = new TripPayloadTracker(population());
        assertTrue(Double.isNaN(tracker.payloadAt(VEHICLE, 100)));

        tracker.handleEvent(new PersonEntersVehicleEvent(0, PERSON, VEHICLE));
        end(tracker, 100, "work"); // passt nicht zur ersten Hauptaktivität "depot"
        assertTrue(Double.isNaN(tracker.payloadAt(VEHICLE, 200)));
    }

    @Test
    public void resetStartsNewIteration() {
        TripPayloadTracker tracker = new TripPayloadTracker(population());
        tracker.handleEvent(new PersonEntersVehicleEvent(100, PERSON, VEHICLE));
        end(tracker, 100, "depot");
        end(tracker, 2_000, "dealer");

        tracker.reset(1);
        assertTrue(Double.isNaN(tracker.payloadAt(VEHICLE, 2_500)));
        tracker.handleEvent(new PersonEntersVehicleEvent(100, PERSON, VEHICLE));
        end(tracker, 100, "depot"); // zählt wieder ab der ersten Aktivität
        assertEquals(20_000.0, tracker.payloadAt(VEHICLE, 200), 0.0);
    }

    @Test
    public void invalidAttributeIsRejected() {
        AttributesImpl attributes = new AttributesImpl();
        assertTrue(Double.isNaN(TripPayload.of(attributes)));
        attributes.putAttribute(TripPayload.ATTRIBUTE, -1.0);
        assertThrows(IllegalArgumentException.class, () -> TripPayload.of(attributes));
        attributes.putAttribute(TripPayload.ATTRIBUTE, "12000");
        assertThrows(IllegalArgumentException.class, () -> TripPayload.of(attributes));
    }
}
