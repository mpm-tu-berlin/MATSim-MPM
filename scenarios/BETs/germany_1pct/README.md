# Beispiel: 1 % E-Lkw auf dem Deutschlandnetz

Lauffähiger Ausgangspunkt für eigene Szenarien: 9.949 Fahrten von E-Lkw im Fernverkehr auf dem
Standardnetz (max. 200 m Linklänge, Höhen, OSM-Stand 01.01.2026).

**Flotte, Geschwindigkeiten und Nachfrage sind Platzhalter.** Das Beispiel zeigt, dass alles zusammenläuft.
Die Ergebnisse sind nicht kalibriert.

## Starten

Java 17 oder neuer, aus dem Wurzelordner des Repos (nur dort wird `calibration_params.properties` gefunden):

```sh
./mvnw clean package -DskipTests        # Windows: mvnw.cmd
java -Xmx16g -Dmpm.resistanceDebugCsv=off -jar matsim-example-project-0.0.1-SNAPSHOT.jar scenarios/BETs/germany_1pct/config.xml
```

- **Ergebnisse:** `output/BETs/germany_1pct`. Ein vorhandener Ordner wird beim Start gelöscht.
- **Dauer:** rund 13 Minuten auf einem Rechner mit 64 logischen Kernen, davon 1 Minute Routenberechnung.
  Die Ergebnisse belegen etwa 5 GB.
- **Threads:** `numberOfThreads` unter `global` steht auf 32 und beschleunigt die Routenberechnung. Auf kleineren Rechnern
  auf die Zahl der logischen Kerne senken.
- **`-Dmpm.resistanceDebugCsv=off`:** unterdrückt eine Debug-Datei mit einer Zeile je Lkw und Link, die bei
  großen Flotten sehr groß wird.
- **`lastIteration`:** steht auf 0, also ein Durchlauf ohne Umplanung. Für Szenarien mit Umplanung erhöhen.

## Dateien

| Datei | Inhalt |
|---|---|
| `config.xml` | Einstellungen, verweist auf das Netz unter `python/network-generation/data` |
| `plans.xml.gz` | eine Fahrt je Lkw, Abfahrten über 13 Tage verteilt |
| `vehicles.xml.gz` | ein Fahrzeugtyp für alle Lkw: 600 kWh, 19,3 t Zuladung, 85 km/h, Start mit voller Batterie |
| `chargers.xml` | 585 Standorte mit je 100 Ladepunkten à 720 kW, praktisch ohne Warteschlangen |

Alle Koordinaten sind in EPSG:4839.

## Selbst ersetzen

1. **Flotte:** Parameter stehen in der [Startvorlage](../vehicles_template/README.md). Je Batterie, Beladung oder
   Geschwindigkeit einen eigenen `vehicleType` anlegen. Die `id` des Fahrzeugs muss der Person entsprechen.
2. **Geschwindigkeiten im Netz:** `freespeed` ist noch das allgemeine Tempolimit, `speedFactor` fehlt. Beides
   ist in der Startvorlage erklärt. Im Netz heißt die OSM-Straßenklasse `type` und das Limit
   `allowed_speed` (in m/s, `none` als 130 km/h). Fehlt das Limit in OSM, steht dort ein Standardwert
   je Straßenklasse.
   `python/network-generation/apply_truck_speeds.py` schreibt beide Werte aus einer Tempotabelle je
   Straßenklasse und Limit in eine Kopie des Netzes.
3. **Nachfrage:** eigene Pläne für den gesamten Lkw-Verkehr.
4. **Lader:** Standorte, Leistung und Zahl der Ladepunkte. Der Router kennt nur die Typen `DC_fast` (45-min-Pause)
   und `DC_slow` (11-h-Ruhe). Beide müssen vorkommen, sonst bricht er ab. Jeder Standort steht deshalb zweimal in der Datei.
5. **Zähldaten:** für die Kalibrierung der Verkehrsmengen, nicht im Repo enthalten.
   `python/calibration` kalibriert nur den Energieverbrauch.

Pläne und Lader aus einem anderen Netz oder Koordinatensystem überträgt dieses Skript:

```sh
python scripts/prepare_germany_example.py --help
```

Ohne Argumente erzeugt es die Dateien in diesem Ordner neu (außer `config.xml`). Es braucht `numpy`, `scipy` und `pyproj`.

## Hinweise

- **Rechenzeit:** Der Router begrenzt `freespeed` intern auf den schnellsten Lkw der Flotte. Ein einzelnes Fahrzeug mit sehr
  hoher oder fehlender `maximumVelocity` macht die Routenberechnung für alle mehrfach langsamer.
- **Simulationsende:** `endTime` steht auf 384 h. Fahrten, die dann noch laufen, werden abgebrochen.
- **Nicht im Modell:** Wind, Gierwinkel, Temperatur und Regen. Luftdichte und Nebenverbrauch sind konstant.
- **Verbrauch und Ladeleistung:** Einschränkungen stehen in der [Startvorlage](../vehicles_template/README.md).
