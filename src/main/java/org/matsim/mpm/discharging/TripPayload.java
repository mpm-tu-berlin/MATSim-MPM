package org.matsim.mpm.discharging;

import org.matsim.api.core.v01.Id;
import org.matsim.utils.objectattributes.attributable.Attributes;
import org.matsim.vehicles.Vehicle;

/**
 * Zuladung je Fahrt: optionales Attribut {@value #ATTRIBUTE} [kg] an der Aktivität, von der eine
 * Fahrt startet. Es gilt für die ganze Fahrt bis zur nächsten Hauptaktivität, auch über Lade- und
 * Ruhestopps hinweg. Fehlt das Attribut, gilt die Zuladung des Fahrzeugtyps.
 *
 * Bewusst an der Aktivität und nicht am Leg: Beim Routen ersetzt MATSim die Legs einer Fahrt,
 * die Attribute der Startaktivität reicht es dagegen als Trip-Attribute an den Router weiter.
 */
public final class TripPayload {

    public static final String ATTRIBUTE = "payload";

    private TripPayload() {
    }

    /** Zuladung [kg] aus den Attributen einer Aktivität; NaN, wenn nicht gesetzt. */
    public static double of(Attributes attributes) {
        Object value = attributes == null ? null : attributes.getAttribute(ATTRIBUTE);
        if (value == null) return Double.NaN;
        if (value instanceof Number number) {
            double payload = number.doubleValue();
            if (payload >= 0.0 && Double.isFinite(payload)) return payload;
        }
        throw new IllegalArgumentException("Attribut " + ATTRIBUTE
                + " muss eine Zahl >= 0 (kg) vom Typ java.lang.Double sein, ist aber: " + value);
    }

    /** Liefert die Zuladung eines Fahrzeugs zu einem Zeitpunkt; NaN = Zuladung des Fahrzeugtyps. */
    @FunctionalInterface
    public interface Lookup {
        Lookup NONE = (vehicleId, time) -> Double.NaN;

        double payloadAt(Id<Vehicle> vehicleId, double time);
    }
}
