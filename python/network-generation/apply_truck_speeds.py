"""Gemessene Lkw-Tempi in ein MATSim-Netz schreiben.

Das Netz aus Skript 04 trägt als ``freespeed`` das allgemeine Tempolimit. Lkw fahren
anders: auf freier Autobahn ihr eigenes Wunschtempo, auf Bundesstraßen deutlich unter
dem Limit, und sie verlieren Zeit durch Stau und kurzen Stand. Dieses Skript trägt
dafür je Link zwei Werte ein, nachgeschlagen in einer Tempotabelle je Straßenklasse
und Tempolimit:

- ``freespeed``: Tempo beim Rollen. Damit rechnen die Fahrwiderstände.
- Attribut ``speedFactor``: Fahrtempo geteilt durch Tempo beim Rollen. Verlängert nur
  die Fahrzeit (siehe ``LinkSpeedFactor`` im Java-Teil).

Regel je Link (Straßenklasse = Attribut ``type``, Limit = Attribut ``allowed_speed``):

- Autobahn mit Limit ab ``--motorway-min-limit`` (100 km/h) oder ohne Limit:
  ``freespeed`` = ``--motorway-free`` (90 km/h), damit dort das Wunschtempo des
  einzelnen Lkw gilt; ``speedFactor`` = Fahrtempo / ``--motorway-ref`` (86 km/h,
  mittleres Tempo bei freier Fahrt der Lkw, aus denen die Tabelle stammt).
- alle übrigen: ``freespeed`` = typisches Tempo, ``speedFactor`` = Fahrtempo / typisches Tempo.

Tabellen (CSV, Komma-getrennt):

- ``--by-class-limit``: Spalten ``highway, maxspeed, km, fahrtempo_kmh, median_kmh``.
  ``maxspeed`` = ``none`` steht für "kein Limit oder kein Eintrag".
- ``--by-class``: Spalten ``highway, fahrtempo_kmh, median_kmh``. Gilt, wenn es die
  Kombination aus Klasse und Limit nicht gibt. Das Tempo wird dann auf das Limit begrenzt.

Einschränkung: Skript 04 schreibt für OSM ``maxspeed=none`` 130 km/h ins Netz. "Kein Limit"
und "130" sind dort also nicht unterscheidbar. Für Links mit 130 km/h werden deshalb die
Zeilen ``none`` und ``130`` der Tabelle nach Strecke gewichtet zusammengefasst. Fehlt das
Limit in OSM ganz, steht im Netz ein Standardwert je Klasse (04: ``_default_maxspeed_for``)
und der Link wird wie ein Link mit diesem Limit behandelt.

Links ohne passende Klasse (z. B. Wendelinks) bleiben unverändert.

Aufruf:
    python apply_truck_speeds.py data/netz.xml.gz --by-class-limit tempo_je_highway_maxspeed.csv \
        --by-class tempo_je_highway.csv --out data/netz_lkw.xml.gz
"""
import argparse
import csv
import gzip
import re
import sys
from collections import defaultdict

NONE_KMH = 130  # so schreibt Skript 04 OSM-maxspeed 'none' ins Netz

RE_LINK = re.compile(r'<link\s')
RE_LEN = re.compile(r'length="([^"]+)"')
RE_FREESPEED = re.compile(r'freespeed="[^"]+"')
RE_ATTR = re.compile(r'<attribute name="([^"]+)"[^>]*>([^<]*)<')


def read_tables(by_class_limit, by_class):
    """Tabellen lesen. Rückgabe: {(klasse, limit_kmh): (fahrtempo, typisch)}, {klasse: (...)}."""
    rows = defaultdict(list)  # (klasse, limit) -> [(km, fahrtempo, typisch)]
    with open(by_class_limit, encoding='utf-8', newline='') as f:
        for r in csv.DictReader(f):
            limit = NONE_KMH if r['maxspeed'].strip().lower() == 'none' else int(float(r['maxspeed']))
            rows[(r['highway'], limit)].append((float(r['km']), float(r['fahrtempo_kmh']), float(r['median_kmh'])))
    exact = {}
    for key, parts in rows.items():
        km = sum(p[0] for p in parts)
        # Fahrtempo = Strecke / Zeit, also harmonisch mitteln; typisches Tempo nach Strecke
        travel = km / sum(p[0] / p[1] for p in parts)
        typical = sum(p[0] * p[2] for p in parts) / km
        exact[key] = (travel, typical)
    per_class = {}
    with open(by_class, encoding='utf-8', newline='') as f:
        for r in csv.DictReader(f):
            per_class[r['highway']] = (float(r['fahrtempo_kmh']), float(r['median_kmh']))
    return exact, per_class


def speeds_for(road_class, limit_kmh, exact, per_class, args):
    """(freespeed_kmh, speedFactor) für einen Link oder None, wenn die Klasse fehlt."""
    row = exact.get((road_class, limit_kmh))
    capped = False
    if row is None:
        row = per_class.get(road_class)
        capped = True
        if row is None:
            return None
    travel, typical = row
    if road_class == 'motorway' and limit_kmh >= args.motorway_min_limit:
        return args.motorway_free, min(1.0, travel / args.motorway_ref)
    factor = min(1.0, travel / typical)
    if capped:
        typical = min(typical, limit_kmh)
    return typical, factor


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('network')
    ap.add_argument('--by-class-limit', required=True)
    ap.add_argument('--by-class', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--motorway-free', type=float, default=90.0, help='freespeed auf freier Autobahn in km/h')
    ap.add_argument('--motorway-ref', type=float, default=86.0, help='mittleres Tempo bei freier Fahrt in km/h')
    ap.add_argument('--motorway-min-limit', type=float, default=100.0, help='ab diesem Limit gilt die Autobahn als frei')
    args = ap.parse_args()

    exact, per_class = read_tables(args.by_class_limit, args.by_class)
    stats = defaultdict(lambda: [0.0, None, None])  # (klasse, limit) -> [km, freespeed, faktor]
    unchanged = defaultdict(float)

    with gzip.open(args.network, 'rt', encoding='utf-8') as src, \
            gzip.open(args.out, 'wt', encoding='utf-8', newline='\n') as dst:
        block = None
        for line in src:
            if block is None:
                if RE_LINK.search(line) and not line.rstrip().endswith('/>'):
                    block = [line]
                else:
                    if RE_LINK.search(line):
                        unchanged['ohne Attribute'] += float(RE_LEN.search(line).group(1)) / 1000
                    dst.write(line)
                continue
            block.append(line)
            if '</link>' not in line:
                continue
            attrs = {}
            for b in block:
                m = RE_ATTR.search(b)
                if m:
                    attrs[m.group(1)] = m.group(2)
            if 'speedFactor' in attrs:
                sys.exit('Das Netz enthält schon speedFactor. Bitte das Netz ohne Lkw-Tempi als Eingabe nehmen.')
            km = float(RE_LEN.search(block[0]).group(1)) / 1000
            road_class = attrs.get('type', '')
            if road_class.startswith('['):  # zusammengelegte Kante mit mehreren Klassen: erste zählt
                road_class = road_class.strip("[]").split(',')[0].strip(" '\"")
            result = None
            if 'allowed_speed' in attrs:
                limit = int(round(float(attrs['allowed_speed']) * 3.6))
                result = speeds_for(road_class, limit, exact, per_class, args)
            if result is None:
                unchanged[road_class or 'ohne Klasse'] += km
            else:
                free_kmh, factor = result
                block[0] = RE_FREESPEED.sub(f'freespeed="{free_kmh / 3.6:.2f}"', block[0], count=1)
                for i, b in enumerate(block):
                    if '</attributes>' in b:
                        indent = b[:len(b) - len(b.lstrip())]
                        block.insert(i, f'{indent}\t<attribute name="speedFactor" class="java.lang.Double">'
                                        f'{factor:.4f}</attribute>\n')
                        break
                s = stats[(road_class, limit)]
                s[0] += km
                s[1], s[2] = free_kmh, factor
            dst.writelines(block)
            block = None

    print(f'{"Klasse":<15}{"Limit":>6}{"km":>10}{"freespeed":>11}{"speedFactor":>13}{"x Faktor":>11}')
    for (road_class, limit), (km, free_kmh, factor) in sorted(stats.items(), key=lambda x: -x[1][0]):
        print(f'{road_class:<15}{limit:>6}{km:>10.0f}{free_kmh:>11.1f}{factor:>13.3f}{free_kmh * factor:>11.1f}')
    for name, km in sorted(unchanged.items(), key=lambda x: -x[1]):
        print(f'unverändert: {name}: {km:.1f} km')


if __name__ == '__main__':
    main()
