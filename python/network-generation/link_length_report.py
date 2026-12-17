# -*- coding: utf-8 -*-
"""Auswertung zu link_length_check.py: Verbrauchsfehler, Kniepunkt und erfasster
Anstieg je maximaler Linklänge, getrennt nach Abschnittssätzen.

  python link_length_report.py --run-dir data/linklength_check_V8 \
      --sets paper new autobahn --old-run data/section_variants_20260817_V3
"""
import argparse
import gzip
import xml.etree.ElementTree as ET
from pathlib import Path

import numpy as np
import pandas as pd

from knee_point_analysis import fit_and_find_knee

REF = 25          # feinste gerechnete Stufe
KNEE_RANGE = (50, 700)   # Leiter der Paper-Auswertung


def chain_metrics(path):
    """Anstieg, Gefälle, Links einer Sektionskette (in Fahrtrichtung der Kette)."""
    N, nb, ln, sp = {}, {}, {}, {}
    for _, e in ET.iterparse(gzip.open(path)):
        if e.tag == "node":
            N[e.get("id")] = float(e.get("z"))
        elif e.tag == "link":
            a, b = e.get("from"), e.get("to")
            nb.setdefault(a, set()).add(b); nb.setdefault(b, set()).add(a)
            ln[frozenset((a, b))] = float(e.get("length"))
            sp[frozenset((a, b))] = float(e.get("freespeed"))
    ends = sorted(n for n, s in nb.items() if len(s) == 1)
    if len(ends) != 2:
        return None
    chain, prev = [ends[0]], None
    while len(chain) == 1 or chain[-1] != ends[1]:
        nxt = [n for n in nb[chain[-1]] if n != prev]
        if len(nxt) != 1 and len(chain) > 1:
            return None
        prev = chain[-1]; chain.append(nxt[0])
    L = np.array([ln[frozenset(p)] for p in zip(chain, chain[1:])])
    dz = np.diff([N[n] for n in chain])
    km = L.sum() / 1e3
    return dict(links=len(L), km=km, links_per_km=len(L) / km, link_mean=L.mean(), link_max=L.max(),
                climb_m_km=0.5 * np.abs(dz).sum() / km,
                g_abs=100 * np.abs(dz).sum() / L.sum(),
                share_over=float(L[L > 250.5].sum() / L.sum()))


def knees(df):
    out = []
    for (s, l), g in df[df.section != "flat"].groupby(["section", "loading"]):
        g = g[g.max_link_length.between(*KNEE_RANGE)].sort_values("max_link_length")
        _, _, kx, _ = fit_and_find_knee(g.max_link_length.values, g.kWh_per_km.values, 1.0)
        out.append(dict(section=s, loading=l, knee=kx))
    return pd.DataFrame(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", required=True)
    ap.add_argument("--sets", nargs="+", required=True)
    ap.add_argument("--old-run")
    a = ap.parse_args()
    run = Path(a.run_dir)
    E, M, K = [], [], []
    for s in a.sets:
        d = pd.read_csv(run / s / "energy_results_summary.csv")
        d["set"] = s; E.append(d)
        k = knees(d); k["set"] = s; K.append(k)
        for f in sorted((run / s).glob("section_*m.xml.gz")):
            _, sec, L = f.name[:-len(".xml.gz")].split("_")
            m = chain_metrics(f)
            if m:
                M.append(dict(set=s, section=sec, max_link_length=int(L[:-1]), **m))
    E = pd.concat(E); M = pd.DataFrame(M); K = pd.concat(K)
    P = E.pivot_table(index=["set", "section", "loading"], columns="max_link_length", values="kWh_per_km")
    err = 100 * (P.div(P[REF], axis=0) - 1)
    rel = 100 * (P.div(P[250], axis=0) - 1)
    err.to_csv(run / "fehler_gegen_25m.csv"); rel.to_csv(run / "relativ_zu_250m.csv")
    M.to_csv(run / "netzkennzahlen.csv", index=False); K.to_csv(run / "kniepunkte.csv", index=False)
    e = err[err.index.get_level_values("section") != "flat"]
    pd.set_option("display.width", 250)
    for s in a.sets:
        for l in ("empty", "loaded"):
            x = e.xs((s, l), level=("set", "loading"))
            print(f"\n== {s} / {l} ({len(x)} Abschnitte): Verbrauch gegen {REF} m [%]")
            print(pd.DataFrame({"Median": x.median(), "Mittel": x.mean(), "min": x.min(), "max": x.max(),
                                "MAE": x.abs().mean()}).T.round(2).to_string())
    print("\n== Kniepunkt [m]")
    print(K.groupby(["set", "loading"]).knee.describe()[["count", "min", "25%", "50%", "75%", "max"]].round(0).to_string())
    print("\n== Anstieg und Links je Stufe (Mittel)")
    g = M.groupby(["set", "max_link_length"])[["climb_m_km", "links_per_km", "link_mean", "share_over"]].mean()
    print(g.round(3).to_string())
    if a.old_run:
        o = pd.read_csv(Path(a.old_run) / "energy_results_summary.csv")
        ko = knees(o); kn = K[K.set == a.sets[0]]
        j = ko.merge(kn, on=["section", "loading"], suffixes=("_alt", "_neu"))
        j["diff"] = j.knee_neu - j.knee_alt
        print("\n== Kniepunkt alt gegen neu, gleiche Korridore")
        print(j.groupby("loading")[["knee_alt", "knee_neu", "diff"]].median().round(0).to_string())
        j.to_csv(run / "kniepunkte_alt_neu.csv", index=False)


if __name__ == "__main__":
    main()
