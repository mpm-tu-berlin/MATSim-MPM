# -*- coding: utf-8 -*-
"""Maximale Linklänge auf einem neuen Deutschlandnetz prüfen.

Nutzt Varianten-Generator und Sweep-Runner unverändert, aber mit explizit
übergebenen GPKGs und in eigenen Ordnern (alte Läufe bleiben unberührt). Je
Sektion läuft ein eigener Prozess, der nur die Geodaten seines Korridors lädt
(der Generator iteriert sonst je Variante über alle 2 Mio. Detailknoten).

Aufruf (aus python/network-generation):
  python link_length_check.py prep --sections-dir <refs> --out-dir <lauf>
  python link_length_check.py gen  --sections-dir <refs> --out-dir <lauf> --workers 10
  python link_length_check.py sim  --sections-dir <refs> --out-dir <lauf> --workers 14
"""
import argparse
import os
import pickle
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
SIMPLIFIED = HERE / "data" / "germany_V6_simplified_DF.gpkg"      # Basis von V8
DETAILED = HERE / "data" / "germany_V6_detailed_sorted_DF.gpkg"
LADDER = [25, 50, 100, 150, 200, 250, 300, 350, 400, 500, 600, 750, 1000]
WORKER_TIMEOUT_S = 5400
DENSIFY_NODE_ID_BASE = 8_000_000_000_000   # unter den Grenzknoten (9e12), ueber OSM (~1e10)


def _labels(sections_dir):
    return sorted((p.name[len("section_"):-len("_100km.xml.gz")]
                   for p in Path(sections_dir).glob("section_*_100km.xml.gz")),
                  key=lambda s: (s[0], int("".join(c for c in s if c.isdigit()) or 0)))


def densify(es, nd, ed, step_m):
    """Lange gerade OSM-Segmente unterteilen: zwischen zwei Stuetzpunkten mit mehr
    als `step_m` Abstand werden gleichmaessig Punkte eingefuegt (Lage interpoliert,
    Laenge anteilig). Skript 04 kann nur an Stuetzpunkten teilen; ohne diesen
    Schritt bleiben solche Segmente laenger als die maximale Linklaenge, und der
    Hoehenverlauf dazwischen fehlt im Netz. Hin- und Rueckrichtung teilen sich die
    neuen Knoten. Rueckgabe wie Eingabe (es, nd, ed)."""
    import geopandas as gpd
    import numpy as np
    import pandas as pd
    from shapely.geometry import LineString, Point

    def xy(c):
        return (round(c[0], 5), round(c[1], 5))

    used = {xy((g.x, g.y)) for g in nd.geometry}
    chains, new_nodes = {}, {}          # (A, B) -> [(Knoten-ID, Koordinate), ...]
    rows = {"pos": [], "u": [], "v": [], "geometry": [], "length": []}
    for pos, (u, v, g, L) in enumerate(zip(ed["u"], ed["v"], ed.geometry, ed["length"])):
        a, b = xy(g.coords[0]), xy(g.coords[-1])
        n = int(np.ceil(L / step_m)) if np.isfinite(L) else 1
        mids = []
        if n > 1 and a != b:
            lo, hi = (a, b) if a < b else (b, a)
            if (lo, hi) not in chains:
                pts = []
                for i in range(1, n):
                    c = xy((lo[0] + (hi[0] - lo[0]) * i / n, lo[1] + (hi[1] - lo[1]) * i / n))
                    if c in used:
                        continue
                    used.add(c)
                    new_nodes[c] = DENSIFY_NODE_ID_BASE + len(new_nodes)
                    pts.append((new_nodes[c], c))
                chains[(lo, hi)] = pts
            mids = chains[(lo, hi)] if (a, b) == (lo, hi) else chains[(lo, hi)][::-1]
        ids = [u] + [i for i, _ in mids] + [v]
        cs = [a] + [c for _, c in mids] + [b]
        for k in range(len(ids) - 1):
            rows["pos"].append(pos); rows["u"].append(ids[k]); rows["v"].append(ids[k + 1])
            rows["geometry"].append(LineString([cs[k], cs[k + 1]]) if cs[k] != cs[k + 1] else g)
            rows["length"].append(L / (len(ids) - 1))
    out = ed.iloc[rows["pos"]].reset_index(drop=True)
    for c in ("u", "v", "length"):
        out[c] = rows[c]
    out = gpd.GeoDataFrame(out.drop(columns="geometry"), geometry=rows["geometry"], crs=ed.crs)

    def refine(g):
        cs = [xy(c) for c in g.coords]
        new = [cs[0]]
        for a, b in zip(cs, cs[1:]):
            lo, hi = (a, b) if a < b else (b, a)
            m = [c for _, c in chains.get((lo, hi), [])]
            new += (m if (a, b) == (lo, hi) else m[::-1]) + [b]
        return LineString(new)

    es = es.copy()
    es["geometry"] = [refine(g) for g in es.geometry]
    add = gpd.GeoDataFrame({"osmid": list(new_nodes.values())},
                           geometry=[Point(c) for c in new_nodes], crs=nd.crs)
    nd = gpd.GeoDataFrame(pd.concat([nd, add], ignore_index=True), crs=ed.crs)
    print(f"  unterteilt: {len(ed)} -> {len(out)} Detailsegmente, {len(new_nodes)} neue Knoten")
    return es, nd, out


def _cache_dir(a):
    return Path(a.cache_dir) if a.cache_dir else Path(a.out_dir) / "_cache"


def prep(a):
    """Geodaten einmal laden und je Sektion den Korridorausschnitt ablegen."""
    import generate_section_link_length_variants as g
    s04 = g._import_script04()
    print("GPKGs laden ...", flush=True)
    ns, es = s04.load_local_osm_file(str(SIMPLIFIED))
    nd, ed = s04.load_local_osm_file(str(DETAILED))
    cache = _cache_dir(a)
    cache.mkdir(parents=True, exist_ok=True)
    for lab in _labels(a.sections_dir):
        n, l = g.load_matsim_network(Path(a.sections_dir) / f"section_{lab}_100km.xml.gz")
        poly = g.build_route_corridor(n, l)
        s = es.iloc[es.sindex.query(poly, predicate="intersects")].sort_index()
        d = ed.iloc[ed.sindex.query(poly, predicate="intersects")].sort_index()
        # Detailsegmente aller gefilterten Kanten (auch ausserhalb des Korridors),
        # sonst fehlt langen Kanten am Korridorrand ein Teil ihrer Kette
        key = set(zip(s["u"], s["v"], s["key"]))
        full = ed[[k in key for k in zip(ed["s_u"], ed["s_v"], ed["s_key"])]]
        d = ed.loc[d.index.union(full.index)]
        ids = set(d["u"]) | set(d["v"])
        pts = nd[nd["osmid"].isin(ids)]
        with open(cache / f"{lab}.pkl", "wb") as f:
            pickle.dump((ns.iloc[:0], s, pts, d), f)
        print(f"  {lab}: {len(s)} Kanten, {len(d)} Detailsegmente, {len(pts)} Knoten", flush=True)


def worker(a):
    import generate_section_link_length_variants as g
    s04 = g._import_script04()
    with open(_cache_dir(a) / f"{a.section}.pkl", "rb") as f:
        ns, es, nd, ed = pickle.load(f)
    if a.densify:
        es, nd, ed = densify(es, nd, ed, a.densify)
    # intersects() im Generator darf die Randsegmente nicht wieder verwerfen
    import pandas as pd
    orig = type(ed).intersects
    type(ed).intersects = lambda self, other, *x, **k: pd.Series(True, index=self.index)
    res = g.generate_variants_for_section(
        section_label=a.section,
        section_path=str(Path(a.sections_dir) / f"section_{a.section}_100km.xml.gz"),
        link_lengths=LADDER, dtm=s04.load_dtm(str(g.DTM_PATH)), script04=s04,
        gdf_nodes_simplified=ns, gdf_edges_simplified=es,
        gdf_nodes_detailed=nd, gdf_edges_detailed=ed, output_dir=Path(a.out_dir))
    type(ed).intersects = orig
    pd.DataFrame(res).to_csv(Path(a.out_dir) / f"variants_summary_{a.section}.csv", index=False)
    print(f"FERTIG {a.section} {len(res)}/{len(LADDER)}", flush=True)


def gen(a):
    logs = Path(a.out_dir) / "_logs"
    logs.mkdir(parents=True, exist_ok=True)

    def run(lab):
        for attempt in (1, 2, 3):      # numpy-Import haengt unter Py 3.14 sporadisch
            env = dict(os.environ, PYTHONHASHSEED="0", PYTHONIOENCODING="utf-8",
                       OPENBLAS_NUM_THREADS="1")
            with open(logs / f"gen_{lab}_{attempt}.log", "w", encoding="utf-8") as f:
                try:
                    subprocess.run([sys.executable, __file__, "worker", "--section", lab,
                                    "--sections-dir", a.sections_dir, "--out-dir", a.out_dir,
                                    "--densify", str(a.densify)]
                                   + (["--cache-dir", a.cache_dir] if a.cache_dir else []),
                                   stdout=f, stderr=subprocess.STDOUT, env=env,
                                   timeout=WORKER_TIMEOUT_S)
                except subprocess.TimeoutExpired:
                    pass
            have = [L for L in LADDER
                    if (Path(a.out_dir) / f"section_{lab}_{L}m.xml.gz").exists()]
            if len(have) == len(LADDER):
                break
        print(f"  {lab}: {len(have)}/{len(LADDER)} Varianten (Versuch {attempt}), "
              f"fehlend {sorted(set(LADDER) - set(have))}", flush=True)
        return len(have)

    with ThreadPoolExecutor(a.workers) as pool:
        n = list(pool.map(run, _labels(a.sections_dir)))
    print(f"Varianten: {sum(n)} von {len(n) * len(LADDER)}")


def sim(a):
    import run_section_energy_analysis as r
    labs = _labels(a.sections_dir)
    if a.jar:
        r.DEFAULT_JAR = Path(a.jar).resolve()
    r.LINK_LENGTHS = LADDER
    r.SECTIONS = labs
    for i, s in enumerate(labs):
        r.SECTION_COLORS[s] = r._quantile_color(i, len(labs))
        r.SECTION_LABELS[s] = s.upper()
        r.SECTION_LINESTYLES_LOADED[s], r.SECTION_LINESTYLES_EMPTY[s] = "-", "--"
    sys.argv = ["run_section_energy_analysis.py", "--skip-generation",
                "--variants-dir", a.out_dir, "--sections-dir", a.sections_dir,
                "--output-dir", a.out_dir, "--workers", str(a.workers)]
    r.main()


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["prep", "worker", "gen", "sim"])
    ap.add_argument("--sections-dir", required=True, help="Referenzen section_<label>_100km.xml.gz")
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--section")
    ap.add_argument("--densify", type=float, default=0.0,
                    help="gerade OSM-Segmente auf hoechstens so viele Meter unterteilen (0 = aus)")
    ap.add_argument("--cache-dir", help="Geodaten-Ausschnitte eines anderen Laufs mitnutzen")
    ap.add_argument("--jar", help="feste JAR statt der im Projektordner (kann sich während des Laufs ändern)")
    ap.add_argument("--gpkg-prefix", help="anderer OSM-Stand, z. B. data/germany_osm20260101")
    ap.add_argument("--workers", type=int, default=10)
    args = ap.parse_args()
    if args.gpkg_prefix:
        SIMPLIFIED = Path(args.gpkg_prefix + "_simplified_DF.gpkg").resolve()
        DETAILED = Path(args.gpkg_prefix + "_detailed_sorted_DF.gpkg").resolve()
    args.sections_dir = str(Path(args.sections_dir).resolve())
    args.out_dir = str(Path(args.out_dir).resolve())
    if args.cache_dir:
        args.cache_dir = str(Path(args.cache_dir).resolve())
    {"prep": prep, "worker": worker, "gen": gen, "sim": sim}[args.cmd](args)
