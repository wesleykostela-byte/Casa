#!/usr/bin/env python3
"""Quanto a rota pesa: processador por linha, com o mapa andando, parado, no modo Carro e em outra aba."""
import roteiro as R
from roteiro import *


def linhas(nome, c, alvo, s=10):
    """Dirige enquanto mede, porque o que pesa é o mapa andando."""
    pid = sh(f"pidof {PKG}").strip()
    sh(f"dumpsys gfxinfo {PKG} reset")
    p = subprocess.Popen(["adb", "shell", f"top -H -b -n 2 -d {s} -p {pid} -o TID,%CPU,CMD -s 2"], stdout=subprocess.PIPE)
    t = time.time()
    R.ultimo[0] = time.time()
    while p.poll() is None and time.time() - t < s + 20:
        passo(c, alvo)
    o = p.stdout.read().decode(errors="replace")
    # a segunda medida é a do intervalo inteiro
    bl = o.split("TID")[-1].splitlines()[1:]
    r = []
    for l in bl:
        q = l.split(None, 2)
        if len(q) == 3:
            try:
                r.append((float(q[1]), q[2].strip()))
            except ValueError:
                pass
    r.sort(reverse=True)
    g = sh(f"dumpsys gfxinfo {PKG} framestats")
    n = re.search(r"Total frames rendered: (\d+)", g)
    # o tempo da linha da tela em cada quadro: do começo do quadro até entregar para a linha do desenho
    tela, resto = [], []
    for l in g.splitlines():
        q = l.split(",")
        if len(q) >= 14 and q[0] == "0":
            v = list(map(int, q[:14]))
            tela.append((v[9] - v[5]) / 1e6)
            resto.append((v[13] - v[9]) / 1e6)
    def med(a):
        a = sorted(a)
        return (round(a[len(a) // 2], 1), round(a[int(len(a) * 0.95)], 1)) if a else None
    log("PESO", nome, "| total %.0f%%" % sum(x[0] for x in r), "|", [f"{x[1]} {x[0]:.0f}" for x in r[:9]], "| quadros", n and n.group(1), "| linha da tela (meio, 95%)", med(tela), "| desenho", med(resto))


def main():
    apk = sys.argv[1]
    prepara(apk)
    ini = (-15.60240, -56.12190)
    abre(ini)
    r = pede_rota("Parque%sTia%sNair%sCuiaba", "nair")
    c = Carro(r["pts"])
    R.ultimo[0] = time.time()
    # as frases novas da voz são gravadas nos primeiros minutos: espera acabar para não misturar
    t = time.time()
    while time.time() - t < 330 and not any("frases fixas gravadas" in l for l in reg(r"frases fixas")):
        for _ in range(10):
            passo(c, 40.0)
    log("frases gravadas; metros", round(c.s))
    foto("p1-mapa")
    linhas("mapa andando a 50", c, 50.0)
    linhas("mapa andando a 50 (de novo)", c, 50.0)
    for _ in range(4):
        passo(c, 0.0)
    linhas("mapa parado", c, 0.0)
    if "simpleperf" in sh("ls /system/bin /system/xbin | grep simpleperf"):
        pid = sh(f"pidof {PKG}").strip()
        p = subprocess.Popen(["adb", "shell", f"cd /data/local/tmp && simpleperf record -p {pid} --duration 12 -o /data/local/tmp/perf.data 2>&1 | tail -3; simpleperf report -i /data/local/tmp/perf.data --sort comm,symbol 2>/dev/null | head -60"], stdout=subprocess.PIPE)
        while p.poll() is None:
            passo(c, 50.0)
        print("===== PERFIL")
        print(p.stdout.read().decode(errors="replace")[:9000])
        print("===== FIM DO PERFIL")
    ponto(698, -50)
    linhas("modo Carro", c, 50.0)
    ponto(779, -50)
    sh(f"am start -n {PKG}/.MainActivity --ei aba 0")
    time.sleep(2)
    linhas("aba Jarvis, com rota", c, 50.0)
    sh("input keyevent 3")
    time.sleep(2)
    linhas("outro app na frente, com rota", c, 50.0)
    sh(f"am start -n {PKG}/.MainActivity --ei aba 1")
    time.sleep(2)
    ponto(396, -58)
    time.sleep(1)
    ponto(396, -58)
    for _ in range(4):
        passo(c, 50.0)
    foto("p2-sem-rota")
    linhas("sem rota, aba Estrada", c, 50.0)
    print("ROTEIRO COMPLETO", flush=True)


if __name__ == "__main__":
    try:
        main()
    finally:
        novas()
        print("===== REGISTRO")
        for l in reg("."):
            print(l[:400])
        print("===== FIM DO REGISTRO")
