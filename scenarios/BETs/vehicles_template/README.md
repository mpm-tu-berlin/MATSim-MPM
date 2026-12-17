# Startvorlage für BET-Fahrzeuge

`BET_vehicles.xml` enthält einen batterieelektrischen Sattelzug (VECTO-Gruppe 5). In der Config unter
`vehicles` → `vehiclesFile` eintragen.

## Selbst festlegen

| Parameter | Hinweis |
|---|---|
| `payload` | Zuladung in kg. Die Vorlage steht auf 0 (Leerfahrt). Pro Beladung einen eigenen `vehicleType` anlegen. |
| `energyCapacityInKWhOrLiters` | Batteriekapazität in kWh. 279 ist nur ein Startwert und für den Fernverkehr knapp. |
| `maximumVelocity` | Startwert 22,22 m/s (80 km/h). Konstant 80 km/h unterschätzt die reale Geschwindigkeit und damit den Luftwiderstand. Ein gemessenes Geschwindigkeitsprofil kann bei Bedarf nachgereicht werden. |
| `vehicle id` | Ein Eintrag pro Lkw, gleiche ID wie die Person in der Plans-Datei. |

`mass`, `maxMotorPowerW`, `cdXA` und `rollingC` können zunächst so bleiben.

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
- **Grenze:** Stau verlängert die Reisezeit, ändert aber den Verbrauch nicht.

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
  279 kW. Der Router plant trotzdem mit `plug_power`, die geplanten Ladestopps sind dann zu kurz.
- **`maximumVelocity` wirkt nur auf den Verbrauch:** In der QSim fahren Lkw bis zum `freespeed` des Links, der
  Router plant fest mit 65 km/h. Abhilfe für die QSim: `freespeed` im Netz auf die Lkw-Geschwindigkeit begrenzen.
