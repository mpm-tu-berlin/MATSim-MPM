# -*- coding: utf-8 -*-
"""Netz auf die größte stark zusammenhängende Komponente beschränken.

Entspricht dem MATSim NetworkCleaner: Danach gibt es von jedem Knoten eine Route
zu jedem anderen. Entfernt werden v. a. Einbahnstummel an der Staatsgrenze und
dort, wo die Straße in eine nicht enthaltene Straßenklasse übergeht. Höhen,
Längen und alle übrigen Attribute bleiben unverändert.

  python clean_network.py data/germany_network_250m_V8.xml.gz [weitere ...]
Ausgabe: <name>_clean.xml.gz
"""
import gzip
import re
import sys
from pathlib import Path

import numpy as np
from scipy.sparse import csr_matrix
from scipy.sparse.csgraph import connected_components

NODE = re.compile(r'<node id="([^"]+)"')
LINK = re.compile(r'<link id="[^"]+" from="([^"]+)" to="([^"]+)" length="([^"]+)"')


def clean(path):
    path = Path(path)
    out = path.with_name(path.name.replace(".xml.gz", "_clean.xml.gz"))
    ids, u, v, km = {}, [], [], []
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for z in f:
            if m := NODE.search(z):
                ids[m[1]] = len(ids)
            elif m := LINK.search(z):
                u.append(ids[m[1]]); v.append(ids[m[2]]); km.append(float(m[3]) / 1000)
    g = csr_matrix((np.ones(len(u)), (u, v)), shape=(len(ids), len(ids)))
    _, comp = connected_components(g, directed=True, connection="strong")
    keep = comp == np.bincount(comp).argmax()
    u, v, km = np.array(u), np.array(v), np.array(km)
    kl = keep[u] & keep[v]
    with gzip.open(path, "rt", encoding="utf-8") as f, \
            gzip.open(out, "wt", encoding="utf-8", newline="\n") as o:
        nn = nl = 0
        for z in f:
            if m := NODE.search(z):
                if "/>" not in z:
                    raise SystemExit("mehrzeilige Knoten werden nicht unterstützt")
                if not keep[ids[m[1]]]:
                    continue
                nn += 1
            elif m := LINK.search(z):
                raus = not (keep[ids[m[1]]] and keep[ids[m[2]]])
                nl += not raus
                while "/>" not in z and "</link>" not in z:     # Link mit Unterelementen
                    if not raus:
                        o.write(z)
                    z = next(f)
                    if "</link>" in z:
                        break
                    if "/>" in z:      # Unterelement, Link noch offen
                        while "</link>" not in z:
                            if not raus:
                                o.write(z)
                            z = next(f)
                        break
                if raus:
                    continue
            o.write(z)
    assert nn == keep.sum() and nl == kl.sum()
    print(f"{out.name}: {nn} Knoten, {nl} Links, {km[kl].sum():.0f} km "
          f"(entfernt: {len(ids) - nn} Knoten, {len(km) - nl} Links, {km[~kl].sum():.0f} km)", flush=True)


if __name__ == "__main__":
    for p in sys.argv[1:]:
        clean(p)
