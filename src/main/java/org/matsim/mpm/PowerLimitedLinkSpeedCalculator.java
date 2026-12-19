package org.matsim.mpm;

import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.mobsim.qsim.qnetsimengine.QVehicle;
import org.matsim.core.mobsim.qsim.qnetsimengine.linkspeedcalculator.LinkSpeedCalculator;
import org.matsim.mpm.discharging.CalibrationParams;
import org.matsim.mpm.discharging.TripPayload;
import org.matsim.utils.objectattributes.attributable.Attributes;
import org.matsim.vehicles.Vehicle;
import org.matsim.vehicles.VehicleType;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Begrenzt die Fahrgeschwindigkeit auf einem Link auf die Fahrzeug-Höchstgeschwindigkeit
 * und die physikalisch maximal erreichbare Leistungsgeschwindigkeit:
 *
 *   v_link = min(v_freespeed, v_vehicle_max, v_power_limited) * speedFactor
 *
 * speedFactor ist ein optionales Link-Attribut (Default 1.0), siehe {@link LinkSpeedFactor}.
 *
 * v_vehicle_max (maximumVelocity des VehicleType) muss hier selbst berücksichtigt
 * werden: Ein registrierter LinkSpeedCalculator ersetzt MATSims Standardberechnung
 * min(maximumVelocity, freespeed) vollständig.
 *
 * v_power_limited ist die stationaere Hoechstgeschwindigkeit, bei der die
 * verfuegbare mechanische Motorleistung (nach Antriebsstrangverlusten) gerade
 * ausreicht, um Roll-, Steigungswiderstand und Luftwiderstand zu ueberwinden.
 *
 * Gleichgewichtsbedingung bei konstanter Geschwindigkeit v auf einem Link
 * mit Laengsneigung g = (z_to - z_from) / L:
 *
 *   P_mech_max = fa * v^3  +  m * g * (cr * cos(theta) + grade) * v
 *
 * wobei:
 *   fa          = 0.5 * rho_Luft * CdA   [kg/m]
 *   P_mech_max  = maxMotorPowerW * tractionEfficiency   [W]
 *
 * Die kubische Gleichung   fa*v^3 + b*v - P = 0   wird mit Newton-Raphson
 * geloest (typisch 3-5 Iterationen).
 *
 * Fahrzeugparameter werden aus den VehicleType-Attributen gelesen (selbe
 * Attribute wie in MpmDischargingModule):
 *   mass, payload, cdXA, rollingC, maxMotorPowerW
 * Liefert der {@link TripPayload.Lookup} eine Zuladung fuer die aktuelle Fahrt,
 * ersetzt sie das payload des VehicleType.
 *
 * Der Kalibrierungsparameter tractionEfficiency aus CalibrationParams
 * skaliert die verfuegbare mechanische Leistung und ist damit direkt in
 * die leistungsbegrenzte Geschwindigkeit eingebunden.
 *
 * Rundungsausgleich: Die QSim rechnet je Link mit floor(L / v / dt) + 1 Zeitschritten.
 * Bei dt = 1 s und 200-m-Links werden so alle Tempi von 81 bis 89 km/h zu 80 km/h.
 * {@link #getMaximumVelocity} gibt deshalb nicht das Fahrtempo selbst zurück, sondern
 * ein Tempo, mit dem die QSim die gewünschte Schrittzahl trifft. Der Rest, der beim
 * Runden auf ganze Schritte bleibt, wird je Fahrzeug auf den nächsten Link übertragen.
 * Die Fahrzeit weicht dadurch insgesamt um höchstens einen halben Zeitschritt ab,
 * solange die Links länger sind als die Strecke eines halben Zeitschritts.
 * Das Fahrtempo ohne Ausgleich liefert {@link #drivingSpeed}.
 */
public final class PowerLimitedLinkSpeedCalculator implements LinkSpeedCalculator {

    private static final double G = 9.81;          // Erdbeschleunigung [m/s²]
    private static final double MAX_GRADE = 0.15;  // Maximale beruecksichtigte Steigung [-]

    private final CalibrationParams calib;
    private final double timeStepSize;
    private final TripPayload.Lookup tripPayload;

    /** Stand des Rundungsausgleichs eines Fahrzeugs. */
    private static final class Carry {
        Id<Link> link;      // Link der letzten Berechnung
        double speed;       // dafür zurückgegebenes Tempo
        double excessSteps; // bisher zu viel gefahrene Zeit in Zeitschritten (negativ: zu wenig)
    }

    // Die QSim ruft aus mehreren Threads auf, ein Fahrzeug aber nie gleichzeitig.
    private final Map<Id<Vehicle>, Carry> carries = new ConcurrentHashMap<>();

    /** @param timeStepSize Zeitschritt der QSim in Sekunden (qsim.timeStepSize) */
    public PowerLimitedLinkSpeedCalculator(CalibrationParams calib, double timeStepSize) {
        this(calib, timeStepSize, TripPayload.Lookup.NONE);
    }

    /**
     * @param timeStepSize Zeitschritt der QSim in Sekunden (qsim.timeStepSize)
     * @param tripPayload  Zuladung der aktuellen Fahrt je Fahrzeug; NaN = payload des VehicleType
     */
    public PowerLimitedLinkSpeedCalculator(CalibrationParams calib, double timeStepSize,
                                           TripPayload.Lookup tripPayload) {
        if (!(timeStepSize > 0.0)) {
            throw new IllegalArgumentException("timeStepSize muss positiv sein, ist aber: " + timeStepSize);
        }
        this.calib = calib;
        this.timeStepSize = timeStepSize;
        this.tripPayload = tripPayload;
    }

    /**
     * Tempo für die QSim: das Fahrtempo aus {@link #drivingSpeed}, so verschoben, dass die
     * QSim auf die Schrittzahl mit dem kleinsten aufgelaufenen Rundungsfehler kommt.
     */
    @Override
    public double getMaximumVelocity(QVehicle vehicle, Link link, double time) {
        double speed = drivingSpeed(vehicle, link, time);
        double length = link.getLength();
        if (!(speed > 0.0) || !(length > 0.0)) return speed;

        Carry carry = carries.computeIfAbsent(vehicle.getId(), id -> new Carry());
        // Die QSim fragt je Linkeinfahrt einmal; weitere Aufrufe auf demselben Link
        // (z. B. für Snapshots) dürfen den Übertrag nicht noch einmal verändern.
        if (link.getId().equals(carry.link)) return carry.speed;

        double exactSteps = length / speed / timeStepSize;
        long steps = Math.max(1, Math.round(exactSteps - carry.excessSteps));
        carry.excessSteps += steps - exactSteps;
        carry.link = link.getId();
        // floor(L / v / dt) + 1 = steps gilt für jedes v mit L / v / dt in [steps - 1, steps); Mitte wählen
        carry.speed = length / ((steps - 0.5) * timeStepSize);
        return carry.speed;
    }

    /** Fahrtempo auf dem Link: min(freespeed, maximumVelocity, Leistungsgrenze) * speedFactor. */
    public double drivingSpeed(QVehicle vehicle, Link link, double time) {
        return freeDrivingSpeed(vehicle, link, time) * LinkSpeedFactor.of(link);
    }

    /**
     * Fahrtempo eines Fahrzeugs dieses Typs auf dem Link, wie in der QSim, aber ohne Rundungsausgleich:
     * fuer die Planung im Router.
     * @param payloadKg Zuladung [kg]; NaN = payload des VehicleType
     */
    public double drivingSpeed(VehicleType type, Link link, double time, double payloadKg) {
        return freeDrivingSpeed(type, type.getMaximumVelocity(), link, time, payloadKg) * LinkSpeedFactor.of(link);
    }

    /** Tempo bei freier Fahrt, ohne den Zeitfaktor des Links. */
    private double freeDrivingSpeed(QVehicle vehicle, Link link, double time) {
        return freeDrivingSpeed(vehicle.getVehicle().getType(), vehicle.getMaximumVelocity(), link, time,
                tripPayload.payloadAt(vehicle.getId(), time));
    }

    private double freeDrivingSpeed(VehicleType type, double vehicleMax, Link link, double time, double tripPayloadKg) {
        double speedLimit = Math.min(link.getFreespeed(time), vehicleMax);

        // --- Fahrzeugparameter aus VehicleType-Attributen ---
        Attributes attrs = type.getEngineInformation().getAttributes();
        double mass           = attrOrDefault(attrs, "mass",           12_000.0);
        double payload        = tripPayloadKg;
        if (Double.isNaN(payload)) {
            payload           = attrOrDefault(attrs, "payload",             0.0);
        }
        // cdXA/rollingC: kalibrierter Wert hat Vorrang, sonst Fahrzeugwert aus vehicles.xml.
        double cdXA           = Double.isFinite(calib.cdXA)
                ? calib.cdXA : attrOrDefault(attrs, "cdXA", 5.5);
        double rollingC       = Double.isFinite(calib.rollingC)
                ? calib.rollingC : attrOrDefault(attrs, "rollingC", 0.01);
        double maxMotorPowerW = attrOrDefault(attrs, "maxMotorPowerW", 400_000.0);

        double mSum     = mass + payload;
        // Lastabhaengiges c_r und Luftdichte identisch zum Verbrauchsmodell
        // (MpmDischargingModule), damit beide dieselbe Gleichgewichts-
        // geschwindigkeit liefern; beta=1.0 (Default) = bisheriges Verhalten.
        rollingC = org.matsim.mpm.discharging.MpmDynamicBetDriveEnergyConsumption
                .effectiveRollingC(rollingC, mSum, calib.rollingRefMassKg, calib.rollingLoadExponent);
        double fa       = 0.5 * calib.airDensity * cdXA;                // aerodyn. Koeffizient [kg/m]
        double pMechMax = maxMotorPowerW * calib.tractionEfficiency;   // max. mech. Leistung [W]

        // --- Steigung: sin(α) ≈ Δh / L (Kleinwinkelnaeherung, wie im Verbrauchsmodell) ---
        double grade         = computeGrade(link);
        // Rollwiderstand wirkt mit der Normalkraft m*g*cos(theta); grade = sin(theta)
        // => cos(theta) = sqrt(1 - grade^2). Identisch zum Verbrauchsmodell
        // (MpmDynamicBetDriveEnergyConsumption), damit beide Klassen dieselbe
        // Gleichgewichtsgeschwindigkeit liefern.
        double cosGrade      = Math.sqrt(1.0 - grade * grade);
        double totalResistC  = rollingC * cosGrade + grade;  // effektiver Gesamtwiderstandsbeiwert

        // Bergab ohne positiven Kraftbedarf: Motorleistung ist nicht limitierend
        if (totalResistC <= 0.0) {
            return speedLimit;
        }

        // --- v_power_limited loesen: fa*v³ + mSum*G*totalResistC*v - pMechMax = 0 ---
        double vPowerLimited = solveMaxSpeed(fa, mSum * G * totalResistC, pMechMax);
        return Math.min(speedLimit, vPowerLimited);
    }

    /**
     * Loest fa*v³ + b*v − P = 0 nach v > 0 mittels Newton-Raphson.
     *
     * Startwert: aerodynamisch dominierter Term (kubische Wurzel), konvergiert
     * in 3–5 Iterationen fuer alle physikalisch sinnvollen Eingaben (fa, b, P > 0).
     *
     * @param fa  aerodynamischer Koeffizient [kg/m]
     * @param b   linearer Widerstandsterm = mSum * G * totalResistC [N/(m/s)]
     * @param p   verfuegbare mechanische Leistung [W]
     * @return maximale Gleichgewichtsgeschwindigkeit [m/s]
     */
    private static double solveMaxSpeed(double fa, double b, double p) {
        double v = Math.cbrt(p / fa);  // Startwert
        for (int i = 0; i < 50; i++) {
            double f  = fa * v * v * v + b * v - p;
            double df = 3.0 * fa * v * v + b;
            double dv = f / df;
            v -= dv;
            if (Math.abs(dv) < 1e-4) break;  // Konvergenz: < 0.1 mm/s
        }
        return Math.max(v, 0.0);
    }

    /** Berechnet die Laengsneigung des Links (sin α ≈ Δh / L), begrenzt auf ±MAX_GRADE. */
    private static double computeGrade(Link link) {
        double len = link.getLength();
        if (!(len > 0)) return 0.0;
        double zFrom = safeZ(link.getFromNode());
        double zTo   = safeZ(link.getToNode());
        if (!Double.isFinite(zFrom) || !Double.isFinite(zTo)) return 0.0;
        double grade = (zTo - zFrom) / len;
        if (grade >  MAX_GRADE) return  MAX_GRADE;
        if (grade < -MAX_GRADE) return -MAX_GRADE;
        return grade;
    }

    private static double safeZ(Node n) {
        if (n == null) return Double.NaN;
        Coord c = n.getCoord();
        if (c == null || !c.hasZ()) return Double.NaN; // getZ() wirft ohne z
        double z = c.getZ();
        return Double.isFinite(z) ? z : Double.NaN;
    }

    private static double attrOrDefault(Attributes attrs, String name, double defaultValue) {
        Object val = attrs.getAttribute(name);
        if (val instanceof Number) return ((Number) val).doubleValue();
        return defaultValue;
    }
}
