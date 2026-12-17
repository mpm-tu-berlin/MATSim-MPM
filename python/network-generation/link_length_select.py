# -*- coding: utf-8 -*-
"""Überlappende Abschnitte einer geo-diversen Auswahl ersetzen.

Ausgangspunkt ist die Auswahl von select_sections_geo. Teilen zwei Abschnitte mehr
als MAX_UEBERLAPPUNG ihrer Knoten, bleibt der steilere (sehr steile Korridore sind
selten) und der flachere wird ersetzt: gleiche Kandidaten, gleiche Toleranz um
denselben Quantilwert, größter Abstand zu den übrigen, aber ohne Überlappung.

  python link_length_select.py --selection-dir data/linklength_check_V8/selection \
      --network data/germany_network_250m_V8.xml.gz --out-dir data/linklength_check_V8/selection_final
"""
import argparse
from math import hypot
from pathlib import Path

import pandas as pd

import extract_representative_sections_quantile as q

MAX_UEBERLAPPUNG = 0.05
TOL = 0.0015


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--selection-dir", type=Path, required=True)
    ap.add_argument("--network", required=True)
    ap.add_argument("--out-dir", type=Path, required=True)
    ap.add_argument("--sperrgebiet", nargs=4, type=float, metavar=("LON1", "LAT1", "LON2", "LAT2"),
                    help="keine Abschnitte durch dieses Gebiet (Höhenmodell dort veraltet, z. B. Tagebau)")
    a = ap.parse_args()
    df = pd.read_csv(a.selection_dir / "candidate_paths_features.csv")
    nl = pd.read_csv(a.selection_dir / "candidate_node_lists.csv.gz")
    assert (df.path_id == nl.path_id).all()
    L = [x.split(";") for x in nl.node_list]
    S = [set(x) for x in L]
    nodes, links, elems = q.load_network(a.network)

    def mitte(i):
        u, v = nodes[L[i][0]], nodes[L[i][-1]]
        return 0.5 * (u["x"] + v["x"]), 0.5 * (u["y"] + v["y"])

    def anteil(i, j):
        return len(S[i] & S[j]) / min(len(S[i]), len(S[j]))

    gesperrt = set()
    if a.sperrgebiet:
        from pyproj import Transformer
        t = Transformer.from_crs("EPSG:4839", "EPSG:4326", always_xy=True)
        lon, lat = t.transform([n["x"] for n in nodes.values()], [n["y"] for n in nodes.values()])
        x1, y1, x2, y2 = a.sperrgebiet
        raus = {k for k, x, y in zip(nodes, lon, lat) if x1 <= x <= x2 and y1 <= y <= y2}
        gesperrt = {i for i, s in enumerate(S) if s & raus}
        print(f"Sperrgebiet: {len(gesperrt)} von {len(S)} Kandidaten")

    alt = pd.read_csv(a.selection_dir / "selected_sections_features.csv").set_index("section").path_id
    zeile = {p: i for i, p in df.path_id.items()}
    mit = {s: zeile[p] for s, p in alt.items()}
    for p in sorted(q.QUANTILES, reverse=True):
        s = f"q{p}"
        steiler = [mit[f"q{x}"] for x in q.QUANTILES if x > p]
        if mit[s] not in gesperrt and not any(anteil(mit[s], j) > MAX_UEBERLAPPUNG for j in steiler):
            continue
        rest = [i for t, i in mit.items() if t != s]
        # noch nicht ersetzte flachere Abschnitte dürfen hier nicht sperren, wenn sie
        # selbst mit einem steileren überlappen: sie werden anschließend ersetzt
        rest = [i for i in rest if i in steiler or not any(anteil(i, j) > MAX_UEBERLAPPUNG for j in steiler)]
        d = (df.sigma_g - df.sigma_g.quantile(p / 100)).abs().sort_values()
        ok = [i for i in d.index if len(S[i]) == len(L[i]) and i not in rest and i not in gesperrt
              and all(anteil(i, j) <= MAX_UEBERLAPPUNG for j in rest)
              and q._self_proximity_ok(L[i], nodes, min_dist_m=q.SELF_MIN_DIST_M)]
        pool = [i for i in ok if d[i] <= TOL]
        pts = [mitte(i) for i in rest]
        neu = (max(pool, key=lambda i: min(hypot(mitte(i)[0] - x, mitte(i)[1] - y) for x, y in pts))
               if pool else ok[0])
        print(f"{s}: ersetzt, Pool {len(pool)}, Abstand zum Quantilwert {d[neu]:.4f}")
        mit[s] = neu
    idx = list(mit.values())
    print("größte Überlappung:", round(max(anteil(i, j) for k, i in enumerate(idx) for j in idx[:k]), 3))

    a.out_dir.mkdir(parents=True, exist_ok=True)
    sel = df.loc[list(mit.values())].assign(section=list(mit))
    sel.to_csv(a.out_dir / "selected_sections_features.csv", index=False)
    pd.DataFrame([dict(section=s, node_list=nl.node_list[i]) for s, i in mit.items()]).to_csv(
        a.out_dir / "selected_sections_node_lists.csv", index=False)
    for s, i in mit.items():
        kette, _ = q.find_fine_path_nodes(L[i], nodes, links)
        q.export_subnetwork(nodes, links, elems, kette, str(a.out_dir / f"section_{s}_100km.xml.gz"))
    print(sel[["section", "path_id", "sigma_g", "g_abs_mean", "D_plus_per_km"]].to_string(index=False))


if __name__ == "__main__":
    main()
