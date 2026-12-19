# Startvorlage für BET-Fahrzeuge

`BET_vehicles.xml` enthält einen batterieelektrischen Sattelzug (VECTO-Gruppe 5). In der Config unter
`vehicles` → `vehiclesFile` eintragen.

## Selbst festlegen

| Parameter | Hinweis |
|---|---|
| `payload` | Zuladung in kg. Die Vorlage steht auf 0 (Leerfahrt). Gilt für alle Fahrten ohne eigene Angabe, siehe [Zuladung je Fahrt](#zuladung-je-fahrt). |
| `energyCapacityInKWhOrLiters` | Batteriekapazität in kWh. 279 ist nur ein Startwert und für den Fernverkehr knapp. |
| `maximumVelocity` | Startwert 22,22 m/s (80 km/h). Konstant 80 km/h unterschätzt die reale Geschwindigkeit und damit den Luftwiderstand. Gemessene Werte kommen aus der separaten Übergabe zu den Geschwindigkeiten. Für unterschiedlich schnelle Lkw je Geschwindigkeit einen eigenen `vehicleType` anlegen. |
| `vehicle id` | Ein Eintrag pro Lkw, gleiche ID wie die Person in der Plans-Datei. |

`mass`, `maxMotorPowerW`, `cdXA` und `rollingC` können zunächst so bleiben.

## Zuladung je Fahrt

Ändert sich die Zuladung unterwegs (z. B. Autotransporter, die bei Händlern abladen), steht sie in der Plans-Datei
als Attribut `payload` (kg) an der Aktivität, von der die Fahrt startet:

```xml
<activity type="depot" link="..." end_time="07:30:00">
	<attributes>
		<attribute name="payload" class="java.lang.Double">16000.0</attribute>
	</attributes>
</activity>
<leg mode="car"/>
<activity type="dealer" link="..." end_time="10:00:00">
	<attributes>
		<attribute name="payload" class="java.lang.Double">6000.0</attribute>
	</attributes>
</activity>
```

- Der Wert gilt für die ganze Fahrt bis zur nächsten Aktivität, auch über Lade- und Ruhestopps hinweg.
- Ohne Attribut gilt das `payload` des Fahrzeugtyps. Dabei wird der Wert der vorigen Fahrt **nicht**
  übernommen, deshalb jede Aktivität mit abweichender Zuladung beschriften.
- Das Attribut gehört an die Aktivität, nicht ans Leg: Beim Routen ersetzt MATSim die Legs, Leg-Attribute gehen
  dabei verloren.
- Die Zuladung wirkt auf Verbrauch (Masse, Trägheit, lastabhängiger Rollwiderstand), auf das Tempo am Berg und auf
  die Ladeplanung des Routers. Ein Fahrzeug, eine Batterie: Der Ladestand läuft über alle Fahrten weiter.
- Der Luftwiderstand (`cdXA`) bleibt je Fahrzeugtyp fest.

## Kalibrierung

`calibration_params.properties` liegt im Wurzelordner des Repos und wird automatisch geladen, wenn die
Simulation von dort gestartet wird. Sie enthält vor allem die Wirkungsgrade des Antriebs und gilt für alle
Fahrzeuge eines Laufs. `cdXA` und `rollingC` stehen in beiden Dateien, dabei gewinnt die Properties-Datei.

## Verbrauch und Reisezeit

Das Verbrauchsmodell übernimmt die Reisezeit nicht aus der QSim, sondern berechnet die Fahrzeit je Link selbst
aus Linklänge und physikalisch erreichbarer Geschwindigkeit.

- **Vorteil:** Die QSim rundet Fahrzeiten auf ganze Zeitschritte. Auf einem 200-m-Link bei 80 km/h (9 s) macht
  eine Sekunde bereits 11 % aus. Dieser Fehler gelangt so nicht in den Verbrauch, und 1-s-Zeitschritte
  reichen auch bei kurzen Links aus.
- **Grenze:** Stau in der QSim verlängert die Reisezeit, ändert aber den Verbrauch nicht.
- **Halt und Anfahren:** Vor jedem Halt (Aktivität, Lade- oder Ruhestopp) bremst der Lkw auf dem letzten Link auf 0
  und rekuperiert die Bremsenergie. Danach fährt er aus dem Stand an. Bei 40 t und 85 km/h kostet ein Halt
  netto rund 1,5 kWh.
- **Ladestand über mehrere Fahrten:** Der Router plant jede Fahrt mit dem geplanten Ladestand bei Ankunft der
  vorigen Fahrt (Leg-Attribut `plannedArrivalSoc` in den Output-Plänen), nicht mit `initialSoc`. Laden an
  Hauptaktivitäten (z. B. über Nacht im Depot) ist nicht modelliert.
- **Lenk- und Ruhezeiten:** Der Router plant nach 4,5 h Lenkzeit eine Pause von 45 min und nach 9 h
  Tageslenkzeit eine Ruhezeit von 11 h ein, je nachdem, was zuerst erreicht ist (vereinfacht nach EU 561/2006:
  ohne 10-h-Tage, geteilte Pausen und Wochenruhezeit).
- **Lenkzeit über mehrere Fahrten:** Beide Lenkzeiten laufen über die Fahrten weiter.
  Ein geplanter Aufenthalt an einer Aktivität von mindestens 45 min zählt als Pause, von mindestens 9 h als
  Ruhezeit. Kürzere Aufenthalte wie Be- und Entladen unterbrechen die Lenkzeit nicht. Kommt der Lkw später an
  als die Endzeit der Aktivität, fährt er sofort weiter, der Aufenthalt zählt dann als 0. Der Router plant die
  Verspätung für die folgenden Fahrten mit, z. B. nach einer eingefügten Ruhezeit.
- **Ohne Laden rechnen:** Mit `<param name="charging" value="false"/>` im Modul `mpmRouting` plant der Router
  keine Ladestopps. Pausen und Ruhezeiten macht der Lkw auf der Route oder an einem Rastplatz. Damit der Akku
  in der QSim nicht leerläuft, eine große Kapazität setzen (z. B. 50000 kWh, `initialSoc` 0.5). Die Kapazität
  ändert den Verbrauch nicht, die Masse kommt nur aus `mass`.

## Geschwindigkeiten im Netz

Ein Lkw fährt höchstens `min(maximumVelocity, freespeed)`, am Berg begrenzt zusätzlich die Motorleistung.
Typische Zeitverluste (Verkehr, Baustellen, kurzer Stand) kommen über das optionale Link-Attribut `speedFactor` dazu:

```xml
<link id="..." freespeed="25.0" ...>
	<attributes>
		<attribute name="speedFactor" class="java.lang.Double">0.9</attribute>
	</attributes>
</link>
```

- **`freespeed`:** Tempo bei freier Fahrt. Auf freien Autobahnen mindestens 25 m/s (90 km/h), damit dort die
  `maximumVelocity` des Lkw zählt. Auf den übrigen Straßen das typische Lkw-Tempo.
- **`speedFactor`:** Fahrtempo mit Zeitverlusten geteilt durch das Tempo bei freier Fahrt, größer als 0 und höchstens 1.
  Er verlängert die Fahrzeit in QSim und Router (auch für die 4,5-h-Pause) und die Laufzeit der Nebenverbraucher.
  Die Fahrwiderstände rechnen weiter mit dem Tempo ohne Faktor. Ohne Attribut gilt 1.
- Wer `speedFactor` nutzt, darf die Zeitverluste nicht zusätzlich in `freespeed` einrechnen.

## Laden (Platzhalter)

Empfehlung für den Anfang: konstant 720 kW. Die Leistung steht in der Lader-Datei, nicht hier:

```xml
<charger id="1" link="..." type="DC_fast" plug_power="720.0" plug_count="4"/>
```

Detaillierte Ladekurven folgen später.

## Bekannte Einschränkungen

- **Verbrauch eher zu hoch:** Das Modell ist auf VECTO-Deklarationswerte kalibriert. Im Vergleich mit realen
  Messfahrten lag der Verbrauch deutlich zu hoch. Reichweiten fallen also eher zu kurz aus, der Ladebedarf eher zu hoch.
- **Ladeleistung auf 1C begrenzt:** Ein Lkw lädt höchstens mit seiner Kapazität in kW, bei 279 kWh also mit
  279 kW. Der Router plant die Ladedauer mit dieser Leistung, `min(plug_power, 1C)`.
