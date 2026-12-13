#!/usr/bin/env python3
"""
Monta o mapa de velocidades guardado no carro (Jarvis v81) a partir de um extrato do OpenStreetMap (.osm.pbf ou .osm),
já filtrado pelo "osmium tags-filter" (veja .github/workflows/mapa.yml). O app (MapaLimites.kt) baixa só o índice e os
quadradinhos da região em que o carro está, com pedidos de pedaços (Range) direto da release "mapa-limites".

Quais vias entram:
  - as principais (motorway, trunk, primary, secondary, tertiary e as ligações), com ou sem limite cadastrado: sem
    limite, o app acha a via e não mostra número (melhor que pegar o limite de uma via vizinha);
  - as menores (unclassified, residential, living_street, road) só quando têm limite.

Formato (tudo big-endian):
  cabeçalho: b"JVL1" · u32 versão (1) · i64 gerado em (ms) · u32 N
  índice:    N × (u32 quadradinho, i64 início no arquivo, u32 tamanho)        (ordenado pelo quadradinho)
  dados:     os quadradinhos, cada um em gzip:
             u32 vias; cada via: u32 id · u8 classe · i8 mão (1 = no sentido do desenho, -1 = contra, 0 = dupla)
                                 · u8 máxima · u8 máxima na ida · u8 máxima na volta (0 = não cadastrada)
                                 · varint pontos · lat e lon do 1º ponto em i32 (cem milésimos de grau)
                                 · os outros pontos pela diferença do anterior, em varint com zigzag
  quadradinho = linha × 1440 + coluna, com linha = (lat + 90) / 0,25 e coluna = (lon + 180) / 0,25.

Dados © colaboradores do OpenStreetMap, sob a licença ODbL.
"""
import gzip
import math
import re
import struct
import sys
import time
from collections import defaultdict

import osmium

TILE_DEG = 0.25
COLS = 1440
SCALE = 100_000  # cem milésimos de grau: ~1,1 m

MAJOR = ["motorway", "trunk", "primary", "secondary", "tertiary",
         "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link"]
MINOR = ["unclassified", "residential", "living_street", "road"]
CLASSES = MAJOR + MINOR  # a classe gravada é a posição aqui + 1

SPEED = re.compile(r"^(\d{1,3})(?:\s*(km/h|kmh|kph|mph))?$")


def parse_speed(v):
    """'80', '80 km/h', '50 mph' -> km/h (5 a 150); qualquer outra coisa ('BR:urban', 'none') -> 0."""
    if not v:
        return 0
    m = SPEED.match(v.strip().lower())
    if not m:
        return 0
    n = int(m.group(1))
    if m.group(2) == "mph":
        n = round(n * 1.609344)
    return n if 5 <= n <= 150 else 0


def oneway_of(tags, highway):
    ow = (tags.get("oneway") or "").lower()
    if ow in ("yes", "1", "true"):
        return 1
    if ow in ("-1", "reverse"):
        return -1
    if ow in ("no", "false", "0"):
        return 0
    if tags.get("junction") in ("roundabout", "circular"):
        return 1
    if highway == "motorway":
        return 1
    return 0


def tile_id(lat, lon):
    row = min(int(math.floor((lat + 90.0) / TILE_DEG)), 719)
    col = min(int(math.floor((lon + 180.0) / TILE_DEG)), COLS - 1)
    return row * COLS + col


def varint(n, out):
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return


def zigzag(n):
    return (n << 1) ^ (n >> 63)


def encode_way(wid, cls, oneway, ms, fwd, bwd, pts):
    out = bytearray()
    out += struct.pack(">IBbBBB", wid & 0xFFFFFFFF, cls, oneway, ms, fwd, bwd)
    varint(len(pts), out)
    lat0, lon0 = pts[0]
    out += struct.pack(">ii", lat0, lon0)
    plat, plon = lat0, lon0
    for la, lo in pts[1:]:
        varint(zigzag(la - plat), out)
        varint(zigzag(lo - plon), out)
        plat, plon = la, lo
    return bytes(out)


class Handler(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.tiles = defaultdict(list)
        self.ways = 0
        self.with_limit = 0
        self.skipped = 0

    def way(self, w):
        hw = w.tags.get("highway")
        if hw not in CLASSES:
            return
        ms = parse_speed(w.tags.get("maxspeed"))
        fwd = parse_speed(w.tags.get("maxspeed:forward"))
        bwd = parse_speed(w.tags.get("maxspeed:backward"))
        has_limit = ms or fwd or bwd
        if hw in MINOR and not has_limit:
            return
        pts = []
        for n in w.nodes:
            if not n.location.valid():
                continue
            p = (int(round(n.location.lat * SCALE)), int(round(n.location.lon * SCALE)))
            if not pts or pts[-1] != p:
                pts.append(p)
        if len(pts) < 2:
            self.skipped += 1
            return
        rec = encode_way(w.id, CLASSES.index(hw) + 1, oneway_of(w.tags, hw), ms, fwd, bwd, pts)
        lats = [p[0] / SCALE for p in pts]
        lons = [p[1] / SCALE for p in pts]
        r0 = tile_id(min(lats), min(lons)) // COLS
        r1 = tile_id(max(lats), max(lons)) // COLS
        c0 = tile_id(min(lats), min(lons)) % COLS
        c1 = tile_id(max(lats), max(lons)) % COLS
        for r in range(r0, r1 + 1):
            for c in range(c0, c1 + 1):
                self.tiles[r * COLS + c].append(rec)
        self.ways += 1
        if has_limit:
            self.with_limit += 1


def build(src, dst, built_at=None):
    h = Handler()
    h.apply_file(src, locations=True, idx="sparse_mem_array")
    ids = sorted(h.tiles)
    blobs = []
    for t in ids:
        recs = h.tiles[t]
        raw = struct.pack(">I", len(recs)) + b"".join(recs)
        blobs.append(gzip.compress(raw, compresslevel=9, mtime=0))
    header = b"JVL1" + struct.pack(">Iq I", 1, built_at if built_at is not None else int(time.time() * 1000), len(ids))
    index_len = 16 * len(ids)
    offset = len(header) + index_len
    index = bytearray()
    for t, b in zip(ids, blobs):
        index += struct.pack(">IqI", t, offset, len(b))
        offset += len(b)
    with open(dst, "wb") as f:
        f.write(header)
        f.write(index)
        for b in blobs:
            f.write(b)
    sizes = sorted(len(b) for b in blobs)
    print(f"vias: {h.ways} ({h.with_limit} com limite, {h.skipped} sem pontos)")
    print(f"quadradinhos: {len(ids)}; arquivo: {offset / 1e6:.1f} MB")
    if sizes:
        print(f"tamanho dos quadradinhos: mediana {sizes[len(sizes) // 2] / 1000:.1f} KB, maior {sizes[-1] / 1000:.1f} KB")
    return h


if __name__ == "__main__":
    if len(sys.argv) < 3:
        sys.exit("uso: limites.py ENTRADA.osm.pbf SAIDA.bin [gerado_em_ms]")
    build(sys.argv[1], sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else None)
