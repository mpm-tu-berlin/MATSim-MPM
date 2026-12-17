# -*- coding: utf-8 -*-
"""Abbildungen zu link_length_knee.py: Paper-Figur (TikZ, gleicher Aufbau wie
eingereicht) und Knie der mittleren Kurve über dem Aufwand.

  python link_length_knee_plots.py --run-dir data/linklength_check_V8 --version V1
"""
import argparse
import re
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import pandas as pd

from link_length_knee import BEREICH, gew_quantil, knie, knie_je_abschnitt, lade
from plot_sections_germany_map import germany_paths, load_dem, load_routes, make_map
from plot_tikz_fig34 import schreibe_fig3

# Versatz der Nummern in Grad (lon, lat), Schlüssel = Nummer nach sigma_g
KARTE_OFFSETS = {12: (-0.45, -0.10), 15: (0.40, 0.22), 18: (0.20, -0.30), 20: (0.10, -0.35)}


def karte(run, g, cache, ziel):
    """Wie die Karte im Paper, aber nach tatsächlichem sigma_g nummeriert."""
    nr = {s: i + 1 for i, s in enumerate(g.sigma_g.sort_values().index)}
    routes = sorted(((nr[s], s, x, y) for _, s, x, y in load_routes(run / "selection_final")),
                    key=lambda r: r[0])
    rings, clip = germany_paths(cache / "germany_border.geojson")
    make_map(routes, rings, clip, *load_dem(cache / "germany_dem_gmrt.tif"), out_stem=str(ziel),
             label_offsets=KARTE_OFFSETS, label_text={})


REF = 200  # Bezug aller Abweichungen = empfohlene Linklänge
BOXANTEIL = 0.096  # Boxhöhe / Achsenhöhe in der eingereichten Figur


def figur_anpassen(pfad, k, g, empf=200, ymin=-16, ymax=7.5, y=5.2):
    """Aufbau wie eingereicht. Boxplot der Knie mit der mittleren Steigung
    gewichtet (gleiche Höhe wie eingereicht), Linie bei der empfohlenen Länge."""
    z = [t for t in pfad.read_text(encoding="utf-8").splitlines() if not t.startswith((r"\draw", r"\node"))]
    i = next(n for n, t in enumerate(z) if t.startswith(r"\addlegendentry{250"))
    z[i - 2:i + 1] = [rf"\addplot[dashed, black, no marks, line width=0.7pt] coordinates {{({empf},{ymin}) ({empf},{ymax})}};",
                      rf"\addlegendentry{{{empf}\,m (recommended)}}"]
    z = [re.sub(r"ymin=-[\d.]+, ymax=[\d.]+", f"ymin={ymin}, ymax={ymax}", t) for t in z]
    z = [t.replace("{50,100,250,500,1000}", "{50,100,200,500,1000}") for t in z]
    q1, med, q3 = (gew_quantil(k, g, q) for q in (.25, .5, .75))
    lo, hi = k.min(), k.max()
    bh = BOXANTEIL * (ymax - ymin) / 2
    s, p = r"\draw[black!75, line width=0.6pt]", lambda x, d=0: f"(axis cs:{x:.0f},{y + d:.2f})"
    neu = [rf"\draw[black!75, fill=black!8, line width=0.6pt] {p(q1, -bh)} rectangle {p(q3, bh)};",
           rf"\draw[black!75, line width=0.9pt] {p(med, -bh)} -- {p(med, bh)};",
           f"{s} {p(lo)} -- {p(q1)};", f"{s} {p(q3)} -- {p(hi)};",
           f"{s} {p(lo, -bh / 2)} -- {p(lo, bh / 2)};", f"{s} {p(hi, -bh / 2)} -- {p(hi, bh / 2)};",
           rf"\node[black!75, font=\scriptsize, anchor=west, align=left] at {p(hi + 10)} {{knees, weighted\\by mean grade}};"]
    e = next(n for n, t in enumerate(z) if t.startswith(r"\end{axis}"))
    pfad.write_text("\n".join(z[:e] + neu + z[e:]) + "\n", encoding="utf-8")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", type=Path, required=True)
    ap.add_argument("--version", default="V1")
    ap.add_argument("--cache-dir", type=Path, default=Path("data/_map_cache"),
                    help="germany_dem_gmrt.tif und germany_border.geojson, siehe plot_sections_germany_map.py")
    ap.add_argument("--skip-map", action="store_true", help="Karte nicht neu zeichnen")
    a = ap.parse_args()
    out = a.run_dir / "auswertung"
    ziel = [out / f"sensitivity_knee_tikz_{a.version}.tex", out / f"knie_nutzen_aufwand_{a.version}.pdf"]
    if any(z.exists() for z in ziel):
        raise SystemExit("Version existiert bereits, bitte --version erhöhen")

    E, N = lade(a.run_dir, "final")
    g = pd.read_csv(a.run_dir / "selection_final" / "selected_sections_features.csv").set_index("section")
    if not a.skip_map:
        karte(a.run_dir, g, a.cache_dir, out / f"fig_route_map_V8_{a.version}")
    k = knie_je_abschnitt(E, N, *BEREICH)
    df = pd.read_csv(a.run_dir / "final" / "energy_results_summary.csv")
    kd = pd.DataFrame(dict(section=k.index, loading="loaded", knee_link_length_m=k.values,
                           g_abs_mean=g.g_abs_mean.loc[k.index].values))
    schreibe_fig3(df[df.max_link_length >= 50], kd, None, ziel[0], ref=REF)

    figur_anpassen(ziel[0], k, g.g_abs_mean.loc[k.index])

    c = [x for x in E.columns if BEREICH[0] <= x <= BEREICH[1]]
    x = (N[c].mean() / N[250].mean()).values
    y = 100 * (E.div(E[REF], axis=0) - 1)[c].mean().values
    kn = knie(c, x, y)
    plt.rcParams.update({"font.family": "serif", "mathtext.fontset": "stix", "pdf.fonttype": 42,
                         "font.serif": ["Times New Roman", "STIXGeneral"], "font.size": 8})
    fig, ax = plt.subplots(figsize=(3.5, 2.4))
    ax.grid(color="0.9", lw=0.5)
    ax.set_axisbelow(True)
    ax.plot([x[0], x[-1]], [y[0], y[-1]], color="0.55", lw=0.8, ls="--")
    ax.plot(x, y, color="black", lw=1.4, marker="o", ms=3.5)
    i = c.index(int(kn))
    ax.plot(x[i], y[i], marker="o", ms=8, mfc="none", mec="black", mew=1)
    for L, xi, yi in zip(c, x, y):
        ax.annotate(f"{L} m" + (" (knee)" if L == kn else ""), (xi, yi), xytext=(-5, 4),
                    textcoords="offset points", ha="right", fontsize=7, color="0.2")
    ax.set_xlim(0.1, 2.55)
    ax.set_ylim(min(y) - 0.4, max(y) + 0.5)
    ax.set_xlabel("Number of links relative to 250 m network")
    ax.set_ylabel("Mean consumption deviation\nfrom 200 m grid (%)")
    for s in ("top", "right"):
        ax.spines[s].set_visible(False)
    fig.tight_layout(pad=0.3)
    fig.savefig(ziel[1])
    fig.savefig(ziel[1].with_suffix(".png"), dpi=300)
    print("geschrieben:", *ziel)


if __name__ == "__main__":
    main()
