# -*- coding: utf-8 -*-
"""Kniepunkt der maximalen Linklänge als Nutzen gegen Aufwand.

Nutzen = Verbrauch (kWh/km, beladen), Aufwand = Links je km des Abschnitts.
Beide Achsen werden auf den ausgewerteten Bereich normiert, das Knie ist die
Stufe mit dem größten Abstand unter der Verbindungslinie der Endpunkte
(Kneedle-Kriterium ohne Spline, daher immer eine gerechnete Stufe).

  python link_length_knee.py --run-dir data/linklength_check_V8
"""
import argparse
from pathlib import Path

import numpy as np
import pandas as pd

BEREICH = (50, 700)      # wie im eingereichten Paper
BEREICHE = [(50, 500), (50, 700), (50, 1000), (25, 700), (25, 1000)]


def knie(L, links, e):
    """Linklänge am Knie (Min-Max-Normierung wie bei Kneedle)."""
    L, links, e = np.asarray(L, float), np.asarray(links, float), np.asarray(e, float)
    x = (links - links.min()) / (links.max() - links.min())
    y = (e - e.min()) / (e.max() - e.min())
    return float(L[np.argmax(y - x)])


def lade(run, satz):
    e = pd.read_csv(run / satz / "energy_results_summary.csv")
    e = e[(e.section != "flat") & (e.loading == "loaded")]
    m = pd.read_csv(run / "netzkennzahlen.csv")
    m = m[m.set == satz]
    E = e.pivot(index="section", columns="max_link_length", values="kWh_per_km")
    N = m.pivot(index="section", columns="max_link_length", values="links_per_km")
    assert set(E.index) == set(N.index), "Abschnitte fehlen"
    return E, N.loc[E.index]


def knie_je_abschnitt(E, N, lo, hi):
    c = [x for x in E.columns if lo <= x <= hi]
    return pd.Series({s: knie(c, N.loc[s, c], E.loc[s, c]) for s in E.index})


def gew_quantil(k, w, q):
    """Gewichtetes Quantil: kleinste Stufe, bis zu der mindestens der Anteil q
    des Gewichts liegt (daher immer eine gerechnete Stufe)."""
    k = k.sort_values(kind="stable")
    c = w.loc[k.index].cumsum() / w.sum()
    return float(k[c >= q - 1e-12].iloc[0])


def steigung(run):
    """Mittlere absolute Steigung je Abschnitt (nur Satz final), Gewicht im Boxplot."""
    return pd.read_csv(run / "selection_final" / "selected_sections_features.csv").set_index("section").g_abs_mean


def mittlere_kurve(E, N, lo, hi):
    c = [x for x in E.columns if lo <= x <= hi]
    rel = 100 * (E.div(E[200], axis=0) - 1)[c].mean()
    return knie(c, N[c].mean(), rel)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", type=Path, required=True)
    ap.add_argument("--sets", nargs="+", default=["final", "paper", "autobahn"])
    a = ap.parse_args()
    out = a.run_dir / "auswertung"
    out.mkdir(exist_ok=True)
    zeilen, einzel = [], []
    for s in a.sets:
        E, N = lade(a.run_dir, s)
        for lo, hi in BEREICHE:
            c = [x for x in E.columns if lo <= x <= hi]
            k = knie_je_abschnitt(E, N, lo, hi)
            zeilen.append(dict(satz=s, bereich=f"{lo}-{hi}", median=k.median(), q1=k.quantile(.25),
                               q3=k.quantile(.75), min=k.min(), max=k.max(), randtreffer=int(k.isin([min(c), max(c)]).sum()),
                               knie_mittlere_kurve=mittlere_kurve(E, N, lo, hi)))
            if s == "final":
                g = steigung(a.run_dir).loc[k.index]
                zeilen[-1].update({f"gew_{n}": gew_quantil(k, g, q) for n, q in (("q1", .25), ("median", .5), ("q3", .75))})
            if (lo, hi) == BEREICH:
                einzel.append(pd.DataFrame(dict(satz=s, section=k.index, knie_m=k.values)))
    t = pd.DataFrame(zeilen)
    t.to_csv(out / "knie_nutzen_aufwand.csv", index=False)
    pd.concat(einzel).to_csv(out / "knie_je_abschnitt.csv", index=False)
    print(t.to_string(index=False))


if __name__ == "__main__":
    main()
