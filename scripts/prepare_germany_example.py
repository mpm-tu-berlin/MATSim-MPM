#!/usr/bin/env python3
"""
Überträgt das 1-%-Beispiel (altes Netz, EPSG:25832) auf das Standard-Deutschlandnetz (EPSG:4839).

- Pläne: Koordinaten umrechnen, Aktivitäten und Zeiten bleiben unverändert.
- Lader: jeden Standort dem nächsten Link mit passender Fahrtrichtung zuordnen
  und je einmal als DC_fast (Pause) und DC_slow (Nachtruhe) schreiben.
- Fahrzeuge: ein Fahrzeugtyp aus der Startvorlage, ein Eintrag je Person.

Eigene Daten lassen sich über --plans, --chargers, --old-network und --network umstellen.

Aufruf (aus dem Wurzelordner des Repos):
    python scripts/prepare_germany_example.py
"""
import argparse
import gzip
import re
import xml.etree.ElementTree as ET
from pathlib import Path

import numpy as np
from pyproj import Transformer
from scipy.spatial import cKDTree

ROOT = Path(__file__).resolve().parent.parent
OLD = ROOT / "scenarios/BETs/tests/1.0pctBETs_1Iteration_unlimited"
NETWORK = ROOT / "python/network-generation/data/germany_network_200m_V8_osm20260101_clean.xml.gz"
TEMPLATE = ROOT / "scenarios/BETs/vehicles_template/BET_vehicles.xml"

MAX_ANGLE_DEG = 60.0     # größte Abweichung der Fahrtrichtung bei der Lader-Zuordnung
MAX_DISTANCE_M = 200.0   # weiter entfernte Lader werden weggelassen und gemeldet


def open_text(path, mode="rt"):
    return gzip.open(path, mode, encoding="utf-8") if str(path).endswith(".gz") else open(path, mode, encoding="utf-8")


def write_gz(path, text):
    """Schreibt ohne Zeitstempel, damit gleiche Eingaben gleiche Dateien ergeben."""
    with open(path, "wb") as raw, gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0) as f:
        f.write(text.encode("utf-8"))


def read_network(path, keep=None):
    """Knotenkoordinaten und Links (id, from, to); keep begrenzt auf bestimmte Link-IDs."""
    nodes, links = {}, []
    with (gzip.open(path) if str(path).endswith(".gz") else open(path, "rb")) as f:
        for _, e in ET.iterparse(f):
            if e.tag == "node":
                nodes[e.get("id")] = (float(e.get("x")), float(e.get("y")))
            elif e.tag == "link" and (keep is None or e.get("id") in keep):
                links.append((e.get("id"), e.get("from"), e.get("to")))
            if e.tag in ("node", "link"):
                e.clear()
    return nodes, links


def convert_plans(src, dst, transformer):
    text = open_text(src).read()

    def repl(m):
        x, y = transformer.transform(float(m[1]), float(m[2]))
        return f'x="{x:.2f}" y="{y:.2f}"'

    text, n = re.subn(r'x="([^"]+)" y="([^"]+)"', repl, text)
    write_gz(dst, text)
    persons = re.findall(r'<person id="([^"]+)"', text)
    print(f"Pläne: {len(persons)} Personen, {n} Koordinaten umgerechnet")
    return persons


def convert_chargers(src, dst, old_network, network, transformer):
    chargers = [e.attrib for e in ET.fromstring(re.sub(r"<!DOCTYPE[^>]*>", "", open_text(src).read())).iter("charger")]
    old_nodes, old_links = read_network(old_network, {c["link"] for c in chargers})
    old = {lid: (transformer.transform(*old_nodes[a]), transformer.transform(*old_nodes[b])) for lid, a, b in old_links}

    nodes, links = read_network(network)
    start = np.array([nodes[a] for _, a, _ in links])
    end = np.array([nodes[b] for _, _, b in links])
    direction = end - start
    length = np.hypot(*direction.T)
    tree = cKDTree((start + end) / 2)

    lines, distances, skipped = [], [], []
    for c in chargers:
        if c["link"] not in old:
            skipped.append(c["id"])
            continue
        p, q = map(np.array, old[c["link"]])   # Startknoten liegt sicher auf der Straße
        heading = (q - p) / max(np.hypot(*(q - p)), 1e-9)
        idx = np.array(tree.query_ball_point(p, 2500.0), dtype=int)
        idx = idx[length[idx] > 0]
        cos = (direction[idx] @ heading) / length[idx]
        idx = idx[cos >= np.cos(np.radians(MAX_ANGLE_DEG))]
        if len(idx) == 0:
            skipped.append(c["id"])
            continue
        # Abstand Punkt zu Strecke
        t = np.clip(((p - start[idx]) * direction[idx]).sum(1) / length[idx] ** 2, 0, 1)
        d = np.hypot(*(start[idx] + t[:, None] * direction[idx] - p).T)
        best = int(np.argmin(d))
        if d[best] > MAX_DISTANCE_M:
            skipped.append(c["id"])
            continue
        distances.append(d[best])
        for kind in ("DC_fast", "DC_slow"):
            lines.append(f'\t<charger id="{c["id"]}_{kind}" link="{links[idx[best]][0]}" type="{kind}" '
                         f'plug_power="{c["plug_power"]}" plug_count="{c["plug_count"]}"/>')

    with open(dst, "w", encoding="utf-8", newline="\n") as f:
        f.write('<!DOCTYPE chargers SYSTEM "http://matsim.org/files/dtd/chargers_v1.dtd">\n\n<chargers>\n'
                + "\n".join(lines) + "\n</chargers>\n")
    print(f"Lader: {len(distances)} von {len(chargers)} Standorten zugeordnet, Abstand Median "
          f"{np.median(distances):.1f} m, 95 % {np.percentile(distances, 95):.1f} m, max {max(distances):.1f} m; "
          f"weggelassen: {skipped}")


def write_vehicles(template, dst, persons, args):
    text = open_text(template).read()
    for name, value in (("energyCapacityInKWhOrLiters", args.battery_kwh), ("payload", args.payload_kg)):
        text, n = re.subn(rf'(name="{name}" class="java.lang.Double">)[^<]*', rf"\g<1>{float(value)}", text)
        assert n == 1, name
    text, n = re.subn(r'(maximumVelocity meterPerSecond=")[^"]*', rf"\g<1>{args.speed_kmh / 3.6:.2f}", text)
    assert n == 1
    text = re.sub(r"<!--.*?-->", "", text, flags=re.S)          # Erklärungen stehen in der Vorlage
    head = text[:text.index("<vehicle id=")].rstrip()
    head = re.sub(r"\n\s*\n+", "\n", head)
    entries = "\n".join(
        f'\t<vehicle id="{p}" type="BET_G5">\n\t\t<attributes>\n\t\t\t<attribute name="initialSoc" '
        f'class="java.lang.Double">1.0</attribute>\n\t\t</attributes>\n\t</vehicle>' for p in persons)
    write_gz(dst, head + "\n\n" + entries + "\n\n</vehicleDefinitions>\n")
    print(f"Fahrzeuge: {len(persons)}")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--plans", type=Path, default=OLD / "BET_plans.xml.gz")
    ap.add_argument("--chargers", type=Path, default=OLD / "BETs_Chargers_unlimited.xml")
    ap.add_argument("--old-network", type=Path, default=ROOT / "scenarios/german_etruck_network.xml.gz")
    ap.add_argument("--old-crs", default="EPSG:25832")
    ap.add_argument("--network", type=Path, default=NETWORK)
    ap.add_argument("--crs", default="EPSG:4839")
    ap.add_argument("--battery-kwh", type=float, default=600.0)
    ap.add_argument("--payload-kg", type=float, default=19300.0)
    ap.add_argument("--speed-kmh", type=float, default=85.0)
    ap.add_argument("--out-dir", type=Path, default=ROOT / "scenarios/BETs/germany_1pct")
    args = ap.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    # always_xy: EPSG:4839 ist amtlich als (Nord, Ost) definiert, MATSim erwartet (Ost, Nord)
    transformer = Transformer.from_crs(args.old_crs, args.crs, always_xy=True)
    persons = convert_plans(args.plans, args.out_dir / "plans.xml.gz", transformer)
    write_vehicles(TEMPLATE, args.out_dir / "vehicles.xml.gz", persons, args)
    convert_chargers(args.chargers, args.out_dir / "chargers.xml", args.old_network, args.network, transformer)


if __name__ == "__main__":
    main()
