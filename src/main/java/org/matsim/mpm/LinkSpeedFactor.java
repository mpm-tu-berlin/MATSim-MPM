package org.matsim.mpm;

import org.matsim.api.core.v01.network.Link;

/**
 * Optionales Link-Attribut {@value #ATTRIBUTE}: Verhältnis des mittleren Fahrtempos
 * (mit Stau und kurzem Stand) zum Tempo bei freier Fahrt, Wertebereich (0, 1].
 *
 * Der Faktor verlängert die Fahrzeit in QSim und Router sowie die Laufzeit der
 * Nebenverbraucher. Die Fahrwiderstände rechnen weiter mit dem Tempo ohne Faktor.
 * Fehlt das Attribut, gilt 1.0.
 */
public final class LinkSpeedFactor {

    public static final String ATTRIBUTE = "speedFactor";

    private LinkSpeedFactor() {
    }

    public static double of(Link link) {
        Object value = link.getAttributes().getAttribute(ATTRIBUTE);
        if (value == null) return 1.0;
        if (value instanceof Number number) {
            double factor = number.doubleValue();
            if (factor > 0.0 && factor <= 1.0) return factor;
        }
        throw new IllegalArgumentException("Link " + link.getId() + ": Attribut " + ATTRIBUTE
                + " muss eine Zahl in (0, 1] sein, ist aber: " + value);
    }
}
