#!/usr/bin/env python3
"""Teste da rota num Android 10 de verdade (emulador): a rota pedida pela tela, uma viagem inteira com o GPS andando, uma
curva errada, a internet caindo e o app fechado no meio. Só lugares públicos."""
import base64, io, json, math, os, re, subprocess, sys, time, urllib.request
import xml.etree.ElementTree as ET

PKG = "com.wesley.carhome"
UA = {"User-Agent": "JarvisCarro/1.0 (app pessoal de carro)"}
T0 = time.time()


def log(*a):
    print(f"@@ {time.time() - T0:7.1f}", *a, flush=True)


def adb(*a, timeout=60, check=False):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=timeout)
    if check and r.returncode:
        raise SystemExit(f"adb {a}: {r.stderr.decode()[-500:]}")
    return r.stdout.decode(errors="replace")


def sh(cmd, timeout=60):
    return adb("shell", cmd, timeout=timeout)


def foto(nome, larg=1280):
    from PIL import Image
    r = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout
    im = Image.open(io.BytesIO(r)).convert("RGB")
    im = im.resize((larg, round(im.height * larg / im.width)))
    b = io.BytesIO()
    im.save(b, "JPEG", quality=72)
    print(f"===== TELA {nome}.jpg")
    print(base64.b64encode(b.getvalue()).decode())
    print("===== FIM", flush=True)


def nmea(s):
    x = 0
    for ch in s:
        x ^= ord(ch)
    return f"${s}*{x:02X}"


def dm(v, lat):
    a = abs(v)
    d = int(a)
    m = (a - d) * 60
    return (f"{d:02d}{m:08.5f}" if lat else f"{d:03d}{m:08.5f}"), (("N" if v >= 0 else "S") if lat else ("E" if v >= 0 else "W"))


ESCALA_VEL = 1.0
def gps_visto():
    l = sh("dumpsys location | grep 'Location\\[gps' | head -1").strip()
    m = re.search(r"Location\[gps (-?[\d.]+),(-?[\d.]+)", l)
    v = re.search(r"vel=([\d.]+)", l)
    b = re.search(r"bear=([\d.]+)", l)
    e = re.search(r"et=(\S+)", l)
    return (float(m.group(1)), float(m.group(2))) if m else None, float(v.group(1)) if v else None, float(b.group(1)) if b else None, e and e.group(1)


CONTROLE = None


def controle():
    """O controle do emulador (gRPC): por ele a posição vai com a velocidade e o rumo, e o emulador para de repetir a dele."""
    global CONTROLE
    import glob
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "/usr/local/lib/android/sdk"
    proto = glob.glob(home + "/emulator/lib/emulator_controller.proto")
    log("proto do emulador:", proto)
    os.makedirs("/tmp/g", exist_ok=True)
    d = os.path.dirname(proto[0])
    r = subprocess.run([sys.executable, "-m", "grpc_tools.protoc", "-I", d, "--python_out=/tmp/g", "--grpc_python_out=/tmp/g", proto[0]], capture_output=True)
    log("protoc:", r.returncode, r.stderr.decode()[-300:])
    sys.path.insert(0, "/tmp/g")
    import grpc
    import emulator_controller_pb2 as pb
    import emulator_controller_pb2_grpc as pbg
    CONTROLE = (pb, pbg.EmulatorControllerStub(grpc.insecure_channel("localhost:8554")))


def gps(lat, lon, kmh, rumo):
    pb, s_ = CONTROLE
    s_.setGps(pb.GpsState(passiveUpdate=False, latitude=lat, longitude=lon, speed=kmh / 3.6 * ESCALA_VEL, bearing=rumo % 360, altitude=180, satellites=10), timeout=10)


def dump():
    for _ in range(4):
        sh("rm -f /sdcard/u.xml; uiautomator dump /sdcard/u.xml >/dev/null 2>&1")
        x = sh("cat /sdcard/u.xml")
        try:
            return ET.fromstring(x[x.index("<"):])
        except Exception:
            time.sleep(1)
    return None


def acha(root, quando):
    if root is None:
        return None
    for n in root.iter("node"):
        if quando(n):
            b = list(map(int, re.findall(r"-?\d+", n.get("bounds"))))
            return n, b
    return None


def toca(b, fx=0.5, fy=0.5):
    x = round(b[0] + (b[2] - b[0]) * fx)
    y = round(b[1] + (b[3] - b[1]) * fy)
    sh(f"input tap {x} {y}")


def reg(filtro=r"\[(rota|tela|voz|erro|falha|mapa)\]", ultimas=400):
    t = sh(f"run-as {PKG} cat files/registro.txt")
    return [l for l in t.splitlines()[-ultimas:] if re.search(filtro, l)]


vistas = set()


def novas(quais=r"rota|voz da rota|Falha|falha"):
    for l in reg(r"\[(rota|falhas?|erro|app)\]| E \["):
        if l not in vistas:
            vistas.add(l)
            log("REG", l)


# ---------- a rota para dirigir (a mesma conta do app, um pedido por vez) ----------

def osrm(a, b, rumo=None):
    u = f"https://router.project-osrm.org/route/v1/driving/{a[1]:.6f},{a[0]:.6f};{b[1]:.6f},{b[0]:.6f}?steps=true&overview=full&geometries=geojson"
    if rumo is not None:
        u += f"&bearings={round(rumo) % 360},45;&radiuses=60;unlimited"
    j = json.load(urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=20))
    r = j["routes"][0]
    pts = [(y, x) for x, y in r["geometry"]["coordinates"]]
    man = []
    for s in r["legs"][0]["steps"]:
        man.append((s["maneuver"]["location"][1], s["maneuver"]["location"][0], s["maneuver"]["type"], s["maneuver"].get("modifier"), s.get("name")))
    return pts, man, r["distance"]


def dist(a, b):
    k = math.cos(math.radians((a[0] + b[0]) / 2))
    return math.hypot((a[0] - b[0]) * 110574, (a[1] - b[1]) * 111320 * k)


def rumo(a, b):
    k = math.cos(math.radians(a[0]))
    return math.degrees(math.atan2((b[1] - a[1]) * 111320 * k, (b[0] - a[0]) * 110574)) % 360


class Carro:
    def __init__(self, pts):
        self.novo(pts)
        self.h = rumo(pts[0], pts[1])
        self.v = 0.0

    def novo(self, pts):
        self.p = [pts[0]]
        for q in pts[1:]:
            if dist(self.p[-1], q) > 0.3:
                self.p.append(q)
        self.ac = [0.0]
        for i in range(1, len(self.p)):
            self.ac.append(self.ac[-1] + dist(self.p[i - 1], self.p[i]))
        self.s = 0.0

    def total(self):
        return self.ac[-1]

    def onde(self, s):
        s = max(0.0, min(self.total(), s))
        for i in range(1, len(self.ac)):
            if self.ac[i] >= s:
                f = (s - self.ac[i - 1]) / max(1e-6, self.ac[i] - self.ac[i - 1])
                a, b = self.p[i - 1], self.p[i]
                return (a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f), rumo(a, b)
        return self.p[-1], self.h

    def onde_fica(self, x):
        """Em que metro do caminho DO CARRO fica a manobra [x]."""
        i = min(range(len(self.p)), key=lambda k: dist(self.p[k], (x["lat"], x["lon"])))
        return self.ac[i] if dist(self.p[i], (x["lat"], x["lon"])) < 8 else -1.0

    def anda(self, dt, alvo):
        # freia nas curvas dos próximos 40 m
        _, h0 = self.onde(self.s)
        _, h1 = self.onde(self.s + 25)
        curva = abs((h1 - h0 + 540) % 360 - 180)
        quer = alvo if curva < 25 else min(alvo, 28.0)
        self.v += max(-14 * dt, min(9 * dt, quer - self.v))
        self.s += self.v / 3.6 * dt
        p, h = self.onde(self.s)
        self.h = h
        return p, h


ultimo = [time.time()]


def passo(c, alvo):
    dt = 1.0
    p, h = c.anda(dt, alvo)
    gps(p[0], p[1], c.v, h)
    ultimo[0] += dt
    e = ultimo[0] - time.time()
    if e > 0:
        time.sleep(e)
    else:
        ultimo[0] = time.time()
    return p, h


def poli(t, p=1e6):
    out, i, la, lo = [], 0, 0, 0
    while i < len(t):
        for k in range(2):
            sh_ = res = 0
            while True:
                b = ord(t[i]) - 63
                i += 1
                res |= (b & 31) << sh_
                sh_ += 5
                if b < 32:
                    break
            v = ~(res >> 1) if res & 1 else res >> 1
            if k == 0:
                la += v
            else:
                lo += v
        out.append((la / p, lo / p))
    return out


def rota_do_app():
    """A rota que o app guardou (a resposta do serviço, inteira): os pontos, as manobras com os metros, e o texto cru."""
    t = sh(f"run-as {PKG} cat files/rota.json")
    if not t.strip().startswith("{"):
        return None
    try:
        o = json.loads(t)
    except Exception:
        return None
    r = json.loads(o["osrm"])["routes"][0]
    pts, man, m = [], [], 0.0
    for s_ in r["legs"][0]["steps"]:
        x = s_["maneuver"]
        man.append(dict(m=m, lat=x["location"][1], lon=x["location"][0], tipo=x["type"], mod=x.get("modifier"), a=x.get("bearing_before"), b=x.get("bearing_after"), nome=s_.get("name")))
        g = poli(s_["geometry"])
        for q in (g if not pts else g[1:]):
            if pts:
                m += dist(pts[-1], q)
            pts.append(q)
    return dict(pts=pts, man=man, cru=o["osrm"], nome=o["nome"])


def curva(x):
    return abs((x["b"] - x["a"] + 540) % 360 - 180)


def segue(c, ate, alvo=46.0, fotos=(), max_s=600):
    """Dirige pela rota do app até [ate] metros; [fotos] = (metros, nome)."""
    fotos = list(fotos)
    t = time.time()
    while c.s < min(ate, c.total() - 0.5) and time.time() - t < max_s:
        passo(c, alvo)
        while fotos and c.s >= fotos[0][0]:
            foto(fotos.pop(0)[1])
        novas()


def reto(c, metros, alvo=40.0, para=None):
    """Segue reto para onde o carro aponta (a direção de uns metros antes), sem ligar para a rota."""
    p, _ = c.onde(c.s)
    h = rumo(c.onde(c.s - 25)[0], p)
    r = math.radians(h)
    pts = [(p[0] + d * math.cos(r) / 110574, p[1] + d * math.sin(r) / (111320 * math.cos(math.radians(p[0])))) for d in range(0, metros + 60, 20)]
    c.novo(pts)
    andou = 0
    while c.s < metros:
        passo(c, alvo)
        novas()
        if para and para():
            break
    return c.s


def entra(c, r):
    """O carro passa a seguir a rota nova, do ponto dela mais perto dele."""
    p, _ = c.onde(c.s)
    i = min(range(len(r["pts"])), key=lambda k: dist(r["pts"][k], p))
    v = c.v
    c.novo([p] + r["pts"][i + 1:] if i + 1 < len(r["pts"]) else [p, r["pts"][-1]])
    c.v = v
    # os metros da rota do app no ponto em que o carro entrou nela
    m = 0.0
    for k in range(1, i + 1):
        m += dist(r["pts"][k - 1], r["pts"][k])
    return m


def espera(cond, s, c=None, alvo=0.0):
    t = time.time()
    while time.time() - t < s:
        if cond():
            return True
        if c is not None:
            passo(c, alvo)
        else:
            time.sleep(1)
        novas()
    return cond()


def desempenho(nome):
    pid = sh(f"pidof {PKG}").strip()
    g = sh(f"dumpsys gfxinfo {PKG}")
    pega = [l.strip() for l in g.splitlines() if re.search(r"Total frames|Janky frames:|50th percentile:|90th percentile:|99th percentile:", l)][:5]
    cpu = [l for l in sh(f"top -b -n 2 -d 4 -p {pid}").splitlines() if l.strip().startswith(pid)][-1:]
    mem = [l.strip() for l in sh(f"dumpsys meminfo {PKG} | grep -E 'TOTAL|Native Heap|Dalvik Heap'").splitlines()][:3]
    log("DESEMPENHO", nome, pega, "cpu:", cpu, "mem:", mem)
    sh(f"dumpsys gfxinfo {PKG} reset")


VISTA = [0, 204, 1920, 1007]


def ponto(x, y):
    """dp dentro da aba Estrada (1280 dp de largura, 535 de altura, a partir de 136) -> toque; y negativo = de baixo para cima."""
    b = VISTA
    yy = y if y >= 0 else (b[3] - b[1]) / 1.5 + y
    sh(f"input tap {round(b[0] + x * 1.5)} {round(b[1] + yy * 1.5)}")


def prepara(apk):
    adb("wait-for-device")
    # o emulador diz que ligou antes de os serviços estarem de pé
    for k in range(60):
        if "package:" in sh("pm path android") and re.match(r"^\d+$", sh("settings get system screen_off_timeout").strip() or "x"):
            break
        time.sleep(2)
    time.sleep(10)
    log("sistema de pé depois de", k, "tentativas")
    sh("wm size 1920x1080")
    sh("wm density 240")
    sh("settings put secure location_mode 3")
    sh("settings put secure location_providers_allowed +gps")
    sh("settings put system screen_off_timeout 1800000")
    sh("svc power stayon true")
    for k in range(8):
        o = subprocess.run(["adb", "install", "-g", "-r", apk], capture_output=True, timeout=300)
        o = (o.stdout + o.stderr).decode(errors="replace").strip()
        log("instala", o[-200:])
        if "Success" in o:
            break
        time.sleep(8)
    sh(f"appops set {PKG} SYSTEM_ALERT_WINDOW allow")
    sh(f"dumpsys deviceidle whitelist +{PKG}")
    log("android", sh("getprop ro.build.version.release").strip(), sh("wm size").strip().replace("\n", " "))

    controle()


def abre(ini):
    """Abre o app no lugar [ini], acerta a velocidade do GPS e espera o aviso da primeira vez acabar; fica na aba Estrada."""
    global ESCALA_VEL
    for _ in range(4):
        gps(ini[0], ini[1], 36.0, 90.0)
        time.sleep(1)
    sh(f"am start -n {PKG}/.MainActivity --ei aba 0")
    for _ in range(12):
        gps(ini[0], ini[1], 36.0, 90.0)
        time.sleep(1)
    vistos = []
    for k in range(6):
        gps(ini[0], ini[1] + k * 0.0001, 36.0, 90.0)
        for _ in range(3):
            time.sleep(0.3)
            vistos.append(gps_visto())
    log("GPS:", vistos)
    p, v, b, e = gps_visto()
    if v:
        ESCALA_VEL = 10.0 / v
        gps(ini[0], ini[1], 36.0, 90.0)
        time.sleep(1.2)
        log("36 km/h viraram", v, "m/s; com a correção:", gps_visto())
    # a primeira abertura tem um aviso falado (a tela da BYD que aqui não existe): espera ele acabar
    for k in range(110):
        gps(ini[0], ini[1], 0.0, 90.0)
        time.sleep(1)
        if k % 10 == 9 and any("conversa encerrada" in l for l in reg(r"janelinha")):
            break
    log("primeira abertura terminou")
    foto("e01-primeira-tela")
    # avisos da primeira vez, se houver
    for _ in range(4):
        r = dump()
        x = acha(r, lambda n: n.get("class", "").endswith("Button") and (n.get("text") or "").lower() in ("fechar", "agora não", "depois", "ok", "entendi", "pular", "cancelar"))
        if not x:
            break
        log("fecho o aviso:", x[0].get("text"))
        toca(x[1])
        time.sleep(1)

    # a aba Estrada, no modo Mapa
    sh(f"am start -n {PKG}/.MainActivity --ei aba 1")
    time.sleep(4)
    foto("e02-aba-estrada")

    ponto(779, -50)
    time.sleep(2)
    foto("e02-mapa-sem-rota")


def pede_rota(texto, acha_nome):
    ponto(738, -112)
    time.sleep(2)
    r = dump()
    campo = acha(r, lambda n: n.get("class", "").endswith("EditText"))
    if not campo:
        foto("e03-sem-dialogo")
        raise SystemExit("o diálogo não abriu")
    toca(campo[1], 0.3)
    time.sleep(1)
    sh(f"input text '{texto}'")
    time.sleep(1)
    foto("e03-digitando")
    sh("input keyevent 66")
    time.sleep(6)
    r = dump()
    foto("e04-resultados")
    achados = [(n.get("text"), list(map(int, re.findall(r"-?\d+", n.get("bounds"))))) for n in r.iter("node") if n.get("class", "").endswith("Button") and n.get("text")]
    log("botões:", [a[0] for a in achados])
    bon = [a for a in achados if acha_nome in a[0].lower()]
    if not bon:
        raise SystemExit("não achei o destino")
    t0 = time.time()
    toca(bon[0][1])
    if not espera(lambda: rota_do_app() is not None, 25):
        foto("e05-sem-rota")
        raise SystemExit("a rota não veio")
    log("rota no app em", round(time.time() - t0, 1), "s")
    r = rota_do_app()
    log("destino", r["nome"], "manobras", [(round(x["m"]), x["tipo"], x["mod"], x["nome"], round(curva(x)) if x["a"] is not None else None) for x in r["man"]])
    time.sleep(3)
    foto("e05-rota-aberta")
    ultimo[0] = time.time()
    return r


def main():
    prepara(sys.argv[1])
    # sai da Arena Pantanal; o destino é digitado na tela
    abre((-15.60240, -56.12190))
    r = pede_rota("Parque%sTia%sNair%sCuiaba", "nair")

    def erra(c, r, depois, com_rede):
        """Segue até a primeira virada de verdade a mais de [depois] metros daqui, e nela passa reto."""
        vir = [x for x in r["man"] if x["tipo"] in ("turn", "end of road", "roundabout", "rotary") and x["mod"] != "straight"]
        x = next((x for x in vir if c.onde_fica(x) > c.s + depois and 60 <= curva(x) <= 120), None)
        if x is None:
            log("não há virada para errar")
            return None
        s = c.onde_fica(x)
        log(f"vou errar a virada de {round(x['m'])} m ({x['mod']}, {round(curva(x))} graus, {x['nome']})")
        segue(c, s - 22, alvo=52.0, fotos=[(max(c.s + 1, s - 130), "e08-antes-da-que-vou-errar" + ("" if com_rede else "-sem-rede"))])
        falta = s - c.s
        if not com_rede:
            sh("svc wifi disable")
            sh("svc data disable")
            log("sem internet")
            ultimo[0] = time.time()
        antes = r["cru"]
        t = time.time()
        andou = reto(c, 330 if com_rede else 260, alvo=40.0, para=lambda: (rota_do_app() or r)["cru"] != antes)
        nova = rota_do_app()
        log("PASSEI RETO: a esquina ficou", round(andou - falta), "m para trás; rota nova:", nova["cru"] != antes, "em", round(time.time() - t, 1), "s")
        foto("e09-refeita" if com_rede else "e12-fora-sem-internet")
        if not com_rede:
            espera(lambda: False, 8, c, 25.0)
            sh("svc wifi enable")
            sh("svc data enable")
            t1 = time.time()
            ok = espera(lambda: (rota_do_app() or r)["cru"] != antes, 60, c, 25.0)
            nova = rota_do_app()
            log("a internet voltou; rota refeita:", ok, "em", round(time.time() - t1), "s")
        if nova["cru"] == antes:
            return None
        entra(c, nova)
        log("viradas da nova:", [(round(x["m"]), x["mod"], x["nome"]) for x in nova["man"]][:8])
        return nova

    c = Carro(r["pts"])
    vir = [x for x in r["man"] if x["tipo"] in ("turn", "end of road", "fork", "roundabout", "rotary") and x["m"] > 60]
    log("viradas:", [(round(x["m"]), x["mod"], x["nome"]) for x in vir])
    if vir:
        s0 = c.onde_fica(vir[0])
        segue(c, s0 + 30, fotos=[(max(5, s0 - 160), "e06-antes-da-primeira"), (max(8, s0 - 12), "e07-na-primeira")])
    sh(f"dumpsys gfxinfo {PKG} reset")
    nova = erra(c, r, 250.0, True)
    segue(c, c.s + 250, alvo=52.0)
    desempenho("mapa com rota")

    # os botões e o modo Carro
    ponto(698, -50)
    segue(c, c.s + 40)
    foto("e17-modo-carro")
    ponto(779, -50)
    segue(c, c.s + 15)
    ponto(592, -58)
    segue(c, c.s + 15)
    foto("e18-sem-voz")
    ponto(592, -58)
    segue(c, c.s + 15)
    ponto(494, -58)
    segue(c, c.s + 10)
    foto("e19-waze-nao-instalado")
    ponto(396, -58)
    segue(c, c.s + 12)
    foto("e20-encerrar-pede-outro-toque")
    segue(c, c.s + 60)
    ponto(515, 90)
    segue(c, c.s + 30)
    # o pop-up por cima da tela inicial
    ponto(80, 34)
    segue(c, c.s + 60)
    foto("e10-popup")
    desempenho("pop-up com rota")
    sh(f"am start -n {PKG}/.MainActivity --ei aba 1")
    segue(c, c.s + 40)

    # o app cai no meio da viagem
    log("fecho o app à força")
    sh(f"am force-stop {PKG}")
    segue(c, c.s + 60)
    sh(f"am start -n {PKG}/.MainActivity --ei aba 1")
    segue(c, c.s + 160)
    foto("e11-reaberto")

    # fora da rota e sem internet; o sinal volta depois
    r = rota_do_app()
    m = entra(c, r)
    erra(c, r, 300.0, False)

    # até o fim
    fim = c.total()
    segue(c, fim, alvo=55.0, fotos=[(max(c.s + 5, fim - 260), "e13-chegando"), (max(c.s + 8, fim - 60), "e14-perto-do-fim")], max_s=900)
    for _ in range(4):
        passo(c, 0.0)
        novas()
    foto("e15-chegou")
    log("acabou sozinha:", espera(lambda: rota_do_app() is None, 40, c, 0.0))
    time.sleep(2)
    foto("e16-depois")
    desempenho("fim")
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
        print(adb("logcat", "-d", "-t", "300", "*:E")[-5000:])
