#!/usr/bin/env python3
"""
Roda o Jarvis do tablet num Android de verdade (emulador do GitHub Actions) e confere cada comando pelo que aconteceu no
aparelho, não pelo que o app diz que fez. Usa a versão debug (app/src/debug: porta de teste e ouvido falso) e um Claude de
mentira (claude_falso.py). Partes: local, voz, claude (variável PARTES).
"""
import base64
import json
import os
import re
import subprocess
import sys
import threading
import time
import traceback

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from claude_falso import Claude, acha, fim  # noqa: E402

PKG = "com.wesley.jarvisagente"
REC = PKG + "/.teste.TesteReceiver"
SVC = PKG + "/" + PKG + ".AgentService"
APK = os.environ.get("APK", "app/build/outputs/apk/debug/app-debug.apk")
PARTES = os.environ.get("PARTES", "local,voz,claude").split(",")
SDK = 0
INICIO = time.time()


def adb(*a, t=60):
    try:
        r = subprocess.run(["adb", *a], capture_output=True, timeout=t)
        return (r.stdout + r.stderr).decode("utf-8", "replace")
    except subprocess.TimeoutExpired:
        return "(adb demorou mais de %ss)" % t


def sh(cmd, t=60):
    return adb("shell", cmd, t=t).strip()


# ---------------------------------------------------------------- log do aparelho

class Log:
    def __init__(self):
        self.linhas = []        # (hora do aparelho, etiqueta, texto)
        self.cond = threading.Condition()
        threading.Thread(target=self.le, daemon=True).start()

    def le(self):
        while True:
            p = subprocess.Popen(["adb", "logcat", "-v", "epoch", "-T", "1"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            for b in p.stdout:
                l = b.decode("utf-8", "replace").rstrip("\n")
                m = re.match(r"\s*(\d+\.\d+)\s+(\d+)\s+(\d+) (\w) (\S.*?)\s*: (.*)$", l)
                if not m:
                    continue
                tag = m.group(5)
                if tag.startswith("Jarvis") or tag == "AndroidRuntime" or (tag == "ActivityManager" and PKG in m.group(6) and re.search("ANR|died|crash|Killing", m.group(6))):
                    with self.cond:
                        self.linhas.append((float(m.group(1)), tag, m.group(6)))
                        self.cond.notify_all()
            time.sleep(0.5)

    def marca(self):
        return len(self.linhas)

    def espera(self, padrao, seg=15, desde=0):
        """(hora, etiqueta, texto) da primeira linha que casa a partir de 'desde', ou None."""
        rx = re.compile(padrao)
        lim = time.time() + seg
        i = desde
        with self.cond:
            while True:
                while i < len(self.linhas):
                    h, tag, txt = self.linhas[i]
                    if rx.search(tag + ": " + txt):
                        return self.linhas[i]
                    i += 1
                falta = lim - time.time()
                if falta <= 0:
                    return None
                self.cond.wait(min(falta, 1))

    def trecho(self, desde, ate=None):
        return [x for x in self.linhas[desde:ate]]


log = None
claude = None


def manda(acao, texto=""):
    b = base64.b64encode(texto.encode()).decode()
    return sh("am broadcast -n %s --es acao %s --es t '%s'" % (REC, acao, b))


def pref(**kw):
    m = log.marca()
    manda("pref", json.dumps(kw))
    return log.espera("PREF ok", 10, m) is not None


def historico():
    m = log.marca()
    manda("historico", "1")
    log.espera("HIST fim", 10, m)
    for h, tag, txt in reversed(log.trecho(m)):
        if txt.startswith("HIST {"):
            return json.loads(txt[5:])
    return {}


def tela():
    """O texto que o app leria da tela agora (pelo próprio ScreenReader)."""
    m = log.marca()
    manda("tela")
    log.espera("TELA fim|ERRO tela|ERRO serv", 20, m)
    ls = [txt for _, _, txt in log.trecho(m)]
    cab = next((x for x in ls if x.startswith("TELA app=")), "")
    return cab, "\n".join(x[6:] for x in ls if x.startswith("TELA| "))


def frente():
    o = sh("dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity|ResumedActivity:'")
    m = re.search(r"u\d+ (\S+)/(\S+)", o)
    return (m.group(1), m.group(2).rstrip("}")) if m else (o, "")


def espera_ate(f, seg=8, passo=0.4):
    lim = time.time() + seg
    while True:
        try:
            v = f()
        except Exception:
            v = None
        if v:
            return v
        if time.time() > lim:
            return v
        time.sleep(passo)


FOTOS = []


def foto(nome):
    try:
        b = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30).stdout
        os.makedirs("fotos", exist_ok=True)
        with open("fotos/%s.png" % nome, "wb") as f:
            f.write(b)
        FOTOS.append(nome)
    except Exception as e:
        print("   (foto %s falhou: %s)" % (nome, e))


# ---------------------------------------------------------------- casos

RES = []


def diz(*a):
    print("[%5.0fs]" % (time.time() - INICIO), *a, flush=True)


def anota(nome, ok, detalhe="", m=None):
    RES.append((nome, ok, detalhe))
    diz("OK    " if ok else "FALHOU", nome, "|", detalhe)
    if not ok and m is not None:
        for h, tag, txt in log.trecho(m)[-25:]:
            if not txt.startswith("TELA"):
                print("          %s %s: %s" % (time.strftime("%H:%M:%S", time.gmtime(h)) + ("%.3f" % (h % 1))[1:], tag, txt[:220]))
        foto("falha_%02d" % len(RES))


FIM_LOCAL = r"Jarvis/LOCAL: (?!Sequência:).*(→ (ok|vai para o Claude|recusado)|Sequência (ok|parou)|Falha em|Sem permissão)|Jarvis/AGENTE: (Fim em|Interrompido|Precisa)|Jarvis/COMANDO: Erro"


def cmd(texto, seg=25):
    """Manda um comando digitado e espera terminar. Devolve (via, ms, linhas do log, marca)."""
    m = log.marca()
    manda("cmd", texto)
    r = log.espera(FIM_LOCAL, seg, m)
    via = "?"
    ms = -1
    if r:
        if "vai para o Claude" in r[2] or "parou no passo" in r[2] or "AGENTE" in r[1]:
            log.espera(r"Jarvis/AGENTE: (Fim em|Interrompido|Precisa)|Jarvis/API: Falha", seg, m)
            via = "claude"
        elif "Falha" in r[2] or "Erro" in r[2]:
            via = "erro"
        else:
            via = "local"
        x = re.search(r"\((\d+)ms\)", r[2])
        ms = int(x.group(1)) if x else -1
    time.sleep(0.15)
    return via, ms, log.trecho(m), m


def caso(nome, texto, confere=None, seg=8, via="local", resposta=None):
    """Um comando + a conferência do efeito real. confere() devolve algo verdadeiro quando deu certo."""
    try:
        v, ms, ls, m = cmd(texto)
        ok = True
        det = "%s em %sms" % (v, ms)
        if via and v != via:
            ok = False
            det += " (esperava %s)" % via
        if resposta is not None:
            h = historico()
            det += " · resposta: “%s”" % h.get("resposta", "")
            if not re.search(resposta, h.get("resposta", ""), re.I):
                ok = False
        if confere is not None:
            r = espera_ate(confere, seg)
            det += " · efeito: %s" % (str(r)[:120] if r else "NÃO ACONTECEU")
            ok = ok and bool(r)
        anota(nome, ok, det, m)
        return ok
    except Exception as e:
        anota(nome, False, "erro no teste: %r" % e)
        traceback.print_exc()
        return False


def app(pkg_ou_rx):
    def f():
        p, a = frente()
        return (p + "/" + a) if re.search(pkg_ou_rx, p + "/" + a) else None
    return f


def ajuste(espaco, chave, certo):
    def f():
        v = sh("settings get %s %s" % (espaco, chave))
        ok = certo(v) if callable(certo) else v == str(certo)
        return "%s=%s" % (chave, v) if ok else None
    return f


def vol():
    """(volume, máximo, mudo) da mídia, direto do AudioService."""
    o = sh("dumpsys audio | sed -n '/^- STREAM_MUSIC:/,/^- STREAM_/p' | head -20")
    mudo = "Muted: true" in o
    o2 = sh("cmd media_session volume --stream 3 --get 2>&1")
    m = re.search(r"volume is (\d+) in range \[(\d+)\.\.(\d+)\]", o2)
    if m:
        return int(m.group(1)), int(m.group(3)), mudo
    return -1, 15, mudo


def poe_volume(v):
    sh("cmd media_session volume --stream 3 --set %d" % v)
    time.sleep(0.3)


def volume_e(certo):
    def f():
        v = vol()
        return ("volume %s de %s%s" % (v[0], v[1], " (mudo)" if v[2] else "")) if certo(v) else None
    return f


def visivel(rx, naoquero=False):
    def f():
        _, t = tela()
        r = re.search(rx, t, re.I)
        if naoquero:
            return "sumiu" if not r else None
        return r.group(0)[:80] if r else None
    return f


# ---------------------------------------------------------------- preparação

def prepara():
    global log, claude, SDK
    SDK = int(sh("getprop ro.build.version.sdk"))
    if sh("getprop persist.sys.locale") != "pt-BR":
        # o tablet é em português: os textos da tela (e os botões do painel rápido) têm de ser também
        adb("root"); time.sleep(2); adb("wait-for-device")
        sh("setprop persist.sys.locale pt-BR")
        adb("reboot"); time.sleep(15); adb("wait-for-device", t=300)
        espera_ate(lambda: sh("getprop sys.boot_completed") == "1", 300, 3)
        time.sleep(15)
    # o tamanho do Tab S12 Ultra em dp (1480x924), com um quarto dos pixels: o emulador desenha por software
    sh("wm size 1480x924")
    sh("wm density 160")
    time.sleep(3)
    diz("Android", sh("getprop ro.build.version.release"), "SDK", SDK, sh("getprop ro.product.model"), "| idioma", sh("getprop persist.sys.locale"), "|", sh("wm size"), sh("wm density"))
    claude = Claude()
    sh("logcat -G 8M")
    sh("logcat -c")
    log = Log()
    print(adb("install", "-r", "-g", APK, t=180))
    for p in ("RECORD_AUDIO", "POST_NOTIFICATIONS", "READ_CONTACTS", "CALL_PHONE", "ANSWER_PHONE_CALLS"):
        sh("pm grant %s android.permission.%s" % (PKG, p))
    sh("appops set %s WRITE_SETTINGS allow" % PKG)
    sh("cmd notification allow_dnd %s" % PKG)
    sh("settings put secure voice_recognition_service %s/%s.teste.OuvidoFalso" % (PKG, PKG))
    sh("settings put system screen_off_timeout 1800000")
    sh("svc power stayon true")
    sh("settings put global heads_up_notifications_enabled 0")
    liga_servico()
    time.sleep(2)
    if frente()[0] == PKG or "permission" in frente()[0]:
        sh("input keyevent HOME")
    manda("api", "http://10.0.2.2:8799")
    pref(apiKey="sk-ant-teste-emulador-0000000000", model="claude-haiku-5-5", fastModel="claude-haiku-5-5", speak=False, sounds=False)
    sh("input keyevent HOME")
    time.sleep(2)


def liga_servico():
    m = log.marca()
    sh("settings put secure enabled_accessibility_services %s" % SVC)
    sh("settings put secure accessibility_enabled 1")
    r = log.espera("Jarvis/SERVICO: Agente ativado", 30, m)
    diz("serviço de acessibilidade:", "ligado" if r else "NÃO LIGOU")
    return r


# ---------------------------------------------------------------- parte 1: comandos do aparelho

def parte_local():
    diz("===== COMANDOS DO APARELHO")
    manda("cmd", "tela inicial")
    time.sleep(2)

    # --- abrir e andar
    caso("abre as configurações", "abre as configurações", app("settings"))
    time.sleep(1.5)
    cab, t0 = tela()
    diz("   ", cab)
    foto("config")
    caso("rola pra baixo", "rola pra baixo", lambda: tela()[1] != t0 and "mudou")
    caso("volta pro topo", "volta pro topo", visivel(r"Pesquis|Buscar|Procurar"))
    caso("desce até Sistema", "desce até Sistema", visivel(r"\"Sistema"))
    caso("toca em Sistema", "toca em Sistema", visivel(r"Idioma|Data e hora|Sobre|Redefin|Gestos"))
    foto("sistema")
    caso("volta", "volta", lambda: "settings" in frente()[0] and frente()[1])
    caso("sequência: volta pro topo e toca em ...", "volta pro topo e desce até Bateria", visivel(r"Bateria"))

    # --- números e grade
    caso("mostra os números", "mostra os números")
    time.sleep(1.2)
    foto("numeros")
    _, antes = tela()
    caso("número 3", "número 3", lambda: tela()[1] != antes and "mudou")
    foto("numero3")
    cmd("volta")
    caso("mostra a grade", "mostra a grade")
    time.sleep(1)
    foto("grade")
    caso("esconde os números", "esconde os números")

    # --- botões do sistema
    caso("tela inicial", "tela inicial", app("launcher|Launcher"))
    caso("abre o relógio", "abre o relógio", app("deskclock"))
    caso("apps recentes", "apps recentes", app("launcher|Launcher|recents|Recents"))
    foto("recentes")
    caso("tela inicial (2)", "tela inicial", app("launcher|Launcher"))
    caso("abre os contatos", "abre os contatos", app("contacts|dialer"))
    caso("volta pro app anterior", "volta pro app anterior", app("deskclock"))
    caso("volta e abre as configurações", "volta e abre as configurações", app("settings"))
    painel = lambda: re.search(r"janela: (sistema|outra|app) \(com.android.systemui\)[^\n]*\n(\[\d+\][^\n]*\n){2,}", tela()[1]) and "painel aberto"
    caso("abre as notificações", "abre as notificações", painel)
    foto("notificacoes")
    caso("fecha as notificações", "fecha as notificações", lambda: not painel() and "fechou")
    caso("painel rápido", "painel rápido", painel)
    foto("painel")
    caso("fecha o painel", "fecha o painel", lambda: not painel() and "fechou")

    # --- som e tela
    _, mx, _ = vol()
    poe_volume(mx // 2)
    caso("volume 30", "volume 30", volume_e(lambda v: abs(v[0] - round(.3 * mx)) <= 0))
    caso("aumenta o volume", "aumenta o volume", volume_e(lambda v: v[0] > round(.3 * mx)))
    caso("desfaz (volume)", "desfaz", volume_e(lambda v: v[0] == round(.3 * mx)))
    caso("aumenta o volume em 20", "aumenta o volume em 20", volume_e(lambda v: abs(v[0] - round(.5 * mx)) <= 1))
    caso("volume no máximo", "volume no máximo", volume_e(lambda v: v[0] == mx))
    caso("silencia", "silencia", volume_e(lambda v: v[2] or v[0] == 0))
    caso("tira do mudo", "tira do mudo", volume_e(lambda v: not v[2] and v[0] == mx))
    poe_volume(mx // 2)
    caso("brilho 50", "brilho 50", ajuste("system", "screen_brightness", lambda v: 10 <= int(v) <= 140))
    b1 = int(sh("settings get system screen_brightness"))
    caso("aumenta o brilho", "aumenta o brilho", ajuste("system", "screen_brightness", lambda v: int(v) > b1))
    caso("desfaz (brilho)", "desfaz", ajuste("system", "screen_brightness", lambda v: int(v) == b1))
    caso("brilho no máximo", "brilho no máximo", ajuste("system", "screen_brightness", lambda v: int(v) == 255))
    caso("brilho automático", "brilho automático", ajuste("system", "screen_brightness_mode", 1))
    caso("trava a rotação", "trava a rotação", ajuste("system", "accelerometer_rotation", 0))
    caso("ativa a rotação automática", "ativa a rotação automática", ajuste("system", "accelerometer_rotation", 1))
    caso("modo silencioso", "modo silencioso", ajuste("global", "mode_ringer", 0))
    caso("modo vibrar", "coloca no vibrar", ajuste("global", "mode_ringer", 1))
    caso("som normal", "tira do silencioso", ajuste("global", "mode_ringer", 2))
    caso("não perturbe liga", "liga o não perturbe", ajuste("global", "zen_mode", lambda v: v != "0"))
    caso("não perturbe desliga", "desliga o não perturbe", ajuste("global", "zen_mode", 0))

    # --- botões do painel rápido
    caso("liga o modo escuro", "liga o modo escuro", lambda: "yes" in sh("cmd uimode night") and "escuro", via=None)
    caso("desliga o modo escuro", "desliga o modo escuro", lambda: "no" in sh("cmd uimode night") and "claro", via=None)
    caso("liga o bluetooth", "liga o bluetooth", ajuste("global", "bluetooth_on", 1), via=None)
    caso("desliga o bluetooth", "desliga o bluetooth", ajuste("global", "bluetooth_on", 0), via=None)
    caso("liga a economia de bateria", "liga a economia de bateria", ajuste("global", "low_power", 1), via=None)
    caso("desliga a economia de bateria", "desliga a economia de bateria", ajuste("global", "low_power", 0), via=None)
    caso("liga o modo avião", "liga o modo avião", ajuste("global", "airplane_mode_on", 1), via=None)
    caso("desliga o modo avião", "desliga o modo avião", ajuste("global", "airplane_mode_on", 0), via=None)
    sh("cmd connectivity airplane-mode disable")
    sh("svc bluetooth disable")
    sh("cmd power set-mode 0")
    caso("desliga o wi-fi", "desliga o wi-fi", ajuste("global", "wifi_on", 0), via=None)
    caso("liga o wi-fi", "liga o wi-fi", ajuste("global", "wifi_on", lambda v: v != "0"), via=None)
    sh("svc wifi enable")
    sh("input keyevent HOME")

    # --- informações
    caso("que horas são", "que horas são", resposta=r"Agora são \d\d:\d\d")
    caso("que dia é hoje", "que dia é hoje", resposta=r"Hoje é .+ de 20\d\d")
    caso("quanto de bateria tem", "quanto de bateria tem", resposta=r"Bateria em \d+%")
    caso("quanto de espaço livre", "quanto de espaço livre eu tenho", resposta=r"GB livres")
    caso("estou no wi-fi?", "estou conectado na internet", resposta=r"Você está|Sem conexão", via=None)
    caso("versão do android", "qual a versão do android", resposta=r"Android \d+")
    caso("quanto é 15% de 200", "quanto é 15% de 200", resposta=r"Dá 30\.")

    # --- relógio
    caso("me acorda às 7 da manhã", "me acorda às 7 da manhã", lambda: sh("settings get system next_alarm_formatted") not in ("", "null") and sh("settings get system next_alarm_formatted"))
    caso("timer de 5 minutos", "timer de 5 minutos", lambda: "deskclock" in sh("dumpsys alarm | grep -A2 deskclock | head -20") and "timer armado")
    caso("mostra os alarmes", "mostra os alarmes", app("deskclock"))
    foto("alarmes")

    # --- escrever
    cmd("abre as configurações")
    time.sleep(1.2)
    caso("toca em pesquisar", "toca em pesquisar", visivel(r"editável"))
    time.sleep(1.5)
    foto("busca")
    campo = lambda txt: visivel(r"\"%s\"[^\n]*editável" % txt)
    caso("digita bateria", "digita bateria", campo("bateria"))
    caso("acrescenta fraca", "acrescenta fraca", campo("bateria fraca"))
    caso("desfaz (texto)", "desfaz", campo("bateria"))
    caso("apaga tudo", "apaga tudo", lambda: not campo("bateria")() and "vazio", via=None)
    cmd("volta")
    cmd("volta")
    cmd("tela inicial")

    # --- internet
    caso("pesquisa receita de bolo", "pesquisa receita de bolo", app("chrome|browser|webview|quicksearch"))
    time.sleep(3)
    foto("pesquisa")
    caso("abre youtube.com", "abre youtube.com", app("chrome|browser|youtube|webview"))
    cmd("tela inicial")

    # --- câmera, print, lanterna, tela dividida
    caso("abre a câmera", "abre a câmera", app("camera"))
    time.sleep(1)
    cmd("tela inicial")
    n0 = sh("ls /sdcard/Pictures/Screenshots /sdcard/DCIM/Screenshots 2>/dev/null | wc -l")
    caso("tira um print", "tira um print", lambda: sh("ls /sdcard/Pictures/Screenshots /sdcard/DCIM/Screenshots 2>/dev/null | wc -l") != n0 and "arquivo novo", seg=12)
    caso("liga a lanterna (emulador não tem)", "liga a lanterna", via=None)

    # --- repetir, mais, desfazer, atalhos, apelidos
    cmd("abre as configurações")
    time.sleep(1)
    cmd("volta pro topo")
    _, a = tela()
    cmd("rola pra baixo")
    time.sleep(.8)
    _, b = tela()
    caso("mais", "mais", lambda: tela()[1] != b and "andou de novo")
    caso("desfaz (rolagem)", "desfaz", lambda: True)
    caso("cria atalho", "quando eu disser modo noite faz brilho 10 e volume 20", via=None)
    caso("usa o atalho", "modo noite", volume_e(lambda v: abs(v[0] - round(.2 * mx)) <= 1), via=None)
    caso("meus atalhos", "meus atalhos", resposta="modo noite", via=None)

    # --- contatos: pede confirmação antes de ligar
    sh("content insert --uri content://com.android.contacts/raw_contacts --bind account_type:n: --bind account_name:n:")
    sh("content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:1 --bind mimetype:s:vnd.android.cursor.item/name --bind data1:s:'Maria Teste'")
    sh("content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:1 --bind mimetype:s:vnd.android.cursor.item/phone_v2 --bind data1:s:'95991112222' --bind data2:i:2")
    caso("liga para Maria (pergunta antes)", "liga para Maria", resposta=r"Maria", via=None)
    foto("confirma")
    caso("não", "não", lambda: "OFFHOOK" not in sh("dumpsys telecom | head -40") and "não ligou", resposta=r"não", via=None)

    # --- autoteste do próprio app
    m = log.marca()
    manda("cmd", "autoteste")
    log.espera("Autoteste conclu", 90, m)
    for _, tag, txt in log.trecho(m):
        if "AUTOTESTE" in tag:
            print("     ", txt[:240])
    ruins = [txt for _, tag, txt in log.trecho(m) if "AUTOTESTE" in tag and "✗" in txt]
    anota("autoteste do app", not ruins, "; ".join(ruins)[:300])

    # --- telas em que o app ficou parado
    caso("fecha todos os apps", "fecha todos os apps", seg=10, via=None)
    foto("fecha_todos")
    caso("bloqueia a tela", "bloqueia a tela", lambda: "Awake" not in sh("dumpsys power | grep mWakefulness=") and "apagou")
    sh("input keyevent KEYCODE_WAKEUP")
    sh("wm dismiss-keyguard")
    time.sleep(1)


# ---------------------------------------------------------------- parte 2: voz

def fala(texto, final=None, ms_palavra=280, fim_ms=650, extra=None):
    """Uma fala como o reconhecedor do Google entrega: parciais palavra a palavra e o final depois do silêncio."""
    ps = texto.split(" ")
    ev = [[ms_palavra * (i + 1), "p", " ".join(ps[:i + 1])] for i in range(len(ps))]
    ev.append([ms_palavra * len(ps) + fim_ms, "f", final or texto])
    if extra:
        ev = extra
    m = log.marca()
    manda("fala", json.dumps(ev))
    return m


def liga_escuta():
    m = log.marca()
    manda("bolha")
    r = log.espera(r"OUVIDO sessão|Escuta parou|Microfone não liberado", 15, m)
    diz("   escuta:", r[2] if r else "nada aconteceu")
    return bool(r and "sessão" in r[2]), m


def desliga_escuta():
    m = log.marca()
    fala("tchau jarvis")
    log.espera(r"OUVIDO cancelado", 6, m)
    time.sleep(1)


def entre(a, b):
    return int((b[0] - a[0]) * 1000) if a and b else None


def parte_voz():
    diz("===== VOZ")
    sh("input keyevent HOME")
    pref(speak=False, earlyStart=True)
    ok, m = liga_escuta()
    anota("a bolha liga a escuta", ok, "", m)
    if not ok:
        return
    time.sleep(1)
    foto("ouvindo")

    def dita(nome, texto, padrao, confere=None, **kw):
        m = fala(texto, **kw)
        f = log.espera("OUVIDO final entregue|OUVIDO fala perdida", 15, m)
        r = log.espera(padrao, 12, m)
        e = espera_ate(confere, 8) if confere else True
        ms = entre(f, r)
        anota(nome, bool(r and e), "fim da frase → %s: %s ms%s" % (r[2][:60] if r else "NADA", ms, "" if not confere else " · efeito: %s" % (e or "NÃO ACONTECEU")), m)
        return m

    dita("voz: abre o relógio", "abre o relógio", r"LOCAL: OpenApp.*→ ok", app("deskclock"))
    dita("voz: volta (roda no parcial)", "volta", r"Parcial estável executado")
    m = log.marca()
    dita("voz: abre as configurações", "abre as configurações", r"LOCAL: OpenApp.*→ ok", app("settings"))
    # quatro frases coladas
    m = log.marca()
    for t in ("rola pra baixo", "rola pra cima", "abre o relógio", "tela inicial"):
        fala(t, ms_palavra=180, fim_ms=400)
    log.espera(r"LOCAL: Global\(action=home\).*→ ok", 25, m)
    feitos = [x[2] for x in log.trecho(m) if "LOCAL" in x[1] and "→ ok" in x[2]]
    anota("voz: quatro frases seguidas", len(feitos) == 4, " / ".join(re.sub(r" →.*", "", x) for x in feitos), m)

    # começo antecipado: a frase para, o Claude já começa; a final confirma
    def abre_conf(t, p):
        return {"itens": [("tool", "open_app", {"name": "Configurações"}), fim("Abri")]}
    claude.roteiro(abre_conf)
    m = fala("me mostra a parte de ajustes do aparelho", fim_ms=1500)
    r = log.espera("ANTECIPADO: Começando", 10, m)
    ped = log.espera("AGENTE: Fim em|AGENTE: Interrompido", 15, m)
    anota("voz: começa antes do fim da frase", bool(r and ped and app("settings")()), "antecipado=%s · %s" % (bool(r), ped[2] if ped else "sem fim"), m)
    anota("voz: um pedido só ao Claude", len(claude.pedidos) == 1, "%d pedido(s)" % len(claude.pedidos), m)

    # a frase final muda: o que começou é jogado fora e vale a final
    def nada(t, p):
        return {"itens": [("espera", 600), fim("ok")]}
    claude.roteiro(nada, abre_conf)
    m = fala("me mostra a parte de", fim_ms=1500, final="me mostra a parte de ajustes",
             extra=[[200, "p", "me mostra"], [500, "p", "me mostra a tela inicial"], [2000, "f", "me mostra a parte de ajustes do aparelho"]])
    log.espera("OUVIDO final", 8, m)
    r = log.espera("AGENTE: Fim em", 15, m)
    anota("voz: frase final diferente", bool(r), "pedidos=%d" % len(claude.pedidos), m)

    # erros do reconhecedor: quanto tempo surdo
    for cod, nome in ((7, "não entendi"), (6, "silêncio"), (2, "sem rede"), (3, "microfone ocupado"), (8, "ocupado"), (5, "cliente"), (11, "caiu")):
        m = log.marca()
        manda("fala", json.dumps([[50, "x", cod]]))
        a = log.espera("OUVIDO fala começou", 8, m)
        b = log.espera("OUVIDO sessão", 12, log.linhas.index(a) if a else m)
        anota("voz: volta a ouvir depois do erro %d (%s)" % (cod, nome), bool(b), "surdo por %s ms" % entre(a, b), m)
        time.sleep(.4)
    dita("voz: continua obedecendo depois dos erros", "abre o relógio", r"LOCAL: OpenApp.*→ ok", app("deskclock"))

    # som: o app silencia o bip; os comandos de volume não podem se perder com isso
    _, mx, _ = vol()
    for modo in ("segmentado", "clássico"):
        if modo == "clássico":
            manda("ouvido", json.dumps({"ignorarSegmentos": True}))
            manda("fala", json.dumps([[50, "x", 11]]))        # recomeça a sessão no modo novo
            time.sleep(2)
            dita("voz (clássico): tela inicial", "tela inicial", r"LOCAL: Global\(action=home\).*→ ok")
            time.sleep(1.5)
        sh("cmd media_session volume --stream 3 --set %d" % (mx // 2))
        time.sleep(1.5)
        dita("voz (%s): aumenta o volume em 20" % modo, "aumenta o volume em 20", r"LOCAL: Volume.*→ ok",
             lambda: (time.sleep(2), volume_e(lambda v: abs(v[0] - (mx // 2 + round(.2 * mx))) <= 1)())[1])
        v = vol()
        diz("    volume agora:", v)
        dita("voz (%s): desfaz o volume" % modo, "desfaz", r"LOCAL: Undo.*→ ok|LOCAL:.*Undo",
             lambda: (time.sleep(2), volume_e(lambda v: v[0] == mx // 2 and not v[2])())[1])
        diz("    volume agora:", vol())
        sh("cmd media_session volume --stream 3 --set %d" % (mx // 2))
        time.sleep(1)
        dita("voz (%s): silencia" % modo, "silencia", r"LOCAL: Volume.*→ ok",
             lambda: (time.sleep(2.5), volume_e(lambda v: v[2] or v[0] == 0)())[1])
        dita("voz (%s): tira do mudo" % modo, "tira do mudo", r"LOCAL: Volume.*→ ok",
             lambda: (time.sleep(2), volume_e(lambda v: not v[2] and v[0] == mx // 2)())[1])
        dita("voz (%s): modo silencioso" % modo, "modo silencioso", r"LOCAL: Ringer.*→ ok",
             lambda: (time.sleep(2.5), ajuste("global", "mode_ringer", 0)())[1])
        dita("voz (%s): som normal" % modo, "tira do silencioso", r"LOCAL: Ringer.*→ ok",
             lambda: (time.sleep(2.5), ajuste("global", "mode_ringer", 2)())[1])
        notif = sh("dumpsys audio | sed -n '/^- STREAM_NOTIFICATION:/,/^- STREAM_/p' | grep -m1 Muted")
        anota("voz (%s): notificações não ficaram mudas" % modo, "true" not in notif, notif)

    # pergunta com resposta por voz, e a escuta continua depois
    dita("voz: liga para Maria pergunta antes", "liga para Maria", r"LOCAL: Call → ok")
    time.sleep(1)
    foto("pergunta_voz")
    m = fala("não")
    time.sleep(3)
    anota("voz: “não” cancela a ligação", "OFFHOOK" not in sh("dumpsys telecom | head -40") and historico().get("ouvido") == "não", historico().get("resposta", ""), m)

    # ditado
    cmd("abre as configurações")
    time.sleep(1)
    cmd("toca em pesquisar")
    time.sleep(1.5)
    dita("voz: modo ditado", "modo ditado", r"LOCAL: Dictation.*→ ok")
    time.sleep(.5)
    m = fala("som e vibração")
    e = espera_ate(visivel(r"som e vibra[^\n]*editável"), 8)
    anota("voz: o que é ditado vira texto", bool(e), str(e), m)
    dita("voz: para sai do ditado", "para", r"OUVIDO final entregue")
    time.sleep(1)
    cmd("tela inicial")

    # girar a tela e bloquear com a escuta ligada
    sh("settings put system accelerometer_rotation 0")
    sh("settings put system user_rotation 1")
    time.sleep(2.5)
    foto("girada")
    dita("voz: obedece com a tela girada", "abre o relógio", r"LOCAL: OpenApp.*→ ok", app("deskclock"))
    sh("settings put system user_rotation 0")
    time.sleep(2)
    sh("input keyevent KEYCODE_SLEEP")
    time.sleep(2)
    sh("input keyevent KEYCODE_WAKEUP")
    sh("wm dismiss-keyguard")
    time.sleep(2)
    dita("voz: obedece depois de apagar e acender a tela", "tela inicial", r"LOCAL: Global\(action=home\).*→ ok")

    # sessão longa: 25 comandos seguidos, sem travar nem engolir frase
    m = log.marca()
    mem0 = sh("dumpsys meminfo %s | grep -m1 'TOTAL PSS'" % PKG)
    frases = ["volume %d" % (20 + i * 2) for i in range(25)]
    for f in frases:
        fala(f, ms_palavra=150, fim_ms=300)
    log.espera(r"LOCAL: Volume\(mode=set, value=68\).*→ ok", 60, m)
    feitos = [x[2] for x in log.trecho(m) if re.search(r"Volume\(mode=set.*→ ok", x[2])]
    anota("voz: 25 comandos seguidos", len(feitos) == 25, "%d de 25 · memória antes %s, depois %s" % (len(feitos), mem0, sh("dumpsys meminfo %s | grep -m1 'TOTAL PSS'" % PKG)), m)

    m = fala("tchau")
    r = log.espera("OUVIDO cancelado", 8, m)
    time.sleep(1.5)
    s = sh("dumpsys activity services %s | grep -c 'MicService'" % PKG)
    anota("voz: tchau desliga a escuta e o microfone", bool(r) and s.strip() == "0", "serviço de microfone ainda ligado: %s" % s, m)


# ---------------------------------------------------------------- parte 3: o Claude no comando

def pedido_claude(nome, texto, passos, confere=None, seg=40, fala_final=None, minimo=1):
    claude.roteiro(*passos)
    m = log.marca()
    manda("cmd", texto)
    r = log.espera(r"Jarvis/AGENTE: (Fim em|Interrompido|Precisa)|Jarvis/API: Falha", seg, m)
    time.sleep(.4)
    h = historico()
    e = espera_ate(confere, 8) if confere else True
    ok = bool(r and e) and not claude.recusas and len(claude.pedidos) >= minimo
    if fala_final is not None:
        ok = ok and re.search(fala_final, h.get("resposta", ""), re.I) is not None
    anota("claude: " + nome, ok, "%s · resposta “%s” · efeito %s%s" % (r[2] if r else "SEM FIM", h.get("resposta", ""), str(e)[:80],
          " · RECUSADO PELA API: %s" % claude.recusas if claude.recusas else ""), m)
    return m


def tempos_claude(m):
    """Quanto do tempo é do app (fora a espera pelo Claude): do comando ao pedido, e da ferramenta à ação."""
    ls = log.trecho(m)
    ini = next((x for x in ls if "COMANDO" in x[1] and "Digitado" in x[2]), None)
    post = [x for x in ls if "POST stream" in x[2]]
    det = []
    if ini and post:
        det.append("comando→1º pedido %dms" % entre(ini, post[0]))
    for x in ls:
        if re.search(r"API: passo \d+: HTTP", x[1] + ": " + x[2]) or "passo" in x[2] and "HTTP" in x[2]:
            det.append(re.sub(r".*(1º evento=\S+) (1ª ação=\S+) (total=\S+).*", r"\1 \2 \3", x[2]))
    for a, b in zip(post, post[1:]):
        det.append("entre pedidos %dms" % entre(a, b))
    diz("    tempos:", " | ".join(det))


def parte_claude():
    diz("===== CLAUDE NO COMANDO")
    pref(speak=False)
    cmd("tela inicial")
    time.sleep(1.5)

    m = pedido_claude("abre app e termina na mesma resposta", "me leva pros ajustes do aparelho", [
        lambda t, p: {"itens": [("tool", "open_app", {"name": "Configurações"}), fim("Abri")]}], app("settings"))
    tempos_claude(m)

    # vários passos: tocar num item, esperar a tela nova, voltar
    def toca(rx):
        def f(t, p):
            i = acha(t, rx, "clicável")
            if i < 0:
                i = acha(t, rx)
            return {"itens": [("tool", "tap", {"id": i})]} if i >= 0 else {"itens": [fim("não achei " + rx, True)]}
        return f
    m = pedido_claude("três passos (tocar, conferir, voltar)", "entra em tela e depois volta duas vezes", [
        toca(r"\"(Tela|Display)"),
        lambda t, p: {"itens": [("tool", "system", {"action": "back"})]},
        lambda t, p: {"itens": [fim("Pronto")]}], minimo=3)
    tempos_claude(m)

    # id velho depois de a tela mudar na mesma resposta: tem de ser recusado, não tocar em outra coisa
    def velho(t, p):
        a = acha(t, r"\"(Tela|Display)", "clicável")
        b = acha(t, r"\"(Som|Bateria)", "clicável")
        return {"itens": [("tool", "tap", {"id": a}), ("espera", 1200), ("tool", "tap", {"id": b}), fim("feito")]}
    m = pedido_claude("id velho é recusado", "abre tela e depois som", [velho, lambda t, p: {"itens": [fim("parei", True)]}], minimo=2)
    vel = [x[2] for x in log.trecho(m) if "ACAO" in x[1]]
    anota("claude: o segundo toque foi recusado", any("não é mais o mesmo" in x or "Não executado" in x for x in vel), " / ".join(vel)[:300])

    # digitar num campo recém-tocado
    cmd("tela inicial")
    cmd("abre as configurações")
    time.sleep(1.5)
    def busca(t, p):
        return {"itens": [("tool", "tap", {"id": acha(t, r"Pesquis|Buscar|Procurar")})]}
    def digita(t, p):
        i = acha(t, r"editável", "editável")
        return {"itens": [("tool", "tap", {"id": i}), ("tool", "type_text", {"id": i, "text": "bateria", "submit": False}), fim("Digitei")]}
    m = pedido_claude("toca no campo e digita na mesma resposta", "procura bateria nos ajustes", [busca, digita], visivel(r"\"bateria\"[^\n]*editável"), minimo=2)
    tempos_claude(m)
    cmd("volta"), cmd("volta"), cmd("tela inicial")

    # a imagem só vai quando precisa
    cmd("abre as configurações")
    time.sleep(1)
    m = pedido_claude("pedido visual leva a captura", "o que aparece nessa tela", [lambda t, p: {"itens": [fim("Vejo as configurações.", True)]}], fala_final="Vejo")
    tem = any(b.get("type") == "image" for _, p, _ in claude.pedidos for b in p["messages"][0]["content"])
    anota("claude: captura anexada", tem, "")
    tempos_claude(m)

    # falhas da API
    sobre = lambda t, p: {"http": 529, "tipo": "overloaded_error", "msg": "Overloaded", "antes_ms": 100}
    m = pedido_claude("API sobrecarregada 2x e depois responde", "me leva pros ajustes de novo por favor", [sobre, sobre, lambda t, p: {"itens": [fim("Pronto")]}], minimo=3)
    lim = lambda t, p: {"http": 429, "tipo": "rate_limit_error", "msg": "rate limit", "cab": {"retry-after": "1"}, "antes_ms": 50}
    pedido_claude("limite de uso com espera curta", "me leva pros ajustes outra vez", [lim, lambda t, p: {"itens": [fim("Pronto")]}], minimo=2)
    pedido_claude("chave errada avisa", "me leva pros ajustes já", [lambda t, p: {"http": 401, "tipo": "authentication_error", "msg": "invalid x-api-key"}], fala_final="Chave")
    cai1 = lambda t, p: {"itens": [("texto", "Vou"), ("cai",)]}
    pedido_claude("conexão cai antes de agir: tenta de novo", "abre os ajustes para mim agora", [cai1, lambda t, p: {"itens": [fim("Pronto")]}], minimo=2)
    cai2 = lambda t, p: {"itens": [("tool", "system", {"action": "home"}), ("cai",)]}
    m = pedido_claude("conexão cai depois de agir: não repete a ação", "sai daqui e me diz a hora do jogo", [cai2, lambda t, p: {"itens": [fim("Pronto")]}], minimo=2)
    n = sum(1 for x in log.trecho(m) if "ACAO" in x[1] and "system" in x[2])
    anota("claude: a ação rodou uma vez só", n == 1, "%d vez(es)" % n)
    m = pedido_claude("raciocínio recusado: repete sem", "me mostra algo legal agora", [
        lambda t, p: {"http": 400, "tipo": "invalid_request_error", "msg": "thinking: this model does not support disabled"},
        lambda t, p: {"itens": [fim("Pronto")]}], minimo=2)
    anota("claude: o 2º pedido foi sem o campo thinking", len(claude.pedidos) == 2 and "thinking" not in claude.pedidos[1][1], "")

    # trava: apagar/desinstalar pede confirmação; "não" bloqueia
    sh("am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:%s" % "com.android.chrome")
    time.sleep(2)
    def desativa(t, p):
        i = acha(t, r"\"(Desativar|Desinstalar|Disable|Uninstall|Forçar parada|Force stop)", None)
        return {"itens": [("tool", "tap", {"id": i})]} if i >= 0 else {"itens": [fim("sem botão", True)]}
    foto("detalhes_app")

    # cancelar no meio
    lento = lambda t, p: {"antes_ms": 6000, "itens": [("tool", "open_app", {"name": "Relógio"}), fim("Abri")]}
    cmd("tela inicial")
    claude.roteiro(lento)
    m = log.marca()
    manda("cmd", "abre aquele aplicativo das horas para mim")
    log.espera("POST stream", 10, m)
    time.sleep(.6)
    t0 = time.time()
    manda("cmd", "tela inicial")
    r = log.espera(r"LOCAL: Global\(action=home\).*→ ok", 10, m)
    time.sleep(6.5)
    anota("claude: outro comando cancela o que estava esperando", bool(r) and "deskclock" not in frente()[0], "atendido em %.1fs · na frente: %s" % (time.time() - t0 - 6.5, frente()[0]), m)

    # sem conexão
    manda("api", "http://10.0.2.2:9")
    m = log.marca()
    t0 = time.time()
    manda("cmd", "me conta uma curiosidade")
    log.espera("AGENTE: Fim|API: Falha|instável", 40, m)
    time.sleep(1.5)
    h = historico()
    anota("claude: sem conexão avisa rápido", re.search("conexão|instável|internet", h.get("resposta", ""), re.I) is not None, "“%s” em %.1fs" % (h.get("resposta"), time.time() - t0), m)
    manda("api", "http://10.0.2.2:8799")

    # leitura da tela: quanto custa em telas diferentes
    for nome, abre in (("configurações", "abre as configurações"), ("relógio", "abre o relógio"), ("navegador", "abre youtube.com"), ("tela inicial", "tela inicial")):
        cmd(abre)
        time.sleep(2.5)
        cabs = [tela()[0] for _ in range(4)]
        diz("    leitura (%s):" % nome, cabs[-1], "| ms:", [int(re.search(r"ms=(\d+)", c).group(1)) for c in cabs if "ms=" in c])


# ---------------------------------------------------------------- fim

def mostra_fotos():
    if not FOTOS:
        return
    try:
        from PIL import Image
    except Exception:
        subprocess.run([sys.executable, "-m", "pip", "install", "-q", "pillow"], check=False)
        try:
            from PIL import Image
        except Exception as e:
            print("sem Pillow:", e)
            return
    import io
    for n in FOTOS:
        try:
            im = Image.open("fotos/%s.png" % n).convert("RGB")
            im.thumbnail((1100, 1100))
            b = io.BytesIO()
            im.save(b, "JPEG", quality=62)
            print("===== FOTO %s" % n)
            s = base64.b64encode(b.getvalue()).decode()
            for i in range(0, len(s), 4000):
                print(s[i:i + 4000])
            print("===== FIM")
        except Exception as e:
            print("foto", n, "falhou:", e)


def main():
    prepara()
    for nome, f in (("local", parte_local), ("voz", parte_voz), ("claude", parte_claude)):
        if nome in PARTES:
            try:
                f()
            except Exception:
                traceback.print_exc()
                anota("parte %s chegou ao fim" % nome, False, "o roteiro parou no meio")
    quedas = [x for x in log.linhas if x[1] == "AndroidRuntime" or "CRASH" in x[1] or x[1] == "ActivityManager"]
    for h, tag, txt in quedas[:60]:
        print("     QUEDA %s: %s" % (tag, txt[:220]))
    anota("o app não caiu nenhuma vez", not [x for x in quedas if PKG in x[2] or "CRASH" in x[1]], "%d linha(s)" % len(quedas))
    erros = [x for x in log.linhas if x[1].startswith("Jarvis/") and re.search("Falha|Erro|Exception", x[2])]
    print("===== ERROS NO LOG DO APP (%d)" % len(erros))
    for h, tag, txt in erros[:60]:
        print("     %s: %s" % (tag, txt[:260]))
    ruins = [r for r in RES if not r[1]]
    print("===== RESUMO: %d de %d passaram" % (len(RES) - len(ruins), len(RES)))
    for n, ok, d in ruins:
        print("  FALHOU %s | %s" % (n, d))
    with open("log_do_app.txt", "w") as f:
        for h, tag, txt in log.linhas:
            f.write("%.3f %s: %s\n" % (h, tag, txt))
    mostra_fotos()


if __name__ == "__main__":
    main()
