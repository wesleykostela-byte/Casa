#!/usr/bin/env python3
"""Quem pede quadros sem parar na aba Estrada?"""
import roteiro as R
from roteiro import *


def quadros(nome, s=10, com_gps=None):
    sh(f"dumpsys gfxinfo {PKG} reset")
    adb("logcat", "-c")
    t = time.time()
    while time.time() - t < s:
        if com_gps:
            gps(*com_gps)
        time.sleep(1)
    g = sh(f"dumpsys gfxinfo {PKG}")
    n = re.search(r"Total frames rendered: (\d+)", g)
    log("QUADROS", nome, n and n.group(1), "em", s, "s")
    l = adb("logcat", "-d", "-s", "QUEM:W").splitlines()
    print("\n".join(l[-45:]), flush=True)


def perfil(nome):
    pid = sh(f"pidof {PKG}").strip()
    sh(f"am profile start {pid} /data/local/tmp/{nome}.trace")
    time.sleep(3)
    sh(f"am profile stop {pid}")
    time.sleep(2)
    adb("pull", f"/data/local/tmp/{nome}.trace", f"/tmp/{nome}.trace")
    home = os.environ.get("ANDROID_HOME") or "/usr/local/lib/android/sdk"
    r = subprocess.run([home + "/platform-tools/dmtracedump", "-o", f"/tmp/{nome}.trace"], capture_output=True, timeout=120)
    t = r.stdout.decode(errors="replace")
    ls = [l for l in t.splitlines() if re.search(r"invalidate|scheduleTraversals|requestLayout|postInvalidate|setText|onDraw|wesley", l)]
    print("===== TRACO", nome, len(t))
    print("\n".join(ls[:160]))
    print("===== FIM DO TRACO", flush=True)


def main():
    prepara(sys.argv[1])
    ini = (-15.60240, -56.12190)
    abre(ini)
    time.sleep(5)
    quadros("mapa sem rota, sem GPS")
    quadros("mapa sem rota, com GPS parado", com_gps=(ini[0], ini[1], 0.0, 90.0))
    perfil("mapa")
    ponto(698, -50)
    time.sleep(2)
    quadros("carro, sem GPS")
    sh(f"am start -n {PKG}/.MainActivity --ei aba 2")
    time.sleep(2)
    quadros("aba Viagem, sem GPS")
    sh(f"am start -n {PKG}/.MainActivity --ei aba 0")
    time.sleep(2)
    quadros("aba Jarvis, sem GPS")
    print("ROTEIRO COMPLETO", flush=True)


if __name__ == "__main__":
    try:
        main()
    finally:
        print("===== REGISTRO")
        for l in reg("."):
            print(l[:300])
        print("===== FIM DO REGISTRO")
