# -*- coding: utf-8 -*-
"""Netz für MATSim befahrbar machen: an der Staatsgrenze wenden lassen, dann auf die
größte stark zusammenhängende Komponente beschränken.

MATSim braucht ein Netz, in dem von jedem Knoten eine Route zu jedem anderen führt.
Das Rohnetz aus Skript 04 erfüllt das nicht:

1. An der Staatsgrenze endet jede Richtungsfahrbahn. Die eine führt nur hinaus, die
   andere beginnt dort. Ohne Verbindung fielen beide bis zur letzten Anschlussstelle
   weg. Deshalb verbindet ein kurzer Wendelink (Typ ``border_turnaround``) jeden
   Grenzknoten, an dem das Netz nur endet, mit dem nächsten, an dem es nur beginnt.
   Dasselbe gilt im Inland, wo eine Autobahn, Schnell- oder Bundesstraße in eine
   Straßenklasse übergeht, die nicht im Netz ist (Typ ``road_end_turnaround``).
   Verbunden werden nur Enden mit derselben Straßennummer und Gegenrichtung, die
   höchstens MAX_ENDE_M auseinanderliegen. Dafür wird --simplified-gpkg gebraucht.
2. An den Stellen in LUECKEN fehlt eine Fahrtrichtung, weil sie in OSM über eine
   Straßenklasse läuft, die nicht im Netz ist. Dort wird die vorhandene Richtung
   gespiegelt (Attribut ``added_link`` = ``reverse_direction``).
3. Was danach nicht im Hauptnetz hängt, wird entfernt (wie MATSim NetworkCleaner).
   Das sind vor allem Rampen zu Straßen, die nicht im Netz sind.

Längen und Attribute der vorhandenen Links bleiben unverändert, Höhen bis auf eine
Ausnahme: Auf Grenzbrücken trägt der Grenzknoten einer Fahrbahn teils die Höhe des
Talbodens statt der Brücke (bis 79 m zu tief, A 60 bei Steinebrück). Weichen die
beiden Grenzknoten eines Wendelinks um mehr als MAX_DZ_M voneinander ab, bekommt
derjenige mit dem größeren Höhensprung zu seinem Nachbarknoten die Höhe des anderen.

  python clean_network.py data/germany_network_200m_V8_osm20260101.xml.gz \
      --border-nodes data/germany_osm20260101_simplified_DF_border_nodes.csv \
      --simplified-gpkg data/germany_osm20260101_simplified_DF.gpkg
Ausgabe: <name>_clean.xml.gz
"""
import argparse
import csv
import gzip
import re
from math import hypot
from pathlib import Path

import numpy as np
from scipy.sparse import csr_matrix
from scipy.sparse.csgraph import connected_components, dijkstra

NODE = re.compile(r'<node id="([^"]+)" x="([^"]+)" y="([^"]+)"(?: z="([^"]*)")?')
LINK = re.compile(r'<link id="([^"]+)" from="([^"]+)" to="([^"]+)" length="([^"]+)"')

MAX_DZ_M = 3.0          # größerer Höhenunterschied zweier Grenzknoten gilt als Fehler
MAX_WENDE_M = 500.0     # größter Abstand zweier Grenzknoten für einen Wendelink
WENDE_KMH = 30.0
MAX_ENDE_M = 100.0      # größter Abstand zweier Straßenenden im Inland für einen Wendelink
HAUPT = ("motorway", "trunk", "primary")
TYP = re.compile(r'name="type"[^>]*>([^<]+)<')
NUMMER = re.compile(r"[A-Za-zÄÖÜ]+ ?\d+[a-z]?")
# (von, nach) als OSM-Knoten: Einbahnstücke, deren Gegenrichtung in OSM über eine
# nicht enthaltene Straßenklasse läuft. Ohne Gegenrichtung ist die Strecke dahinter
# bis zur Grenze nur stadteinwärts befahrbar und fiele weg.
LUECKEN = [("595048", "595040"),         # Passau, St 2125 Schmiedgasse (Grenze Achleiten)
           ("274340", "722936410"),      # Garmisch-Partenkirchen, B 23 (Grenze Griesen)
           ("585945", "585954"),         # Wolfratshausen, B 11 Marienplatz: bindet 22 km B 11 bis München an
           ("1502735900", "608627770")]  # B 180n bei Aschersleben, 33 m an einem Knotenpunkt
MAX_LUECKE_M = 400.0
# (Ende, Anfang) als OSM-Knoten: Straßenenden, die die Regel für das Inland nicht findet
ENDEN_VON_HAND = [("1493121313", "143680103"),    # A 29 Wilhelmshaven: Autobahn endet über Rampen
                  ("1934149750", "1934149752"),   # A 31 Emden: letztes Stück ohne Straßennummer in OSM
                  ("1116648496", "30226113"),     # Wilhelmshaven, Abzweig der A 29 zur L 810/L 807
                  ("323196787", "323196788"),     # B 80 bei Halle
                  ("26866857", "100311265"),      # L 1180 Stuttgart (119 m)
                  ("1710708124", "942528967"),    # Schönefelder Allee am Flughafen BER
                  ("56388448", "56331703"),       # L 88 nördlich von Osnabrück
                  ("26936832", "26915452"),       # B 38a bei Mannheim
                  ("1475498667", "245353"),       # Arnulfstraße München
                  ("26627398", "26840972"),       # Autobahn in Berlin-Steglitz, endet über Rampen
                  ("8552857665", "3256869524"),   # Schnellstraße bei Waiblingen
                  ("1625010584", "13306710001"),  # B 43 am Flughafen Frankfurt
                  ("165253032", "165253013"),     # Schnellstraße bei Minden
                  ("1361465111", "1361465112"),   # A 29 Wilhelmshaven
                  ("1893320960", "2135456251"),   # B 10 Ulm
                  ("12736468698", "1216633079"),  # L 88 nördlich von Osnabrück
                  ("48783235", "48783236"),       # B 14 Stuttgart
                  ("585221", "388796135"),        # L 84 Köln
                  ("303008620", "275175859"),     # Schnellstraße Ludwigshafen
                  ("1531401724", "11822170470"),  # B 87 Leipzig
                  ("5074020157", "26642118"),     # Autobahn in Berlin-Wilmersdorf
                  ("1267253714", "283454628"),    # K 30 bei Salzgitter
                  ("13241279577", "5220206710"),  # Autobahn bei Pforzheim
                  ("3003524633", "435720189"),    # A 215 Kiel
                  ("250738172", "822074683"),     # L 380 Düsseldorf
                  ("10606707794", "25266272"),    # A 45 bei Lüdenscheid
                  ("1172705664", "1172705738"),   # Schnellstraße bei Riesa
                  ("1624913528", "5331966340"),   # B 43 Frankfurt-Schwanheim
                  ("1788019192", "7908761488"),   # A 14 nördlich von Magdeburg
                  ("3842361979", "1458679462"),   # L 84 Köln, Autobahnstück
                  ("280987877", "1225496911"),    # L 523 bei Worms
                  ("6808423043", "133144045"),    # Fesserstraße Düsseldorf
                  ("28933011", "28933012"),       # B 96a Berlin: 40 m Lücke an einer Baustelle (Behelfsbrücke)
                  ("1697360431", "1697360437"),   # B 88 Jena: Übergang auf die Rampe zur Autobahn
                  ("11509059930", "1304685669"),  # B 404 -> A 21 bei Kiel: Beginn der Autobahn Richtung Süden
                  ("1481605663", "26029410"),     # B 14 Backnang: Baustelle, Ende der Schnellstraße
                  ("190949752", "11280213335")]   # A 3 bei Duisburg: zweite Fahrbahn ohne Zufahrt


def _wendelink(a, b, laenge, art="border_turnaround"):
    v = WENDE_KMH / 3.6
    return [f'\t\t<link id="{art}_{a}_{b}" from="{a}" to="{b}" length="{laenge:.0f}" '
            f'freespeed="{v:.2f}" capacity="3000" permlanes="1" modes="car">\n',
            '\t\t\t<attributes>\n',
            f'\t\t\t\t<attribute name="allowed_speed" class="java.lang.Double">{v:.2f}</attribute>\n',
            f'\t\t\t\t<attribute name="type" class="java.lang.String">{art}</attribute>\n',
            f'\t\t\t\t<attribute name="added_link" class="java.lang.String">{art}</attribute>\n',
            '\t\t\t</attributes>\n', '\t\t</link>\n']


def _gespiegelt(block):
    m = LINK.search(block[0])
    kopf = block[0].replace(f'id="{m[1]}" from="{m[2]}" to="{m[3]}"',
                            f'id="reverse_{m[1]}" from="{m[3]}" to="{m[2]}"')
    marke = '\t\t\t\t<attribute name="added_link" class="java.lang.String">reverse_direction</attribute>\n'
    rest = block[1:]
    i = next(k for k, z in enumerate(rest) if "</attributes>" in z)
    return [kopf] + rest[:i] + [marke] + rest[i:]


def clean(path, border_nodes=None, simplified_gpkg=None):
    path = Path(path)
    out = path.with_name(path.name.replace(".xml.gz", "_clean.xml.gz"))
    with gzip.open(path, "rt", encoding="utf-8") as f:
        zeilen = f.readlines()
    xy, ids, hoehe = {}, {}, {}
    kopf, knoten, mitte, links, fuss = [], [], [], [], []
    i = 0
    while i < len(zeilen):
        z = zeilen[i]
        if m := NODE.search(z):
            if "/>" not in z:
                raise SystemExit("mehrzeilige Knoten werden nicht unterstützt")
            ids[m[1]] = len(ids)
            xy[m[1]] = (float(m[2]), float(m[3]))
            hoehe[m[1]] = float(m[4]) if m[4] else None
            knoten.append([m[1], z])
        elif LINK.search(z):
            j = i
            while "/>" not in zeilen[j] and "</link>" not in zeilen[j]:
                j += 1
                if "/>" in zeilen[j] and "</link>" not in zeilen[j]:      # Unterelement, Link noch offen
                    while "</link>" not in zeilen[j]:
                        j += 1
            links.append(zeilen[i:j + 1])
            i = j
        elif not knoten:
            kopf.append(z)
        elif not links:
            mitte.append(z)
        else:
            fuss.append(z)
        i += 1

    def kante(block):
        m = LINK.search(block[0])
        return m[2], m[3], float(m[4])

    n_alt = len(links)
    E = [kante(b) for b in links]
    aus = {a for a, _, _ in E}
    ein = {b for _, b, _ in E}

    # 1. Wendelinks an der Staatsgrenze
    wende = []
    korrigiert = 0
    if border_nodes:
        with open(border_nodes, encoding="utf-8") as f:
            grenze = [r["node_id"].split(".")[0] for r in csv.DictReader(f)]
        grenze = [g for g in grenze if g in ids]
        endet = [g for g in grenze if g in ein and g not in aus]
        beginnt = [g for g in grenze if g in aus and g not in ein]
        d = lambda a, b: hypot(xy[a][0] - xy[b][0], xy[a][1] - xy[b][1])
        paare = set()
        if endet and beginnt:
            for b in beginnt:
                a = min(endet, key=lambda a: d(a, b))
                paare.add((a, b))
            for a in endet:
                b = min(beginnt, key=lambda b: d(a, b))
                paare.add((a, b))
        nachbar = {}
        for p, q, l in E:
            nachbar.setdefault(q, (p, l))          # Vorgänger (Knoten, an dem das Netz endet)
            nachbar.setdefault(("ab", p), (q, l))  # Nachfolger (Knoten, an dem es beginnt)

        def sprung(k, ab):
            nb, l = nachbar[("ab", k)] if ab else nachbar[k]
            return abs(hoehe[k] - hoehe[nb]) / max(l, 1.0)

        zeile = {nid: k for k, (nid, _) in enumerate(knoten)}
        for a, b in sorted(paare):
            if d(a, b) > MAX_WENDE_M or hoehe[a] is None or hoehe[b] is None:
                continue
            if abs(hoehe[a] - hoehe[b]) > MAX_DZ_M:
                falsch, richtig = (a, b) if sprung(a, False) > sprung(b, True) else (b, a)
                print(f"  Grenzknoten {falsch}: Höhe {hoehe[falsch]:.1f} -> {hoehe[richtig]:.1f} m")
                hoehe[falsch] = hoehe[richtig]
                k = zeile[falsch]
                knoten[k][1] = re.sub(r'z="[^"]*"', f'z="{hoehe[richtig]}"', knoten[k][1])
                korrigiert += 1
        for a, b in sorted(paare):
            if d(a, b) <= MAX_WENDE_M:
                wende.append((a, b, d(a, b)))
                links.append(_wendelink(a, b, max(d(a, b), 1.0)))

    # 1b. Straßenenden im Inland: gleiche Straßennummer, Gegenrichtung
    enden = []
    if simplified_gpkg:
        import pyogrio
        gp = pyogrio.read_dataframe(simplified_gpkg, layer="edges", columns=["u", "v", "ref", "name"],
                                    read_geometry=False)
        nr_ab, nr_an = {}, {}
        for p, q, ref, name in zip(gp.u.astype(str), gp.v.astype(str), gp.ref, gp.name):
            nr = set(NUMMER.findall(str(ref))) if ref is not None and ref == ref else set()
            if not nr and name is not None and name == name:
                nr = {"name:" + str(name)}
            nr_ab.setdefault(p, set()).update(nr)
            nr_an.setdefault(q, set()).update(nr)

        def haupt(block):
            typ = TYP.search("".join(block))
            typ = typ[1] if typ else ""
            return "_link" not in typ and "turnaround" not in typ and any(h in typ for h in HAUPT)

        zu, weg = {}, {}
        for block in links:
            p, q, _ = kante(block)
            weg.setdefault(p, []).append((q, haupt(block)))
            zu.setdefault(q, []).append((p, haupt(block)))
        senken = [k for k in zu if k not in weg and all(h for _, h in zu[k])]
        quellen = [k for k in weg if k not in zu and all(h for _, h in weg[k])]

        def richtung(von, nach):
            dx, dy = xy[nach][0] - xy[von][0], xy[nach][1] - xy[von][1]
            n = max(hypot(dx, dy), 1e-9)
            return dx / n, dy / n

        d = lambda a, b: hypot(xy[a][0] - xy[b][0], xy[a][1] - xy[b][1])
        for a in sorted(senken):
            ra = richtung(zu[a][0][0], a)
            kand = []
            for b in quellen:
                if d(a, b) > 3000 or not (nr_an.get(a, set()) & nr_ab.get(b, set())):
                    continue
                rb = richtung(b, weg[b][0][0])
                if ra[0] * rb[0] + ra[1] * rb[1] < -0.5:
                    kand.append((d(a, b), b))
            if not kand:
                continue
            dist, b = min(kand)
            if dist <= MAX_ENDE_M:
                enden.append((a, b, dist))
                links.append(_wendelink(a, b, max(dist, 1.0), "road_end_turnaround"))
            else:
                print(f"  Straßenende {a} -> {b}: {dist:.0f} m auseinander, nicht verbunden "
                      f"({sorted(nr_an[a] & nr_ab[b])})")

    for a, b in ENDEN_VON_HAND:
        if a in ids and b in ids and not any(e[:2] == (a, b) for e in enden):
            dist = hypot(xy[a][0] - xy[b][0], xy[a][1] - xy[b][1])
            enden.append((a, b, dist))
            links.append(_wendelink(a, b, max(dist, 1.0), "road_end_turnaround"))

    # 2. fehlende Gegenrichtung an bekannten Stellen
    u = np.array([ids[a] for a, _, _ in E])
    v = np.array([ids[b] for _, b, _ in E])
    laenge = np.array([l for _, _, l in E])
    vorhanden = {(a, b) for a, b, _ in E}
    index = {}
    for k, (a, b, _) in enumerate(E):
        index.setdefault((a, b), k)
    gespiegelt = 0
    for a, b in LUECKEN:
        if a not in ids or b not in ids:
            continue
        g = csr_matrix((np.maximum(laenge, 0.1), (u, v)), shape=(len(ids), len(ids)))
        dist, vor = dijkstra(g, indices=ids[a], return_predecessors=True, limit=MAX_LUECKE_M)
        if not np.isfinite(dist[ids[b]]):
            continue
        namen = list(ids)
        k = ids[b]
        while k != ids[a]:
            p = vor[k]
            if (namen[k], namen[p]) not in vorhanden:
                links.append(_gespiegelt(links[index[(namen[p], namen[k])]]))
                gespiegelt += 1
            k = p

    # 3. größte stark zusammenhängende Komponente
    E = [kante(b) for b in links]
    u = np.array([ids[a] for a, _, _ in E])
    v = np.array([ids[b] for _, b, _ in E])
    km = np.array([l for _, _, l in E]) / 1000
    g = csr_matrix((np.ones(len(u)), (u, v)), shape=(len(ids), len(ids)))
    _, comp = connected_components(g, directed=True, connection="strong")
    keep = comp == np.bincount(comp).argmax()
    kl = keep[u] & keep[v]

    with gzip.open(out, "wt", encoding="utf-8", newline="\n") as o:
        o.writelines(kopf)
        o.writelines(z for (nid, z) in knoten if keep[ids[nid]])
        o.writelines(mitte)
        for ok, block in zip(kl, links):
            if ok:
                o.writelines(block)
        o.writelines(fuss)
    alt = np.arange(len(links)) < n_alt
    print(f"{out.name}: {keep.sum()} Knoten, {kl.sum()} Links, {km[kl].sum():.0f} km | "
          f"entfernt: {len(ids) - keep.sum()} Knoten, {(~kl).sum()} Links, {km[~kl].sum():.0f} km | "
          f"ergänzt: {len(wende)} Wendelinks an der Grenze "
          f"(längster {max((w[2] for w in wende), default=0):.0f} m), {len(enden)} an Straßenenden im Inland, "
          f"{gespiegelt} gespiegelte Links, "
          f"{korrigiert} Grenzknoten in der Höhe korrigiert", flush=True)


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("networks", nargs="+")
    ap.add_argument("--border-nodes", help="<out-prefix>_simplified_DF_border_nodes.csv aus Skript 01; "
                                           "ohne diese Datei gibt es keine Wendelinks an der Grenze")
    ap.add_argument("--simplified-gpkg", help="<out-prefix>_simplified_DF.gpkg aus Skript 01 (Straßennummern); "
                                              "ohne diese Datei gibt es keine Wendelinks an Straßenenden im Inland")
    a = ap.parse_args()
    for p in a.networks:
        clean(p, a.border_nodes, a.simplified_gpkg)
