# Beispiel: 1 % E-Lkw mit gemessenen Lkw-Tempi (HoLa)

Wie [`germany_1pct`](../germany_1pct/README.md), aber mit Geschwindigkeiten aus Messungen:

- **Netz:** `python/network-generation/data/germany_network_200m_V8_osm20260101_clean_lkw_tempi.xml.gz`.
  Gleiche Knoten, Links und Höhen wie das Standardnetz. `freespeed` und `speedFactor` stammen aus
  Fahrten von 11 E-Lkw im Projekt HoLa (598.000 km).
- **Flotte:** `vehicles.xml.gz`. Jeder Lkw hat sein eigenes Tempo bei freier Fahrt (`maximumVelocity`),
  gezogen aus der Verteilung von 35 gemessenen Lkw.
- **Nachfrage und Lader:** unverändert aus `germany_1pct` (`plans.xml.gz`, `chargers.xml`).

**Alle Werte sind vorläufig** (Stand 04.12.2026), weitere Lkw werden noch eingerechnet. Batterie, Beladung
und Nachfrage sind weiter Platzhalter. Die Ergebnisse sind nicht kalibriert.

## Starten

Aus dem Wurzelordner des Repos, wie bei `germany_1pct`:

```sh
java -Xmx16g -Dmpm.resistanceDebugCsv=off -jar matsim-example-project-0.0.1-SNAPSHOT.jar scenarios/BETs/germany_1pct_hola/config.xml
```

Ergebnisse: `output/BETs/germany_1pct_hola`, rund 13 Minuten, etwa 5 GB.

## Zwei Tempi je Link

- **`freespeed`:** Tempo beim Rollen. Ein Lkw fährt höchstens `min(maximumVelocity, freespeed)`.
  Damit rechnen die Fahrwiderstände.
- **`speedFactor`:** Fahrtempo geteilt durch Tempo beim Rollen. Der Faktor bildet den Zeitverlust
  durch Stau, Baustellen und kurzen Stand ab und verlängert nur die Fahrzeit (auch für Pausen und
  Ladeplanung) und die Laufzeit der Nebenverbraucher.

Auf Autobahnen mit Limit ab 100 km/h oder ohne Limit ist `freespeed` 90 km/h. Dort gilt also das Tempo
des einzelnen Lkw. Der Faktor ist dort Fahrtempo geteilt durch 86 km/h, das mittlere Tempo der gemessenen
Lkw bei freier Fahrt.

## Geschwindigkeiten im Netz

Das Limit ist das Attribut `allowed_speed` des Links. Zeilen unter 100 km Netzlänge sind weggelassen.

| Straßenklasse | Limit im Netz in km/h | Netzlänge in km | `freespeed` in km/h | `speedFactor` | Fahrtempo in km/h |
|---|---|---|---|---|---|
| Autobahn (`motorway`) | 130 | 20.834 | 90,0 | 0,947 | Wunschtempo × Faktor |
| Autobahn (`motorway`) | 120 | 2.850 | 90,0 | 0,911 | Wunschtempo × Faktor |
| Autobahn (`motorway`) | 100 | 1.722 | 90,0 | 0,847 | Wunschtempo × Faktor |
| Autobahn (`motorway`) | 80 | 940 | 75,4 | 0,847 | 63,9 |
| Autobahn (`motorway`) | 60 | 166 | 63,0 | 0,815 | 51,3 |
| autobahnähnlich (`trunk`) | 130 | 754 | 83,1 | 0,978 | 81,3 |
| autobahnähnlich (`trunk`) | 120 | 1.181 | 81,2 | 0,947 | 76,9 |
| autobahnähnlich (`trunk`) | 100 | 5.118 | 73,5 | 0,958 | 70,4 |
| autobahnähnlich (`trunk`) | 80 | 868 | 67,3 | 0,866 | 58,3 |
| autobahnähnlich (`trunk`) | 70 | 534 | 63,6 | 0,816 | 51,9 |
| autobahnähnlich (`trunk`) | 60 | 210 | 60,0 | 0,888 | 53,3 |
| autobahnähnlich (`trunk`) | 50 | 171 | 55,9 | 0,819 | 45,8 |
| Bundesstraße (`primary`) | 100 | 39.248 | 65,1 | 0,983 | 64,0 |
| Bundesstraße (`primary`) | 80 | 2.645 | 63,2 | 0,906 | 57,3 |
| Bundesstraße (`primary`) | 70 | 11.548 | 58,6 | 0,754 | 44,2 |
| Bundesstraße (`primary`) | 60 | 1.500 | 47,7 | 0,776 | 37,0 |
| Bundesstraße (`primary`) | 50 | 15.527 | 41,5 | 0,690 | 28,6 |
| Bundesstraße (`primary`) | 40 | 149 | 40,0 | 0,755 | 30,2 |
| Bundesstraße (`primary`) | 30 | 687 | 30,0 | 0,755 | 22,6 |
| Autobahnrampe (`motorway_link`) | 130 | 726 | 53,4 | 0,748 | 39,9 |
| Autobahnrampe (`motorway_link`) | 120 | 121 | 70,6 | 0,749 | 52,9 |
| Autobahnrampe (`motorway_link`) | 100 | 417 | 72,6 | 0,671 | 48,7 |
| Autobahnrampe (`motorway_link`) | 80 | 373 | 67,5 | 0,835 | 56,4 |
| Autobahnrampe (`motorway_link`) | 60 | 2.711 | 57,4 | 0,810 | 46,5 |
| Rampe (`trunk_link`) | 100 | 247 | 62,8 | 0,826 | 51,9 |
| Rampe (`trunk_link`) | 70 | 104 | 49,8 | 0,738 | 36,8 |
| Rampe (`trunk_link`) | 50 | 1.171 | 37,5 | 0,692 | 25,9 |
| Rampe (`primary_link`) | 100 | 156 | 32,8 | 0,660 | 21,6 |
| Rampe (`primary_link`) | 50 | 749 | 32,8 | 0,660 | 21,6 |

- **130 km/h im Netz** steht für "kein Limit" und für "Limit 130", beides ist im Netz nicht unterscheidbar.
  Die Werte sind aus beiden Messreihen nach Strecke gewichtet zusammengefasst.
- **Fehlt das Limit in OSM**, steht im Netz ein Standardwert je Straßenklasse (Autobahn 130, Rampe einer
  Autobahn 60, `trunk` und `primary` 100, sonst 50). Der Link wird dann wie ein Link mit diesem Limit behandelt.
- **Wendelinks** an Grenze und Straßenenden haben keinen `speedFactor` und behalten 30 km/h.

Das Netz wurde so erzeugt (die beiden Tabellen sind nicht Teil des Repos):

```sh
cd python/network-generation
python apply_truck_speeds.py data/germany_network_200m_V8_osm20260101_clean.xml.gz \
    --by-class-limit tempo_je_highway_maxspeed.csv --by-class tempo_je_highway.csv \
    --out data/germany_network_200m_V8_osm20260101_clean_lkw_tempi.xml.gz
```

Nach jeder Änderung am Standardnetz muss es neu erzeugt werden.

## Tempo bei freier Fahrt in der Flotte

Ein Fahrzeugtyp je Tempo (`BET_G5_83kmh` usw.), sonst wie in `germany_1pct`: 600 kWh, 19,3 t Zuladung,
407 kW. Das Tempo hängt nicht von der Beladung ab. Mittel der Flotte: 85,4 km/h.

| Tempo bei freier Fahrt in km/h | Lkw | Anteil |
|---|---|---|
| 77 | 2 | 0,0 % |
| 79 | 8 | 0,1 % |
| 80 | 13 | 0,1 % |
| 81 | 67 | 0,7 % |
| 82 | 279 | 2,8 % |
| 83 | 1.385 | 13,9 % |
| 84 | 2.228 | 22,4 % |
| 85 | 1.769 | 17,8 % |
| 86 | 1.254 | 12,6 % |
| 87 | 1.094 | 11,0 % |
| 88 | 895 | 9,0 % |
| 89 | 616 | 6,2 % |
| 90 | 339 | 3,4 % |

## Vergleich mit den Messwerten

Lauf vom 18.12.2026 mit diesem Netz und derselben Tempoverteilung, aber gemischten Beladungen (0 bis 24 t)
und Leistungen (300 bis 450 kW). Mit der Flotte dieses Ordners wurde der Vergleich noch nicht wiederholt.

| Größe | Modell | Messung |
|---|---|---|
| Fahrtempo Autobahn | 78,0 km/h | 80,1 km/h |
| Fahrtempo `trunk` | 68,7 km/h | 71,9 km/h |
| Fahrtempo `primary` | 48,4 km/h | 45,6 km/h |
| Fahrtempo im ganzen Netz | 73,7 km/h | 75,1 km/h |
| Anteil der Strecke auf der Autobahn | 88,0 % | 88,2 % |
| Autobahnstrecke mit 75 km/h oder mehr (Tempo beim Rollen) | 96,2 % | 92,8 % |
| Autobahnstrecke unter 60 km/h (Tempo beim Rollen) | 1,5 % | 2,2 % |

- **Autobahn 2 bis 3 % zu langsam:** Die gemessenen Tempi enthalten schon, dass Lkw bergauf langsamer
  werden. Das Modell bremst sie über die Leistungsgrenze ein zweites Mal (rund 5 % der Strecke).
  Wer das Fahrtempo genau treffen will, zieht den `speedFactor` je Straßenklasse nach
  (Messwert geteilt durch Modellwert).
- **Keine Streuung:** Der `speedFactor` verteilt den Stau gleichmäßig. Einzelne langsame Abschnitte und
  Staus zu bestimmten Tageszeiten entstehen nicht.
- **Verbrauch:** nicht mit Messwerten verglichen.

## QSim-Einstellungen

Wie in `germany_1pct`: `linkDynamics=PassingQ` und `flowCapacityFactor=100`. Schnellere Lkw überholen
langsamere, und Stau entsteht nicht aus dem Fahrzeugfluss, weil er schon im `speedFactor` steckt.
