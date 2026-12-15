import osmnx as ox
import pandas as pd
from tqdm import tqdm
import os
import re
import hashlib
import datetime as _dt

# Geofabrik-Extrakt (vertrauenswuerdige Quelle, taeglich aktualisiert, datiert).
GEOFABRIK_GERMANY_URL = "https://download.geofabrik.de/europe/germany-latest.osm.pbf"
DEFAULT_HIGHWAY_FILTER = '["highway"~"motorway|motorway_link|trunk|trunk_link|primary|primary_link"]'

# Staatsgrenze Deutschland (OSM-Relation, admin_level=2, inkl. Hoheitsgewaesser).
GERMANY_BORDER_RELATION = 51477
# Grenzknoten: vorhandener OSM-Knoten wird bis zu diesem Abstand zur Grenze genutzt,
# sonst wird am Schnittpunkt ein neuer eingefuegt.
BORDER_SNAP_M = 0.5
# IDs neuer Grenzknoten, weit oberhalb der vergebenen OSM-Knoten-IDs (~1e10).
BORDER_NODE_ID_BASE = 9_000_000_000_000


def _highway_regex_from_filter(highway_types):
    """Overpass-Filter '["highway"~"a|b|c"]' -> kompilierter Regex ueber den highway-Wert.
    Damit bleibt die Strassenklassen-Definition EINE Stelle (highway_types), egal ob
    Overpass oder PBF-Eingang genutzt wird."""
    m = re.search(r'\["highway"~"([^"]+)"\]', highway_types)
    if not m:
        raise ValueError(f"highway_types nicht als Overpass-Regex-Filter erkennbar: {highway_types}")
    return re.compile(f"^(?:{m.group(1)})$")


def download_geofabrik(url=GEOFABRIK_GERMANY_URL, dest="data/germany-latest.osm.pbf",
                       chunk_mb=16, verify_md5=True):
    """Laedt einen Geofabrik-PBF-Extrakt (streaming) nach `dest` und schreibt eine
    Herkunftsdatei `<dest>.source.txt` (URL, Last-Modified des Servers, MD5,
    Download-Zeitpunkt). Liegt `dest` schon vor, wird nichts geladen.
    Rueckgabe: Pfad zum PBF."""
    import requests
    if os.path.exists(dest) and os.path.getsize(dest) > 0:
        print(f"PBF vorhanden, kein Download: {dest}")
        return dest
    os.makedirs(os.path.dirname(dest) or ".", exist_ok=True)
    part = dest + ".part"
    print(f"Lade {url} -> {dest} ...")
    with requests.get(url, stream=True, timeout=(30, 300),
                      headers={"User-Agent": "MATSim-MPM network-generation (requests)"}) as r:
        r.raise_for_status()
        total = int(r.headers.get("Content-Length", 0))
        last_mod = r.headers.get("Last-Modified", "")
        md5 = hashlib.md5()
        with open(part, "wb") as fh, tqdm(total=total, unit="B", unit_scale=True, desc="PBF") as bar:
            for chunk in r.iter_content(chunk_size=chunk_mb * 1024 * 1024):
                fh.write(chunk)
                md5.update(chunk)
                bar.update(len(chunk))
    md5_hex = md5.hexdigest()
    os.replace(part, dest)   # Download ist komplett; erst sichern, dann pruefen
    if verify_md5:
        ref = None
        try:
            txt = requests.get(url + ".md5", timeout=60).text.split()
            if txt and re.fullmatch(r"[0-9a-f]{32}", txt[0].strip()):
                ref = txt[0].strip()
        except Exception as e:  # Netz-/Proxy-Fehler: nur warnen, Download bleibt
            print(f"WARNUNG: MD5-Datei nicht abrufbar ({e})")
        if ref is None:
            print(f"WARNUNG: keine gueltige Server-MD5 erhalten; Download-MD5 = {md5_hex}")
        elif ref != md5_hex:
            os.remove(dest)
            raise RuntimeError(f"MD5 stimmt nicht: Server {ref}, Download {md5_hex}; Datei verworfen")
        else:
            print(f"MD5 geprueft: {md5_hex}")
    try:   # OSM-Datenstand aus dem PBF-Header (unabhaengig vom Server-Datum)
        import osmium
        osm_ts = osmium.FileProcessor(dest).header.get("osmosis_replication_timestamp")
    except Exception:
        osm_ts = ""
    with open(dest + ".source.txt", "w", encoding="utf-8") as fh:
        fh.write(f"url: {url}\nlast_modified_server: {last_mod}\nmd5: {md5_hex}\n"
                 f"osm_data_timestamp: {osm_ts}\n"
                 f"downloaded_utc: {_dt.datetime.now(_dt.timezone.utc).isoformat(timespec='seconds')}\n"
                 f"size_bytes: {os.path.getsize(dest)}\n")
    return dest


def filter_pbf_to_osm(pbf_path, out_osm, highway_types=DEFAULT_HIGHWAY_FILTER):
    """Filtert einen OSM-PBF-Extrakt auf die Strassenklassen aus `highway_types`
    (ways mit passendem highway-Tag + alle von ihnen referenzierten Knoten) und
    schreibt das Ergebnis als OSM-XML (.osm oder .osm.bz2), das `ox.graph_from_xml`
    lesen kann. Entspricht fachlich dem Overpass-Query
    `way["highway"~"..."](poly);>;` aus dem bisherigen Download-Pfad.
    Rueckgabe: Pfad der gefilterten Datei."""
    import osmium
    rx = _highway_regex_from_filter(highway_types)
    if os.path.exists(out_osm) and os.path.getmtime(out_osm) >= os.path.getmtime(pbf_path):
        print(f"Gefilterte OSM-Datei vorhanden: {out_osm}")
        return out_osm
    print(f"Filtere {pbf_path} auf {rx.pattern} -> {out_osm} ...")
    n_ways = 0
    # BackReferenceWriter: schreibt die hinzugefuegten Ways und zieht die referenzierten
    # Knoten in einem zweiten Lesedurchlauf automatisch aus `ref_src` nach.
    with osmium.BackReferenceWriter(out_osm, ref_src=pbf_path, overwrite=True) as writer:
        fp = osmium.FileProcessor(pbf_path, osmium.osm.WAY).with_filter(osmium.filter.KeyFilter("highway"))
        for way in tqdm(fp, desc="Ways filtern", unit="way"):
            if rx.match(way.tags.get("highway", "")):
                writer.add(way)
                n_ways += 1
    print(f"{n_ways} Ways uebernommen -> {out_osm}")
    with open(out_osm + ".source.txt", "w", encoding="utf-8") as fh:
        fh.write(f"pbf: {pbf_path}\nhighway_filter: {highway_types}\nways: {n_ways}\n"
                 f"filtered_utc: {_dt.datetime.now(_dt.timezone.utc).isoformat(timespec='seconds')}\n")
    return out_osm


def get_first_edge(gdf):
    """Gibt die erste Zeile und deren Index zurück."""
    index = gdf.index[0]
    row = gdf.loc[index]
    return index, row

def find_matching_osmids(first_coords, all_coords, gdf_detailed):
    return gdf_detailed[
        (gdf_detailed['start'] == first_coords) &
        (gdf_detailed['end'].isin(all_coords))
        ]

def filter_detailed_edges(gdf_detailed, osmid, reversed_val):
    if isinstance(reversed_val, list):
        return gdf_detailed[gdf_detailed['osmid'] == osmid]
    else:
        return gdf_detailed[
            (gdf_detailed['osmid'] == osmid) &
            (gdf_detailed['reversed'] == reversed_val)
            ]
def normalize_reversed_flags(gdf_edges_simplified, starts_by_osmid, ends_by_osmid):
    import pandas as pd
    from pandas.api.types import is_list_like

    def to_osmid_list(x):
        if is_list_like(x) and not isinstance(x, (str, bytes)):
            return list(x)
        return [x]

    def is_false_true_list(x):
        return (is_list_like(x) and not isinstance(x, (str, bytes))
                and len(x) == 2 and bool(x[0]) is False and bool(x[1]) is True)

    def xy5_tuple(pt):
        return (round(pt[0], 5), round(pt[1], 5))

    # Hilfsspalten
    if 'first5' not in gdf_edges_simplified.columns:
        gdf_edges_simplified['first5'] = gdf_edges_simplified['geometry'].apply(lambda g: xy5_tuple(g.coords[0]))
    if 'last5' not in gdf_edges_simplified.columns:
        gdf_edges_simplified['last5'] = gdf_edges_simplified['geometry'].apply(lambda g: xy5_tuple(g.coords[-1]))

    # Gegenstück-Lookup (OSMID-Satz + Start/Ende)
    def osmid_key_set(x):
        return frozenset(to_osmid_list(x))

    key_rows = []
    for idx, r in gdf_edges_simplified.iterrows():
        key_rows.append((idx, osmid_key_set(r['osmid']), r['first5'], r['last5']))
    key_df = pd.DataFrame(key_rows, columns=['idx', 'osmids', 's5', 'e5'])
    key_lookup = {(osmids, s5, e5): idx for idx, osmids, s5, e5 in key_df.itertuples(index=False)}

    # --- WICHTIG: live über Indizes iterieren, keinen Snapshot verarbeiten ---
    mask_ft = gdf_edges_simplified['reversed'].apply(is_false_true_list)
    idx_list = list(gdf_edges_simplified.index[mask_ft])

    for idx in idx_list:
        # Skip, wenn zwischenzeitlich schon festgelegt (weil Gegenstück uns schon gesetzt hat)
        cur_val = gdf_edges_simplified.at[idx, 'reversed']
        if not is_false_true_list(cur_val):
            continue

        row = gdf_edges_simplified.loc[idx]
        osmid_list = to_osmid_list(row['osmid'])
        s_start, s_end = row['first5'], row['last5']

        # Vergleichsbasis
        available_starts, available_ends = set(), set()
        for os in osmid_list:
            if os in starts_by_osmid:
                available_starts |= starts_by_osmid[os]
            if os in ends_by_osmid:
                available_ends   |= ends_by_osmid[os]

        if not available_starts and not available_ends:
            continue

        # 1) Bevorzugte, eindeutige Entscheidung über beide Enden:
        decision = None
        if (s_start in available_starts) and (s_end in available_ends):
            decision = False  # forward
        elif (s_start in available_ends) and (s_end in available_starts):
            decision = True   # reversed

        # 2) Falls noch unentschieden, alte Heuristik:
        if decision is None:
            if s_start in available_starts:
                decision = False
            elif s_start in available_ends:
                decision = True
            else:
                continue  # keine Änderung

        # aktuelle Edge festschreiben
        gdf_edges_simplified.at[idx, 'reversed'] = decision

        # Gegenstück finden und – wenn noch [False, True] – Gegenteil setzen
        key_cur = (osmid_key_set(row['osmid']), row['first5'], row['last5'])
        key_rev = (key_cur[0], key_cur[2], key_cur[1])
        opp_idx = key_lookup.get(key_rev)

        if opp_idx is not None:
            opp_val = gdf_edges_simplified.at[opp_idx, 'reversed']
            if is_false_true_list(opp_val):
                gdf_edges_simplified.at[opp_idx, 'reversed'] = (not decision)

    return gdf_edges_simplified



def _sort_detailed_legacy(gdf_edges_simplified, gdf_edges_detailed, total_detailed_length):
    """ORIGINAL-Sortierschleife (unveraendert extrahiert). O(n^2)-artig durch
    Full-Scans + pd.concat pro Iteration — fuer Deutschland ~100+ h. Bleibt als
    Referenz fuer Aequivalenz-Tests erhalten. Rueckgabe: (result_gdf, delete_mask)."""
    edge_mask_to_be_deleted = []

    pbar = tqdm(total=total_detailed_length, desc="Sorting progress", unit="m", mininterval=1, maxinterval=1)

    result_gdf = None
    while not gdf_edges_simplified.empty:

        index, row = get_first_edge(gdf_edges_simplified)
        geometry = row['geometry']

        first_coords = geometry.coords[0]
        all_coords = list(geometry.coords)

        matching_candidates = find_matching_osmids(first_coords, all_coords, gdf_edges_detailed)

        if matching_candidates.empty:
            edge_mask_to_be_deleted.append(index)
            gdf_edges_simplified = gdf_edges_simplified.drop(index=index)
            continue

        matching_osmid = matching_candidates['osmid'].iloc[0]
        detailed_edges = filter_detailed_edges(gdf_edges_detailed, matching_osmid, row['reversed'])

        if len(detailed_edges) == 1:
            if result_gdf is None:
                result_gdf = detailed_edges.copy()
            else:
                result_gdf = pd.concat([result_gdf, detailed_edges], ignore_index=True)
            counter = 1
        else:
            simplified_geometries_coords = gdf_edges_simplified.loc[
                gdf_edges_simplified['osmid'].apply(
                    lambda x: matching_osmid in x if isinstance(x, list) else x == matching_osmid),
                'geometry'
            ]

            if not simplified_geometries_coords.empty:
                simplified_geometries_coords = simplified_geometries_coords.iloc[0].coords
            else:
                edge_mask_to_be_deleted.append(gdf_edges_simplified.index[0])
                gdf_edges_simplified = gdf_edges_simplified.iloc[1:]
                continue

            detailed_edges_coords = {idx: (geom.coords[0][0], geom.coords[0][1]) for idx, geom in
                                     detailed_edges['geometry'].items()}

            matching_indices = []
            for coord in simplified_geometries_coords:
                if coord in detailed_edges_coords.values():
                    matching_indices.append(
                        list(detailed_edges_coords.keys())[list(detailed_edges_coords.values()).index(coord)]
                    )

            detailed_edges = detailed_edges.loc[matching_indices]

            if result_gdf is None:
                result_gdf = detailed_edges.copy()
            else:
                result_gdf = pd.concat([result_gdf, detailed_edges], ignore_index=True)

            counter = len(matching_indices)

        if isinstance(gdf_edges_simplified.iloc[0]['osmid'], list) and len(gdf_edges_simplified.iloc[0]['osmid']) == 1 or not isinstance(gdf_edges_simplified.iloc[0]['osmid'], list):
            gdf_edges_simplified = gdf_edges_simplified.iloc[1:]
        else:
            if not gdf_edges_simplified.iloc[0]['geometry'].is_empty and counter < len(gdf_edges_simplified.iloc[0]['geometry'].coords):
                if counter + 1 != len(gdf_edges_simplified.iloc[0]['geometry'].coords):
                    gdf_edges_simplified.iloc[0, gdf_edges_simplified.columns.get_loc('geometry')] = \
                        type(gdf_edges_simplified.iloc[0]['geometry'])(list(gdf_edges_simplified.iloc[0]['geometry'].coords)[counter:])
                else:
                    gdf_edges_simplified = gdf_edges_simplified.iloc[1:]

            if not gdf_edges_simplified.empty:
                gdf_edges_simplified.at[gdf_edges_simplified.index[0], 'osmid'] = (
                    [os for os in gdf_edges_simplified.iloc[0]['osmid'] if os != matching_osmid]
                    if isinstance(gdf_edges_simplified.iloc[0]['osmid'], list)
                    else (None if gdf_edges_simplified.iloc[0]['osmid'] == matching_osmid else gdf_edges_simplified.iloc[0]['osmid'])
                )

            if isinstance(gdf_edges_simplified.iloc[0]['osmid'], list):
                if gdf_edges_simplified.iloc[0]['osmid'] in [None, []]:
                    gdf_edges_simplified = gdf_edges_simplified.iloc[1:]

        update_value = round(detailed_edges['length'].sum())
        pbar.update(update_value)

    pbar.close()
    return result_gdf, edge_mask_to_be_deleted


def _sort_detailed_fast(gdf_edges_simplified, gdf_edges_detailed, total_detailed_length):
    """Semantisch identischer, indexbasierter Ersatz fuer _sort_detailed_legacy.

    Gleiche Ausgabe (Zeilen, Reihenfolge, Loeschmaske), aber O(~n) statt O(n^2):
      - Hash-Indizes (start-Koordinate, osmid, (osmid, reversed)) statt Full-Scans
        ueber gdf_edges_detailed pro Iteration,
      - FIFO-Queue statt DataFrame-Drop/iloc[1:] (die Schleife entfernt Zeilen
        ausschliesslich am Kopf und mutiert nur die Kopfzeile),
      - Positionsliste + EIN gdf.iloc[...] am Ende statt pd.concat pro Iteration.

    Bewusst repliziertes Original-Verhalten (bug-fuer-bug, per A5-Test verifiziert):
      - Nach einem Kopf-Drop im Geometrie-Zweig wird der osmid-Strip auf die
        NAECHSTE Zeile angewendet (wie im Original).
      - Der osmid-Scan nimmt die ERSTE Zeile der aktuellen Restmenge in Reihenfolge.
      - matching_indices kann Duplikate enthalten (Koordinaten-Mehrfachtreffer).
    Einzige gewollte Abweichung: laeuft die Queue leer, wird sauber beendet,
    wo das Original mit IndexError abstuerzen wuerde."""
    from collections import deque, defaultdict

    starts = gdf_edges_detailed['start'].tolist()
    ends = gdf_edges_detailed['end'].tolist()
    osmids_det = gdf_edges_detailed['osmid'].tolist()
    revs_det = (gdf_edges_detailed['reversed'].tolist()
                if 'reversed' in gdf_edges_detailed.columns
                else [None] * len(starts))
    lengths_det = pd.to_numeric(gdf_edges_detailed['length'], errors='coerce').fillna(0.0).tolist()

    pos_by_start = defaultdict(list)
    pos_by_osmid = defaultdict(list)
    pos_by_osmid_rev = defaultdict(list)
    for p, s in enumerate(starts):
        pos_by_start[s].append(p)
        o, r = osmids_det[p], revs_det[p]
        try:
            pos_by_osmid[o].append(p)
            # rohe Werte als Keys: hash/eq von bool & np.bool_ sind identisch,
            # damit exakt dieselbe Match-Semantik wie pandas `==` im Original
            pos_by_osmid_rev[(o, r)].append(p)
        except TypeError:
            pass  # unhashbare osmid/reversed (Liste) — im detailed-Netz praktisch nicht vorhanden

    queue = deque(
        {'label': label, 'geometry': r['geometry'], 'osmid': r['osmid'], 'reversed': r['reversed']}
        for label, r in gdf_edges_simplified.iterrows())

    edge_mask_to_be_deleted = []
    order = []   # Detailed-POSITIONEN in Ergebnis-Reihenfolge (Duplikate erlaubt)
    stuck_labels = []
    prev_state = None
    pbar = tqdm(total=total_detailed_length, desc="Sorting progress", unit="m", mininterval=1, maxinterval=1)

    while queue:
        head = queue[0]
        # --- Stillstands-Guard (Altlast-Bug, Legacy identisch betroffen): Wenn
        # matching_osmid via Koordinaten-Kollision zu einer ANDEREN Zeile gehoert
        # (osmid-Strip am Kopf greift nie) UND counter >= Koordinatenzahl (keine
        # Geometrie-Aenderung), aendert eine Iteration NICHTS -> deterministische
        # Endlosschleife (Germany-Lauf 2026-07-02: 73 Gm "Fortschritt", MemoryError).
        # Zustand ist (Objekt, osmid-Laenge, Koordinatenzahl); unveraendert =>
        # Kante wie 'nicht matchbar' behandeln, Append der Pruef-Iteration zurueckrollen.
        state = (id(head),
                 len(head['osmid']) if isinstance(head['osmid'], list) else -1,
                 len(head['geometry'].coords))
        order_len_before = len(order)
        if state == prev_state:
            del order[prev_order_len:]
            edge_mask_to_be_deleted.append(head['label'])
            stuck_labels.append(head['label'])
            queue.popleft()
            prev_state = None
            continue
        prev_state = state
        prev_order_len = order_len_before

        geometry = head['geometry']
        first_coords = geometry.coords[0]
        all_set = set(geometry.coords)

        # find_matching_osmids: start == first_coords AND end in all_coords
        cand = [p for p in pos_by_start.get(first_coords, ()) if ends[p] in all_set]
        if not cand:
            edge_mask_to_be_deleted.append(head['label'])
            queue.popleft()
            continue

        matching_osmid = osmids_det[cand[0]]

        # filter_detailed_edges: reversed-Liste -> nur osmid; sonst osmid+reversed
        rv = head['reversed']
        if isinstance(rv, list):
            piece = pos_by_osmid.get(matching_osmid, [])
        else:
            try:
                piece = pos_by_osmid_rev.get((matching_osmid, rv), [])
            except TypeError:
                piece = []

        if len(piece) == 1:
            order.extend(piece)
            counter = 1
            sel = piece
        else:
            # ERSTE Zeile der aktuellen Restmenge, deren osmid matching_osmid enthaelt
            coords_iter = None
            for entry in queue:
                x = entry['osmid']
                hit = (matching_osmid in x) if isinstance(x, list) else (x == matching_osmid)
                if hit:
                    coords_iter = entry['geometry'].coords
                    break
            if coords_iter is None:
                edge_mask_to_be_deleted.append(head['label'])
                queue.popleft()
                continue

            cand_starts = [(starts[p][0], starts[p][1]) for p in piece]
            sel = []
            for coord in coords_iter:
                if coord in cand_starts:
                    sel.append(piece[cand_starts.index(coord)])
            order.extend(sel)
            counter = len(sel)

        # --- Kopfzeilen-Update (exakt wie Original, inkl. Folgezeilen-Effekt) ---
        osmid0 = queue[0]['osmid']
        if (isinstance(osmid0, list) and len(osmid0) == 1) or not isinstance(osmid0, list):
            queue.popleft()
        else:
            g0 = queue[0]['geometry']
            if (not g0.is_empty) and counter < len(g0.coords):
                if counter + 1 != len(g0.coords):
                    queue[0]['geometry'] = type(g0)(list(g0.coords)[counter:])
                else:
                    queue.popleft()

            if queue:
                o2 = queue[0]['osmid']
                queue[0]['osmid'] = ([os for os in o2 if os != matching_osmid]
                                     if isinstance(o2, list)
                                     else (None if o2 == matching_osmid else o2))
                if isinstance(queue[0]['osmid'], list) and queue[0]['osmid'] in [None, []]:
                    queue.popleft()

        pbar.update(round(sum(lengths_det[p] for p in sel)))

    pbar.close()
    if stuck_labels:
        print(f"WARNUNG: {len(stuck_labels)} simplified-Kante(n) durch Stillstands-Guard "
              f"verworfen (Koordinaten-Kollision, Endlosschleifen-Altlast); Beispiele: "
              f"{stuck_labels[:5]}")
    if not order:
        return None, edge_mask_to_be_deleted
    result_gdf = gdf_edges_detailed.iloc[order].reset_index(drop=True)
    return result_gdf, edge_mask_to_be_deleted


def _round_geoms_5(gdf, geom_type):
    """Geometrie-Koordinaten auf 5 Nachkommastellen runden (wie im Altpfad)."""
    gdf['geometry'] = gdf['geometry'].apply(
        lambda geom: geom.simplify(0) if geom.is_empty else geom
    ).apply(
        lambda geom: type(geom)([(round(x, 5), round(y, 5)) for x, y in geom.coords])
        if geom.geom_type == geom_type else geom
    )
    return gdf


def _sort_detailed_by_merged(gdf_edges_simplified, gdf_edges_detailed):
    """Ordnet jeder simplified-Kante ihre Detailsegmente EXAKT zu, ueber die von
    osmnx beim Vereinfachen protokollierten Knotenpaare (`merged_edges`,
    simplify_graph(track_merged=True)).

    Ersetzt die Koordinaten-/OSMID-/reversed-Heuristik der alten Sortierschleifen:
      - Zuordnung ueber Knoten-IDs statt gerundeter Koordinaten (keine Kollisionen
        bei Knoten < 1 m Abstand),
      - jedes Segment gehoert zu genau einer Kante (keine Duplikate, keine
        verlorenen Segmente), der Anschlussknoten ist nur Grenze,
      - unabhaengig von OSMID und 'reversed' (in OSM/osmnx nicht verlaesslich).
    Nicht zusammengefasste Kanten (ohne `merged_edges`) entsprechen direkt der
    Detailkante (u, v, key). Liegen zwischen zwei Zwischenknoten mehrere
    Detailkanten (doppelt digitalisierte Ways), behaelt osmnx die erste; dieselbe
    wird hier gewaehlt.

    Rueckgabe: (result_gdf, missing_labels). result_gdf traegt u/v/key der
    Detailkante sowie s_u/s_v/s_key/s_seq (Elternkante + Position in der Kette)."""
    first_pos, pos_uvk = {}, {}
    for p, (u, v, k) in enumerate(gdf_edges_detailed.index):
        first_pos.setdefault((u, v), p)
        pos_uvk[(u, v, k)] = p

    merged_col = (gdf_edges_simplified['merged_edges'].tolist()
                  if 'merged_edges' in gdf_edges_simplified.columns
                  else [None] * len(gdf_edges_simplified))
    order, s_u, s_v, s_key, s_seq, missing = [], [], [], [], [], []
    for (u, v, k), me in zip(gdf_edges_simplified.index, merged_col):
        if isinstance(me, (list, tuple)) and len(me) > 0:
            chain = [first_pos.get((a, b)) for a, b in me]
        else:
            chain = [pos_uvk.get((u, v, k))]
        if any(c is None for c in chain):
            missing.append((u, v, k))
            continue
        for q, c in enumerate(chain):
            order.append(c); s_u.append(u); s_v.append(v); s_key.append(k); s_seq.append(q)

    result_gdf = gdf_edges_detailed.iloc[order].reset_index()
    result_gdf['s_u'], result_gdf['s_v'] = s_u, s_v
    result_gdf['s_key'], result_gdf['s_seq'] = s_key, s_seq
    n_dup = len(order) - len(set(order))
    print(f"Zuordnung ueber merged_edges: {len(order)} Detailsegmente fuer "
          f"{len(gdf_edges_simplified) - len(missing)} Kanten; mehrfach vergeben: {n_dup}; "
          f"Kanten ohne vollstaendige Detailkette: {len(missing)}")
    return result_gdf, missing


def load_border_polygon(pbf_path, relation_id=GERMANY_BORDER_RELATION):
    """Liest eine Grenzrelation aus dem PBF und setzt sie zu einem (Multi-)Polygon
    in EPSG:4326 zusammen (gleicher Datenstand wie das Strassennetz). Bricht ab,
    wenn die Relation im Extrakt fehlt oder unvollstaendig ist."""
    import osmium
    from shapely.geometry import LineString
    from shapely.ops import polygonize_full, unary_union

    roles = {}
    for rel in osmium.FileProcessor(pbf_path, osmium.osm.RELATION).with_filter(
            osmium.filter.IdFilter([relation_id])):
        roles = {m.ref: m.role for m in rel.members if m.type == "w"}
    if not roles:
        raise ValueError(f"Grenzrelation {relation_id} nicht in {pbf_path} enthalten "
                         "(anderes Land? --border-relation anpassen, 0 = kein Grenzschnitt)")
    way_nodes = {w.id: [n.ref for n in w.nodes]
                 for w in osmium.FileProcessor(pbf_path, osmium.osm.WAY).with_filter(
                     osmium.filter.IdFilter(roles.keys()))}
    need = {n for refs in way_nodes.values() for n in refs}
    xy = {n.id: (n.location.lon, n.location.lat)
          for n in osmium.FileProcessor(pbf_path, osmium.osm.NODE).with_filter(
              osmium.filter.IdFilter(need))}
    if len(way_nodes) < len(roles) or len(xy) < len(need):
        raise ValueError(f"Grenzrelation {relation_id} im Extrakt unvollstaendig: "
                         f"{len(way_nodes)}/{len(roles)} Ways, {len(xy)}/{len(need)} Knoten")

    def _polygon(inner):
        lines = [LineString([xy[n] for n in refs]) for w, refs in way_nodes.items()
                 if (roles[w] == "inner") == inner]
        polys, dangles, cuts, invalid = polygonize_full(unary_union(lines))
        if not (dangles.is_empty and cuts.is_empty and invalid.is_empty):
            raise ValueError(f"Grenzrelation {relation_id}: Ringe nicht geschlossen")
        return unary_union(polys)

    polygon = _polygon(inner=False)
    if any(r == "inner" for r in roles.values()):
        polygon = polygon.difference(_polygon(inner=True))
    return polygon


def cut_graph_at_border(G, polygon, snap_m=BORDER_SNAP_M, metric_epsg=4839):
    """Schneidet den DETAILgraphen (simplify=False, EPSG:4326) exakt an der Grenze ab.

    Fuer jedes Segment mit einem Ende innen und einem aussen:
      1. liegt ein Endknoten <= snap_m an der Grenze, wird er Grenzknoten,
      2. sonst wird am Schnittpunkt ein neuer Knoten eingefuegt (beide
         Fahrtrichtungen teilen ihn sich).
    Danach entfaellt alles jenseits der Grenze. Grenzknoten tragen das Attribut
    `border` ("osm" oder "neu"); osmnx kann das nicht selbst (truncate_by_edge
    endet am letzten Knoten vor bzw. am ersten hinter der Grenze).
    Rueckgabe: neuer Graph."""
    import numpy as np
    import shapely
    from pyproj import Transformer

    tf = Transformer.from_crs(4326, metric_epsg, always_xy=True).transform
    ids = list(G.nodes)
    lon = np.array([G.nodes[n]["x"] for n in ids], dtype=float)
    lat = np.array([G.nodes[n]["y"] for n in ids], dtype=float)
    shapely.prepare(polygon)
    inside = dict(zip(ids, shapely.intersects_xy(polygon, lon, lat)))

    # Grenzlinie in kurze Stuecke zerlegen (schnelle raeumliche Suche)
    pieces = []
    for line in shapely.get_parts(shapely.boundary(polygon)):
        c = shapely.get_coordinates(line)
        pieces += [shapely.LineString(c[i:i + 101]) for i in range(0, len(c) - 1, 100)]
    pieces_m = [shapely.LineString(np.column_stack(tf(*shapely.get_coordinates(g).T)))
                for g in pieces]
    tree, tree_m = shapely.STRtree(pieces), shapely.STRtree(pieces_m)

    def _dist_m(n):
        p = shapely.Point(tf(G.nodes[n]["x"], G.nodes[n]["y"]))
        return pieces_m[tree_m.nearest(p)].distance(p)

    crossing = [(u, v, k) for u, v, k in G.edges(keys=True) if inside[u] != inside[v]]
    G = G.copy()
    border, new_at = {}, {}
    for pair in sorted({(min(u, v), max(u, v)) for u, v, _ in crossing}):
        dists = {n: _dist_m(n) for n in pair}
        near = min(pair, key=lambda n: (dists[n], n))
        if dists[near] <= snap_m:
            border[near] = "osm"
            continue
        n_in, n_out = pair if inside[pair[0]] else pair[::-1]
        a = shapely.Point(G.nodes[n_in]["x"], G.nodes[n_in]["y"])
        seg = shapely.LineString([a, (G.nodes[n_out]["x"], G.nodes[n_out]["y"])])
        pts = [q for i in tree.query(seg, predicate="intersects")
               for q in shapely.points(shapely.get_coordinates(seg.intersection(pieces[i])))]
        p = min(pts, key=a.distance)       # von innen gesehen erster Schnittpunkt
        nid = BORDER_NODE_ID_BASE + len(new_at)
        if nid in G:
            raise ValueError(f"Knoten-ID {nid} bereits vergeben")
        G.add_node(nid, x=p.x, y=p.y, street_count=1)
        new_at[pair], border[nid], inside[nid] = nid, "neu", True

    for u, v, k in crossing:
        nid = new_at.get((min(u, v), max(u, v)))
        if nid is None:
            continue                       # Grenzknoten ist u oder v selbst
        data = dict(G.edges[u, v, k])
        n_in = u if inside[u] else v
        data["length"] = float(ox.distance.great_circle(
            G.nodes[n_in]["y"], G.nodes[n_in]["x"], G.nodes[nid]["y"], G.nodes[nid]["x"]))
        a, b = (u, nid) if inside[u] else (nid, v)
        G.add_edge(a, b, key=k, **data)

    n0 = G.number_of_nodes()
    G.remove_nodes_from([n for n in list(G.nodes) if not inside[n] and n not in border])
    # Segmente, die zwischen zwei Grenzknoten aussen verlaufen
    for u, v, k in [e for e in G.edges(keys=True) if e[0] in border and e[1] in border]:
        mid = ((G.nodes[u]["x"] + G.nodes[v]["x"]) / 2, (G.nodes[u]["y"] + G.nodes[v]["y"]) / 2)
        if not shapely.intersects_xy(polygon, *mid):
            G.remove_edge(u, v, k)
    G.remove_nodes_from([n for n in border if n in G and G.degree(n) == 0])
    for n, kind in border.items():
        if n in G:
            G.nodes[n]["border"] = kind
    kinds = [d["border"] for _, d in G.nodes(data=True) if "border" in d]
    print(f"Grenzschnitt: {len(kinds)} Grenzknoten ({kinds.count('osm')} aus OSM, "
          f"{kinds.count('neu')} neu eingefuegt), {n0 - G.number_of_nodes()} Knoten entfernt")
    return G


def _build_region_merged(fetch, label, output_file_simplified, output_file_detailed_sorted,
                         border_polygon=None):
    """Pipeline-Pfad 'merged': OSM nur EINMAL einlesen (Detailgraph), den
    simplified-Graphen daraus ableiten und die Zuordnung aus osmnx uebernehmen.

    Aequivalent zum Altpfad bei der Graphbildung: graph_from_xml(simplify=True,
    retain_all=False) macht intern genau largest_component -> simplify_graph.

    `border_polygon`: Netz vor dem Vereinfachen exakt an dieser Grenze abschneiden
    (cut_graph_at_border); Grenzknoten bleiben beim Vereinfachen erhalten und
    stehen in <output_file_simplified>_border_nodes.csv."""
    print(f"Lade detailliertes Straßennetz für: {label}")
    G = fetch(simplify=False, retain_all=True, truncate_by_edge=True)
    if border_polygon is not None:
        G = cut_graph_at_border(G, border_polygon)
    gdf_nodes_detailed, gdf_edges_detailed = ox.convert.graph_to_gdfs(
        G, nodes=True, edges=True, node_geometry=True, fill_edge_geometry=True)

    print("Leite vereinfachtes Straßennetz ab (groesste Komponente, simplify, track_merged)...")
    G = ox.truncate.largest_component(G, strongly=False)
    G = ox.simplification.simplify_graph(
        G, track_merged=True,
        node_attrs_include=["border"] if border_polygon is not None else None)
    gdf_nodes_simplified, gdf_edges_simplified = ox.convert.graph_to_gdfs(
        G, nodes=True, edges=True, node_geometry=True, fill_edge_geometry=True)
    del G
    if border_polygon is not None:
        b = gdf_nodes_simplified[gdf_nodes_simplified["border"].notna()]
        pd.DataFrame({"node_id": b.index, "lon": b.geometry.x, "lat": b.geometry.y,
                      "quelle": b["border"]}).to_csv(
            f"{output_file_simplified}_border_nodes.csv", index=False)

    gdf_nodes_simplified = _round_geoms_5(gdf_nodes_simplified.to_crs(epsg=4326), "Point")
    gdf_edges_simplified = _round_geoms_5(gdf_edges_simplified.to_crs(epsg=4326), "LineString")
    gdf_nodes_detailed = _round_geoms_5(gdf_nodes_detailed.to_crs(epsg=4326), "Point")
    gdf_edges_detailed = _round_geoms_5(gdf_edges_detailed.to_crs(epsg=4326), "LineString")
    gdf_edges_simplified['length'] = gdf_edges_simplified['length'].round(1)
    gdf_edges_detailed['length'] = gdf_edges_detailed['length'].round(1)

    print(f"Gesamtlänge aller Elemente in gdf_edges_simplified: {gdf_edges_simplified['length'].sum()}")
    print(f"Gesamtlänge aller Elemente in gdf_edges_detailed: {gdf_edges_detailed['length'].sum()}")
    result_gdf, missing = _sort_detailed_by_merged(gdf_edges_simplified, gdf_edges_detailed)
    print(f"Gesamtlänge aller Elemente in result_gdf: {result_gdf['length'].sum()}")

    gdf_edges_simplified = gdf_edges_simplified.drop(index=missing)
    gdf_edges_simplified = gdf_edges_simplified.drop(columns=['merged_edges'], errors='ignore')

    print(f"Speichere Daten in {output_file_detailed_sorted}.gpkg ...")
    gdf_nodes_detailed.to_file(f"{output_file_detailed_sorted}.gpkg", layer="nodes", driver="GPKG")
    result_gdf.to_file(f"{output_file_detailed_sorted}.gpkg", layer="edges", driver="GPKG")
    print(f"Speichere Daten in {output_file_simplified}.gpkg ...")
    gdf_nodes_simplified.to_file(f"{output_file_simplified}.gpkg", layer="nodes", driver="GPKG")
    gdf_edges_simplified.to_file(f"{output_file_simplified}.gpkg", layer="edges", driver="GPKG")
    print(f"Gesamtlänge aller Elemente in gdf_edges_simplified_final: {gdf_edges_simplified['length'].sum()}")


def build_region(area="Germany", bbox=None, out_prefix=None,
                 highway_types=DEFAULT_HIGHWAY_FILTER,
                 sort_impl="merged", pbf_path=None, filtered_osm=None,
                 border_relation=None):
    """Laedt OSM-Strassennetz (simplified + detailed) fuer eine Region und schreibt
    zwei GPKGs (simplified + detailed_sorted). Region entweder per Ortsname `area`
    ODER `bbox`=(west, south, east, north). `out_prefix` bestimmt die Ausgabepfade
    (Default: data/<area>). Damit ist die Pipeline regional wiederverwendbar.

    Datenquelle:
    - `pbf_path=None`: Overpass-API via osmnx (historischer Weg). Seit 2026-10 sperrt
      overpass-api.de automatisierte Massenabfragen (184 Kacheln fuer Deutschland)
      aus; fuer grosse Gebiete nicht mehr nutzbar.
    - `pbf_path` gesetzt: lokaler OSM-Extrakt (z. B. Geofabrik, s. download_geofabrik),
      per filter_pbf_to_osm auf `highway_types` gefiltert (Datei `filtered_osm`,
      Default <pbf_path ohne Endung>_highways.osm.bz2), dann ox.graph_from_xml.
      Gebietsgrenze ist dann der Zuschnitt des Extrakts (Geofabrik: reicht einige
      km ueber die Staatsgrenze hinaus, grenzkreuzende Ways bleiben vollstaendig);
      `area`/`bbox` dienen nur noch der Benennung.

    `border_relation`: OSM-ID einer Grenzrelation im PBF. Das Netz endet dann exakt
    an dieser Grenze, mit Knoten auf der Grenze (nur PBF + sort_impl="merged")."""
    if border_relation and (pbf_path is None or sort_impl != "merged"):
        raise ValueError("border_relation braucht pbf_path und sort_impl='merged'")
    if out_prefix is None:
        base = (area.split(',')[0].lower() if area else "region")
        out_prefix = f"data/{base}"
    output_file_simplified = f"{out_prefix}_simplified_DF"
    output_file_detailed_sorted = f"{out_prefix}_detailed_sorted_DF"

    if pbf_path is not None:
        if filtered_osm is None:
            filtered_osm = re.sub(r"\.osm\.pbf$|\.pbf$", "", pbf_path) + "_highways.osm.bz2"
        filtered_osm = filter_pbf_to_osm(pbf_path, filtered_osm, highway_types)

    def _fetch(simplify, retain_all, truncate_by_edge):
        """OSM-Abruf via osmnx. Bei `pbf_path`: Graph aus der gefilterten lokalen
        OSM-XML-Datei (truncate_by_edge entfaellt, s. Docstring von build_region).
        Sonst Overpass. Die vier steuerbaren Optionen und ihre Bedeutung:

        - network_type="drive": fahrbare Strassen. Praktisch INERT, weil ein
          custom_filter gesetzt ist und in osmnx Vorrang hat; nur Fallback.
        - custom_filter=highway_types: WELCHE Strassenklassen geladen werden
          (motorway/trunk/primary + _link). Treibt Abdeckung und Datenmenge.
        - simplify: TOPOLOGIE. True = Grad-2-Zwischenknoten zu einer Kante
          zwischen echten Kreuzungen zusammenfassen (Backbone); False = jeder
          OSM-Knoten bleibt Knoten (volle Detailgeometrie). Die Pipeline braucht
          BEIDES: Backbone fuer Topologie, Detail fuer exakte Split-Grenzen (04).
        - retain_all: KOMPONENTEN (grenzunabhaengig!). False = nur die groesste
          zusammenhaengende Komponente behalten, Inseln verwerfen; True = alle
          Komponenten inkl. isolierter Fragmente.
        - truncate_by_edge: GEBIETSGRENZE (nicht Topologie!). True = Kanten, die
          das Abfrage-Polygon (bei area='Germany' die Bundesgrenze) kreuzen,
          bleiben GANZ erhalten + erster Knoten jenseits der Grenze (Grenz-
          uebergaenge intakt); False = an der Grenze abschneiden.

        Wichtig: retain_all und truncate_by_edge sind ORTHOGONAL. Grenzuebergaenge
        'bis zur Bundesgrenze' kommen von truncate_by_edge, NICHT von retain_all.
        """
        if pbf_path is not None:
            return ox.graph.graph_from_xml(filtered_osm, simplify=simplify, retain_all=retain_all)
        if bbox is not None:
            return ox.graph.graph_from_bbox(
                bbox=bbox, network_type="drive", simplify=simplify,
                retain_all=retain_all, truncate_by_edge=truncate_by_edge,
                custom_filter=highway_types)
        return ox.graph.graph_from_place(
            query=area, network_type="drive", simplify=simplify,
            retain_all=retain_all, truncate_by_edge=truncate_by_edge,
            custom_filter=highway_types)
    #------------------------------------------------------

    # Default seit 2026-12: exakte Zuordnung ueber osmnx-`merged_edges` (ein
    # Einlesevorgang). 'fast'/'legacy' sind die alten Koordinaten-/OSMID-
    # Sortierschleifen (vergeben Segmente doppelt bzw. verlieren welche; nur noch
    # zur Reproduktion alter Netze).
    if sort_impl == "merged":
        border_polygon = load_border_polygon(pbf_path, border_relation) if border_relation else None
        _build_region_merged(_fetch, area or bbox, output_file_simplified, output_file_detailed_sorted,
                             border_polygon)
        return

    print(f"Lade vereinfachtes Straßennetz für: {area or bbox}")
    # PIPELINE-STANDARD (Backbone): simplify=True (Topologie), retain_all=False
    # (robustes, ROUTBARES Netz = groesste zusammenhaengende Komponente; isolierte
    # AB/B-Inseln werden verworfen, damit MATSim keine unerreichbaren Links bekommt),
    # truncate_by_edge=True (Grenzuebergaenge ganz erhalten).
    G = _fetch(simplify=True, retain_all=False, truncate_by_edge=True)
    print("Konvertiere vereinfachtes Straßennetzwerk zu GeoDataFrames...")
    gdf_nodes_simplified, gdf_edges_simplified = ox.convert.graph_to_gdfs(
        G,
        nodes=True,
        edges=True,
        node_geometry=True,
        fill_edge_geometry=True
    )

    # Projektion auf WGS84 (EPSG 4326)
    gdf_nodes_simplified = gdf_nodes_simplified.to_crs(epsg=4326)
    gdf_edges_simplified = gdf_edges_simplified.to_crs(epsg=4326)

    # Begrenze die Nachkommastellen der Geometrie-Koordinaten auf 5 und die Länge auf 1 Nachkommastelle
    gdf_nodes_simplified['geometry'] = gdf_nodes_simplified['geometry'].apply(
        lambda geom: geom.simplify(0) if geom.is_empty else geom
    ).apply(
        lambda geom: type(geom)([(round(x, 5), round(y, 5)) for x, y in geom.coords]) if geom.geom_type == "Point" else geom
    )

    gdf_edges_simplified['geometry'] = gdf_edges_simplified['geometry'].apply(
        lambda geom: geom.simplify(0) if geom.is_empty else geom
    ).apply(
        lambda geom: type(geom)([(round(x, 5), round(y, 5)) for x, y in geom.coords]) if geom.geom_type == "LineString" else geom
    )

    gdf_edges_simplified['length'] = gdf_edges_simplified['length'].apply(
        lambda length: round(length, 1)
    )



    #------------------------------------------------------------------------------------------------------------------------------------------------------------------
    #------------------------------------------------------------------------------------------------------------------------------------------------------------------

    print(f"Lade detailliertes Straßennetz für: {area or bbox}")
    # PIPELINE-STANDARD (Detail-Referenz): simplify=False (volle Geometrie),
    # retain_all=True (ALLE Komponenten, damit kein Sub-Segment fehlt -> sonst
    # braeche das Matching gegen den Backbone), truncate_by_edge=False (strikte
    # Referenz; Backbone-Kanten ohne vollstaendige Detailgeometrie werden im
    # Matching-Loop bewusst verworfen).
    G = _fetch(simplify=False, retain_all=True, truncate_by_edge=False)
    print("Konvertiere vereinfachtes Straßennetzwerk zu GeoDataFrames...")
    gdf_nodes_detailed, gdf_edges_detailed = ox.convert.graph_to_gdfs(
        G,
        nodes=True,
        edges=True,
        node_geometry=True,
        fill_edge_geometry=True
    )

    gdf_nodes_detailed = gdf_nodes_detailed.to_crs(epsg=4326)
    gdf_edges_detailed = gdf_edges_detailed.to_crs(epsg=4326)

    # Begrenze die Nachkommastellen der Geometrie-Koordinaten auf 5
    gdf_nodes_detailed['geometry'] = gdf_nodes_detailed['geometry'].apply(
        lambda geom: geom.simplify(0) if geom.is_empty else geom
    ).apply(
        lambda geom: type(geom)(
            [(round(x, 5), round(y, 5)) for x, y in geom.coords]) if geom.geom_type == "Point" else geom
    )

    gdf_edges_detailed['geometry'] = gdf_edges_detailed['geometry'].apply(
        lambda geom: geom.simplify(0) if geom.is_empty else geom
    ).apply(
        lambda geom: type(geom)(
            [(round(x, 5), round(y, 5)) for x, y in geom.coords]) if geom.geom_type == "LineString" else geom
    )

    gdf_edges_detailed['length'] = gdf_edges_detailed['length'].apply(
        lambda length: round(length, 1)
    )


    # --- NORMALISIERUNG 'reversed' FÜR SIMPLIFIED-EDGES MIT MEHREREN OSMIDs ---
    # Einfügen NACH dem Runden beider GeoDataFrames und VOR der while-Schleife.

    from collections import defaultdict
    from pandas.api.types import is_list_like

    # 1) Start-/End-Koordinaten (5 Nachkommastellen) für detailed vorbereiten
    def xy5(pt):
        return (round(pt[0], 5), round(pt[1], 5))

    def start_xy5(g):
        return xy5(g.coords[0])

    def end_xy5(g):
        return xy5(g.coords[-1])

    gdf_edges_detailed['start5'] = gdf_edges_detailed['geometry'].apply(start_xy5)
    gdf_edges_detailed['end5']   = gdf_edges_detailed['geometry'].apply(end_xy5)

    # 2) Indizes für schnellen Lookup je OSM-ID:
    #    - starts_by_osmid[osmid] -> Menge aller Startpunkte
    starts_by_osmid = defaultdict(set)
    ends_by_osmid = defaultdict(set)

    for osmid_val, s5, e5 in zip(gdf_edges_detailed['osmid'],
                                 gdf_edges_detailed['start5'],
                                 gdf_edges_detailed['end5']):
        if is_list_like(osmid_val) and not isinstance(osmid_val, (str, bytes)):
            for os in osmid_val:
                starts_by_osmid[os].add(s5)
                ends_by_osmid[os].add(e5)
        else:
            os = osmid_val
            starts_by_osmid[os].add(s5)
            ends_by_osmid[os].add(e5)

    # 3) Für simplified-Edges die erste Koordinate (first5) und ALLE Koordinaten (als Set) vorbereiten
    def first_xy5_line(g):
        return xy5(g.coords[0])

    #def all_coords5_set(g):
    #    return {xy5(pt) for pt in g.coords}

    gdf_edges_simplified['first5']    = gdf_edges_simplified['geometry'].apply(first_xy5_line)
    #gdf_edges_simplified['coords5set'] = gdf_edges_simplified['geometry'].apply(all_coords5_set)

    gdf_edges_simplified = normalize_reversed_flags(gdf_edges_simplified, starts_by_osmid, ends_by_osmid)

    gdf_edges_simplified_final = gdf_edges_simplified.copy()


    #------------------------------------------------------------------------------------------------------------------------------------------------------------------
    #------------------------------------------------------------------------------------------------------------------------------------------------------------------
    total_detailed_length = gdf_edges_simplified['length'].sum()
    print(f"Gesamtlänge aller Elemente in gdf_edges_simplified: {total_detailed_length}")
    print(f"Gesamtlänge aller Elemente in gdf_edges_detailed: {gdf_edges_detailed['length'].sum()}")
    # Alle Start- und Endpunkte in den detailed edges extrahieren
    gdf_edges_detailed['start'] = gdf_edges_detailed['geometry'].apply(lambda geom: geom.coords[0])
    gdf_edges_detailed['end'] = gdf_edges_detailed['geometry'].apply(lambda geom: geom.coords[-1])

    # Sortier-Schleife: 'fast' (indexbasiert, ~O(n)) ist Default; 'legacy' ist das
    # unveraenderte Original (Referenz fuer Aequivalenz-Tests, fuer DE unbrauchbar langsam).
    if sort_impl == "legacy":
        result_gdf, edge_mask_to_be_deleted = _sort_detailed_legacy(
            gdf_edges_simplified, gdf_edges_detailed, total_detailed_length)
    else:
        result_gdf, edge_mask_to_be_deleted = _sort_detailed_fast(
            gdf_edges_simplified, gdf_edges_detailed, total_detailed_length)

    print(f"Gesamtlänge aller Elemente in result_gdf: {result_gdf['length'].sum()}")

    # ------------------------------------------------------------------------------------------------------------------------------------------------------------------

    geom_to_index = {
        (round(geom.x, 6), round(geom.y, 6)): idx
        for idx, geom in zip(gdf_nodes_detailed.index, gdf_nodes_detailed.geometry)
    }


    # Funktionen zum Lookup des Start- und Endpunkts
    def get_u(geom):
        coords = geom.coords[0]
        return geom_to_index.get((round(coords[0], 6), round(coords[1], 6)), None)


    def get_v(geom):
        coords = geom.coords[1]
        return geom_to_index.get((round(coords[0], 6), round(coords[1], 6)), None)


    # Anwendung auf das GeoDataFrame
    result_gdf['u'] = result_gdf['geometry'].apply(get_u)
    result_gdf['v'] = result_gdf['geometry'].apply(get_v)

    # --- Konsistenter Node-Lookup: Rundung wie bei Kanten (5 Nachkommastellen) ---
    geom_to_index = {
        (round(geom.x, 5), round(geom.y, 5)): idx
        for idx, geom in zip(gdf_nodes_detailed.index, gdf_nodes_detailed.geometry)
    }

    def get_u(geom):
        x, y = geom.coords[0]
        return geom_to_index.get((round(x, 5), round(y, 5)), None)

    def get_v(geom):
        x, y = geom.coords[-1]  # echtes Ende statt coords[1]
        return geom_to_index.get((round(x, 5), round(y, 5)), None)

    # Falls noch nicht geschehen:
    result_gdf['u'] = result_gdf['geometry'].apply(get_u)
    result_gdf['v'] = result_gdf['geometry'].apply(get_v)

    # --- Reparatur: fehlende u/v über gegenläufige Kante in derselben osmid-Gruppe füllen ---
    from pandas.api.types import is_list_like

    def osmid_key(x):
        # robuste Gruppierung: list -> tuple; scalar bleibt scalar in tuple
        return tuple(x) if is_list_like(x) and not isinstance(x, (str, bytes)) else (x,)

    df = result_gdf.copy()

    # Nur bidirektionale OSMIDs bearbeiten (oneway == False)
    mask = (df['oneway'] == False)
    df = df.loc[mask].copy()

    # Start/End-Koordinaten (wie oben, 5 Nachkommastellen)
    df['start'] = df['geometry'].apply(lambda g: (round(g.coords[0][0], 5),  round(g.coords[0][1], 5)))
    df['end']   = df['geometry'].apply(lambda g: (round(g.coords[-1][0], 5), round(g.coords[-1][1], 5)))
    df['osmid_key'] = df['osmid'].apply(osmid_key)

    # Hilfs-DataFrame mit Index für Rückschreiben
    helper = df[['osmid_key', 'start', 'end', 'u', 'v']].reset_index().rename(columns={'index': 'idx'})

    # Gegenkante ist (end,start) in derselben osmid_key-Gruppe
    rev = helper.rename(columns={
        'start': 'rev_start', 'end': 'rev_end', 'u': 'opp_u', 'v': 'opp_v'
    })

    merged = helper.merge(
        rev,
        how='left',
        left_on=['osmid_key', 'start', 'end'],
        right_on=['osmid_key', 'rev_end', 'rev_start'],
        suffixes=('', '_opp')
    )

    # Fehlende u/v füllen: u <- opp_v, v <- opp_u
    merged['u_filled'] = merged['u'].where(merged['u'].notna(), merged['opp_v'])
    merged['v_filled'] = merged['v'].where(merged['v'].notna(), merged['opp_u'])

    # Änderungen zurück in result_gdf schreiben (nur wo oneway==False)
    result_gdf.loc[merged['idx'], 'u'] = merged['u_filled'].values
    result_gdf.loc[merged['idx'], 'v'] = merged['v_filled'].values

    ## --- Reihenfolge aller Einträge in result_gdf umkehren, sodass sie korrekt weiterverarbeitet werden können ---
    result_gdf = result_gdf.iloc[::-1].reset_index(drop=True)
    print("Reihenfolge von result_gdf wurde vollständig umgekehrt.")

# (Optional) kurze Diagnose
    #num_u_fixed = int((merged['u'].isna()) & (merged['u_filled'].notna())).sum()
    #num_v_fixed = int((merged['v'].isna()) & (merged['v_filled'].notna())).sum()
    #print(f"Repariert: u={num_u_fixed}, v={num_v_fixed} (nur oneway==False)")


    print(f"Speichere Daten in {output_file_detailed_sorted}.gpkg ...")
    #result_gdf.to_file(f"{output_file_detailed_sorted}.gpkg", layer="nodes", driver="GPKG")
    gdf_nodes_detailed.to_file(f"{output_file_detailed_sorted}.gpkg", layer="nodes", driver="GPKG")
    result_gdf.to_file(f"{output_file_detailed_sorted}.gpkg", layer="edges", driver="GPKG")
    print("---Export 'detailliert' abgeschlossen.")

    print(f"Speichere Daten in {output_file_simplified}.gpkg ...")


    gdf_nodes_simplified.to_file(f"{output_file_simplified}.gpkg", layer="nodes", driver="GPKG")
    gdf_edges_simplified_final = gdf_edges_simplified_final.drop(index=edge_mask_to_be_deleted)
    gdf_edges_simplified_final.to_file(f"{output_file_simplified}.gpkg", layer="edges", driver="GPKG")

    print(f"Gesamtlänge aller Elemente in gdf_edges_simplified_final: {gdf_edges_simplified_final['length'].sum()}")


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser(
        description="OSM-Strassennetz (simplified + detailed_sorted) als GPKG erzeugen. "
                    "Default-Quelle: Geofabrik-PBF (lokal gefiltert). Overpass nur noch fuer kleine Gebiete.")
    parser.add_argument("--source", choices=["pbf", "overpass"], default="pbf")
    parser.add_argument("--pbf", default="data/germany-latest.osm.pbf",
                        help="Pfad zum OSM-PBF-Extrakt; fehlt er, wird --pbf-url geladen")
    parser.add_argument("--pbf-url", default=GEOFABRIK_GERMANY_URL)
    parser.add_argument("--filtered-osm", default=None,
                        help="Zwischendatei der gefilterten Strassenklassen (.osm.bz2); Default neben dem PBF")
    parser.add_argument("--area", default="Germany", help="Ortsname (Overpass) bzw. Namensbasis")
    parser.add_argument("--out-prefix", default="data/germany")
    parser.add_argument("--highway-filter", default=DEFAULT_HIGHWAY_FILTER)
    parser.add_argument("--sort-impl", choices=["merged", "fast", "legacy"], default="merged",
                        help="merged (Default): exakte Zuordnung ueber osmnx merged_edges; "
                             "fast/legacy: alte Sortierschleifen (nur Reproduktion)")
    parser.add_argument("--border-relation", type=int, default=GERMANY_BORDER_RELATION,
                        help="OSM-Grenzrelation, an der das Netz exakt endet (nur pbf + merged); "
                             "0 = kein Grenzschnitt. Default: Deutschland")
    args = parser.parse_args()

    if args.source == "pbf":
        pbf = download_geofabrik(args.pbf_url, args.pbf)
        build_region(area=args.area, out_prefix=args.out_prefix, highway_types=args.highway_filter,
                     pbf_path=pbf, filtered_osm=args.filtered_osm, sort_impl=args.sort_impl,
                     border_relation=args.border_relation if args.sort_impl == "merged" else None)
    else:
        build_region(area=args.area, out_prefix=args.out_prefix, highway_types=args.highway_filter,
                     sort_impl=args.sort_impl)