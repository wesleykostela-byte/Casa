#!/usr/bin/env python3
"""
Confere o arquivo do mapa de velocidades antes de publicar (v107, auditoria COD-05): o cabeçalho, o índice (ordenado e
apontando para dentro do arquivo) e uma amostra de quadradinhos lidos de verdade (gzip, contagem de vias, pontos).
O formato está descrito em tools/limites.py e é lido pelo app em MapaLimites.kt.
   python tools/conferir_limites.py limites-brasil.bin
"""
import gzip
import struct
import sys


def varint(b, i):
    n, shift = 0, 0
    while True:
        c = b[i]
        i += 1
        n |= (c & 0x7F) << shift
        if c < 0x80:
            return n, i
        shift += 7


def conferir(path, amostras=60):
    data = open(path, "rb").read()
    assert data[:4] == b"JVL1", "cabeçalho diferente de JVL1"
    versao, gerado, n = struct.unpack(">IqI", data[4:20])
    assert versao == 1, f"versão {versao}"
    assert 0 < n < 1440 * 720, f"quadradinhos: {n}"
    fim_indice = 20 + n * 16
    assert fim_indice <= len(data), "índice maior que o arquivo"
    entradas, anterior = [], -1
    for k in range(n):
        t, ini, tam = struct.unpack(">IqI", data[20 + k * 16:36 + k * 16])
        assert t > anterior, f"índice fora de ordem no quadradinho {t}"
        assert ini >= fim_indice and tam > 0 and ini + tam <= len(data), f"quadradinho {t} aponta para fora do arquivo"
        anterior = t
        entradas.append((t, ini, tam))
    passo = max(1, n // amostras)
    vias = pontos = 0
    for t, ini, tam in entradas[::passo]:
        raw = gzip.decompress(data[ini:ini + tam])
        (nv,) = struct.unpack(">I", raw[:4])
        assert nv > 0, f"quadradinho {t} sem vias"
        i = 4
        for _ in range(nv):
            i += 9  # id, classe, mão, máxima, ida, volta
            np_, i = varint(raw, i)
            assert np_ >= 1, f"via sem pontos no quadradinho {t}"
            i += 8  # o primeiro ponto
            for _ in range(np_ - 1):
                _, i = varint(raw, i)
                _, i = varint(raw, i)
            vias += 1
            pontos += np_
        assert i == len(raw), f"sobrou coisa no quadradinho {t}"
    print(f"ok: {n} quadradinhos, {len(data)} bytes; amostra de {len(entradas[::passo])} quadradinhos com {vias} vias e {pontos} pontos")


if __name__ == "__main__":
    conferir(sys.argv[1])
