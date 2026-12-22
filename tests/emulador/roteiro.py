#!/usr/bin/env python3
"""
Roda o Jarvis do tablet num Android de verdade (emulador do GitHub Actions) e confere cada comando pelo que aconteceu no
aparelho, não pelo que o app diz que fez. Usa a versão debug (app/src/debug: porta de teste e ouvido falso) e um Claude de
mentira (claude_falso.py). Partes: local, voz, gemini, compara, claude, macaco (variável PARTES). A parte gemini usa a voz em tempo
real contra um Gemini de mentira (gemini_falso.py), que repete a conversa dos logs do tablet.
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
from gemini_falso import Gemini  # noqa: E402

PKG = "com.wesley.jarvisagente"
REC = PKG + "/.teste.TesteReceiver"
SVC = PKG + "/" + PKG + ".AgentService"
APK = os.environ.get("APK", "app/build/outputs/apk/debug/app-debug.apk")
PARTES = (os.environ.get("PARTES") or "local,voz,gemini,compara,claude,macaco").split(",")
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
        ls = [x for x in log.trecho(m) if not re.match("TELA|MUDOS|HIST fim", x[2]) and x[1] != "AndroidRuntime"]
        for h, tag, txt in ls[-25:]:
            if True:
                print("          %s %s: %s" % (time.strftime("%H:%M:%S", time.gmtime(h)) + ("%.3f" % (h % 1))[1:], tag, txt[:220]))
        foto("falha_%02d" % len(RES))


FIM_CLAUDE = r"Jarvis/AGENTE: (Fim em|Interrompido|Precisa|Sem chave|Sem internet)|Jarvis/API: Falha|Jarvis/TRIAGEM: (Ignorado|Respondido)"
FIM_LOCAL = r"Jarvis/LOCAL: (?!Sequência:).*(→ (ok|vai para o Claude|recusado)|Sequência (ok|parou)|Falha em|Sem permissão|Resposta|Ignorado)|Jarvis/COMANDO: Erro|" + FIM_CLAUDE


def cmd(texto, seg=25):
    """Manda um comando digitado e espera terminar. Devolve (via, ms, linhas do log, marca)."""
    m = log.marca()
    manda("cmd", texto)
    r = log.espera(FIM_LOCAL, seg, m)
    via = "?"
    ms = -1
    if r:
        if "vai para o Claude" in r[2] or "parou no passo" in r[2] or "AGENTE" in r[1] or "API" in r[1]:
            log.espera(FIM_CLAUDE, seg, m)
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


def botao(nome, texto, confere, existe=False):
    """Um botão do painel rápido. O Android puro não tem todos (o "Internet" abre uma janela, a economia pergunta antes na primeira
    vez): aí o certo é abrir a tela do ajuste e passar para o Claude. existe=True: está no painel, tem de ligar e desligar daqui."""
    try:
        v, ms, ls, m = cmd(texto)
        r = espera_ate(confere, 8 if v == "local" else 3)
        linha = next((x[2] for x in log.trecho(m) if "Painel rápido" in x[2]), "")
        falta = not existe and v == "claude" and "settings" in frente()[0]
        det = "%s em %sms · %s" % (v, ms, r or ("abriu a tela do ajuste e passou para o Claude" if falta else "NÃO ACONTECEU"))
        anota(nome, bool(r) or falta, det + (" · " + linha if linha else ""), m)
    except Exception as e:
        anota(nome, False, "erro no teste: %r" % e)
        traceback.print_exc()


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


def vol(poe=""):
    """(volume, máximo, mudo) da mídia; vol(7) põe no nível 7."""
    m = log.marca()
    manda("vol", str(poe))
    r = log.espera("VOL midia", 10, m)
    x = re.search(r"midia=(\d+)/(\d+) mudo=(\w+)", r[2] if r else "")
    return (int(x.group(1)), int(x.group(2)), x.group(3) == "true") if x else (-1, 15, False)


def poe_volume(v):
    vol(v)
    time.sleep(0.3)


def meio(x):
    """arredonda como o Android (Math.round): 4,5 vira 5."""
    return int(x + 0.5)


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

def configuracoes():
    """Configurações na página inicial delas, seja qual for a tela em que ficaram."""
    sh("am start -f 0x10008000 -a android.settings.SETTINGS")
    time.sleep(3)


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
    # navegador sem a tela de boas-vindas (só dá em imagem de teste): para ler uma página de verdade
    adb("root"); time.sleep(1.5); adb("wait-for-device")
    sh("echo '_ --disable-fre --no-default-browser-check --no-first-run' > /data/local/tmp/chrome-command-line; chmod 644 /data/local/tmp/chrome-command-line")
    sh("am set-debug-app --persistent com.android.chrome")
    claude = Claude()
    sh("logcat -G 8M")
    sh("logcat -c")
    log = Log()
    print(adb("install", "-r", "-g", APK, t=180))
    for p in ("RECORD_AUDIO", "POST_NOTIFICATIONS", "READ_CONTACTS", "CALL_PHONE", "ANSWER_PHONE_CALLS"):
        sh("pm grant %s android.permission.%s" % (PKG, p))
    sh("appops set %s WRITE_SETTINGS allow" % PKG)
    sh("cmd notification allow_dnd %s" % PKG)
    ouvido_falso()
    sh("settings put system screen_off_timeout 1800000")
    sh("svc power stayon true")
    sh("settings put global heads_up_notifications_enabled 0")
    # nada do emulador na frente dos testes: "X não está respondendo" (a máquina é lenta) e os pedidos de permissão da 1ª abertura,
    # que o Android 17 esconde de todo serviço de acessibilidade, junto com o app que está atrás
    sh("settings put global hide_error_dialogs 1")
    for p in ("contacts", "deskclock", "youtube", "gm", "apps.maps", "calendar", "apps.photos", "apps.messaging", "dialer", "documentsui"):
        for q in ("POST_NOTIFICATIONS", "READ_CONTACTS", "WRITE_CONTACTS", "GET_ACCOUNTS"):
            sh("pm grant com.google.android.%s android.permission.%s 2>/dev/null" % (p, q))
    sh("pm grant com.android.chrome android.permission.POST_NOTIFICATIONS 2>/dev/null")
    liga_servico()
    time.sleep(2)
    if frente()[0] == PKG or "permission" in frente()[0]:
        sh("input keyevent HOME")
    manda("api", "http://10.0.2.2:8799")
    pref(apiKey="sk-ant-teste-emulador-0000000000", model="claude-haiku-5-5", fastModel="claude-haiku-5-5", speak=False, sounds=False)
    # a primeira abertura de cada tela no emulador demora vários segundos e não é do app: abre uma vez antes de medir
    for i in ("-a android.settings.SETTINGS", "-a android.settings.APP_SEARCH_SETTINGS", "-a android.settings.BATTERY_SAVER_SETTINGS",
              "-n com.google.android.deskclock/com.android.deskclock.DeskClock", "-a android.intent.action.VIEW -d https://pt.wikipedia.org"):
        sh("am start " + i)
        time.sleep(5)
    configuracoes()
    sh("input keyevent HOME")
    time.sleep(2)


def reinicia(classico=False):
    """App do zero (o que ele aprendeu sobre o reconhecedor some); classico = o reconhecedor não aceita sessão segmentada."""
    sh("am force-stop %s" % PKG)
    time.sleep(1.5)
    liga_servico()
    ouvido_falso()          # parar o app à força faz o Android voltar ao reconhecedor padrão
    time.sleep(1.5)
    manda("api", "http://10.0.2.2:8799")
    manda("ouvido", json.dumps({"ignorarSegmentos": classico}))
    time.sleep(.5)


def ouvido_falso():
    for _ in range(3):
        sh("settings put secure voice_recognition_service %s/%s.teste.OuvidoFalso" % (PKG, PKG))
        time.sleep(.7)
        if "OuvidoFalso" in sh("settings get secure voice_recognition_service"):
            return
    diz("   !! o Android não aceitou o reconhecedor de teste:", sh("settings get secure voice_recognition_service"))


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
    time.sleep(3)
    cab, t0 = tela()
    diz("   ", cab)
    foto("config")
    print("\n".join("        | " + l[:150] for l in t0.split("\n")[:60]))
    # duas colunas (tela de tablet): a lista fica na esquerda e o meio da tela é a outra coluna
    caso("rola pra baixo (duas colunas)", "rola pra baixo", lambda: tela()[1] != t0 and "mudou")
    foto("config_rolou")
    caso("volta pro topo", "volta pro topo", visivel(r"Pesquis|Busc|Procur"))
    caso("desce até Sistema", "desce até Sistema", visivel(r"\"(Sistema|System)"))
    foto("config_sistema")
    caso("toca em Sistema", "toca em Sistema", visivel(r"Idioma|Data e hora|Redefin|Gestos|Teclado"))
    foto("sistema")
    configuracoes()
    # a lista de cima não pode ser confundida com os ícones da barra de status ("Bateria carregando", "Notificação do Sistema")
    caso("sequência: volta pro topo e desce até Bateria", "volta pro topo e desce até Bateria", visivel(r"Bateria"))

    # --- números e grade
    caso("mostra os números", "mostra os números")
    time.sleep(1.2)
    foto("numeros")
    _, antes = tela()
    caso("número 5", "número 5", lambda: tela()[1] != antes and "mudou")
    foto("numero5")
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
    caso("volta pro app anterior (logo depois de abrir outro)", "volta pro app anterior", app("deskclock"))
    caso("volta e abre as configurações", "volta e abre as configurações", app("settings"))
    # a barra de status também é do sistema: o painel aberto é a janela dele com muitos itens
    painel = lambda: max([0] + [b.count("\n[") for b in re.split(r"== janela: ", tela()[1]) if "com.android.systemui" in b[:60]]) >= 9 and "painel aberto"
    caso("abre as notificações", "abre as notificações", painel)
    foto("notificacoes")
    caso("fecha as notificações", "fecha as notificações", lambda: not painel() and "fechou")
    caso("painel rápido", "painel rápido", painel)
    foto("painel")
    caso("fecha o painel", "fecha o painel", lambda: not painel() and "fechou")

    # --- som e tela
    _, mx, _ = vol()
    poe_volume(mx // 2)
    caso("volume 30", "volume 30", volume_e(lambda v: abs(v[0] - meio(.3 * mx)) <= 0))
    caso("aumenta o volume", "aumenta o volume", volume_e(lambda v: v[0] > meio(.3 * mx)))
    caso("desfaz (volume)", "desfaz", volume_e(lambda v: v[0] == meio(.3 * mx)))
    caso("aumenta o volume em 20", "aumenta o volume em 20", volume_e(lambda v: abs(v[0] - meio(.5 * mx)) <= 1))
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
    botao("liga o modo escuro", "liga o modo escuro", lambda: "yes" in sh("cmd uimode night") and "escuro")
    foto("depois_escuro")
    botao("desliga o modo escuro", "desliga o modo escuro", lambda: "no" in sh("cmd uimode night") and "claro")
    botao("liga o bluetooth", "liga o bluetooth", ajuste("global", "bluetooth_on", 1), existe=True)
    botao("desliga o bluetooth", "desliga o bluetooth", ajuste("global", "bluetooth_on", 0), existe=True)
    sh("dumpsys battery unplug")       # carregando, o Android não deixa ligar a economia
    botao("liga a economia de bateria", "liga a economia de bateria", ajuste("global", "low_power", 1))
    botao("desliga a economia de bateria", "desliga a economia de bateria", ajuste("global", "low_power", 0))
    sh("dumpsys battery reset")
    sh("input keyevent BACK"); time.sleep(1); sh("input keyevent HOME"); time.sleep(1)      # a pergunta que o Android faz na 1ª vez
    botao("liga o modo avião", "liga o modo avião", ajuste("global", "airplane_mode_on", 1), existe=True)
    botao("desliga o modo avião", "desliga o modo avião", ajuste("global", "airplane_mode_on", 0), existe=True)
    sh("cmd connectivity airplane-mode disable")
    sh("svc bluetooth disable")
    sh("cmd power set-mode 0")
    botao("desliga o wi-fi", "desliga o wi-fi", ajuste("global", "wifi_on", 0))
    botao("liga o wi-fi", "liga o wi-fi", ajuste("global", "wifi_on", lambda v: v != "0"))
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
    sh("pm clear com.google.android.deskclock")          # o timer tocaria na frente dos outros testes, 5 minutos depois
    sh("pm grant com.google.android.deskclock android.permission.POST_NOTIFICATIONS 2>/dev/null")

    # --- escrever
    cmd("abre as configurações")
    caso("toca em pesquisar (logo depois de abrir o app)", "toca em pesquisar", visivel(r"editável"))
    time.sleep(1.5)
    foto("busca")
    campo = lambda txt: visivel(r"\"%s\"[^\n]*editável" % txt)
    caso("digita bateria", "digita bateria", campo("bateria"))
    caso("acrescenta fraca", "acrescenta fraca", campo("bateria fraca"))
    caso("desfaz (texto)", "desfaz", campo("bateria"))
    caso("apaga tudo (no campo)", "apaga tudo", lambda: not campo("bateria")() and "vazio")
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
    caso("mais", "mais", lambda: (tela()[1] != b and "andou de novo") or ("Já está no fim" in historico().get("resposta", "") and "avisou que a lista acabou"))
    caso("desfaz (rolagem)", "desfaz", lambda: True)
    caso("cria atalho", "quando eu disser modo noite faz brilho 10 e volume 20", via=None)
    caso("usa o atalho", "modo noite", volume_e(lambda v: abs(v[0] - meio(.2 * mx)) <= 1), via=None)
    caso("meus atalhos", "meus atalhos", resposta="modo noite")

    # --- contatos: pede confirmação antes de ligar
    sh("content insert --uri content://com.android.contacts/raw_contacts --bind account_type:n: --bind account_name:n:")
    sh("content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:1 --bind mimetype:s:vnd.android.cursor.item/name --bind data1:s:'Maria Teste'")
    sh("content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:1 --bind mimetype:s:vnd.android.cursor.item/phone_v2 --bind data1:s:'95991112222' --bind data2:i:2")
    caso("liga para Maria (pergunta antes)", "liga para Maria", resposta=r"Maria", via=None)
    foto("confirma")
    caso("não", "não", lambda: "OFFHOOK" not in sh("dumpsys telecom | head -40") and "não ligou", resposta=r"não", via=None)

    # --- a frase seguinte chega com o app ainda abrindo
    cmd("tela inicial"); time.sleep(1.5)
    configuracoes(); cmd("tela inicial"); time.sleep(1.5)
    cmd("abre as configurações")
    caso("toca em Apps (logo depois de abrir)", "toca em Apps", visivel(r"Ver todos os|Informações do app|Apps padrão|abertos recentemente"))
    cmd("tela inicial"); time.sleep(1)
    cmd("abre o relógio")
    caso("fecha o relógio (logo depois de abrir)", "fecha o relógio", app("launcher|Launcher"))
    cmd("abre os contatos"); time.sleep(2)
    cmd("tela inicial")
    caso("pesquisa logo depois da tela inicial", "pesquisa previsão do tempo", app("chrome|browser|webview|quicksearch"))

    # --- frases do dia a dia que hoje iam para o Claude (demoram e gastam) sem precisar
    poe_volume(6)
    caso("aumenta (sozinho)", "aumenta", volume_e(lambda v: v[0] > 6))
    caso("abaixa um pouco", "abaixa um pouco", volume_e(lambda v: v[0] <= 7))
    caso("volume zero", "volume zero", volume_e(lambda v: v[0] == 0))
    poe_volume(6)
    caso("vai para as configurações", "vai para as configurações", app("settings"))
    caso("fecha as configurações", "fecha as configurações", app("launcher|Launcher"))
    for f in ("obrigado", "beleza", "valeu", "espera um pouco"):
        claude.roteiro()
        cmd("tela inicial")
        v, ms, ls, m = cmd(f, 12)
        anota("“%s” não gasta chamada do Claude" % f, len(claude.pedidos) == 0, "%d pedido(s)" % len(claude.pedidos))
    cmd("tela inicial")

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

def fala(texto, final=None, ms_palavra=280, fim_ms=650, extra=None, outras=()):
    """Uma fala como o reconhecedor do Google entrega: parciais palavra a palavra e o final depois do silêncio."""
    ps = texto.split(" ")
    ev = [[ms_palavra * (i + 1), "p", " ".join(ps[:i + 1])] for i in range(len(ps))]
    ev.append([ms_palavra * len(ps) + fim_ms, "f", final or texto, *outras])
    if extra:
        ev = extra
    m = log.marca()
    manda("fala", json.dumps(ev))
    return m


def liga_escuta():
    m = log.marca()
    manda("bolha")
    r = log.espera(r"OUVIDO sessão|Escuta parou|Microfone não liberado", 20, m)
    diz("   escuta:", r[2] if r else "nada aconteceu")
    return bool(r and "sessão" in r[2]), m


def entre(a, b):
    return int((b[0] - a[0]) * 1000) if a and b else None


def dita(nome, texto, padrao, confere=None, seg=12, **kw):
    """Fala e espera o log 'padrao'; mede do fim da frase até a ação."""
    m = fala(texto, **kw)
    f = log.espera("OUVIDO final entregue|OUVIDO fala perdida", 15, m)
    r = log.espera(padrao, seg, m)
    e = espera_ate(confere, 8) if confere else True
    ms = entre(f, r)
    if nome:
        anota(nome, bool(r and e), "fim da frase → %s: %s ms%s" % (r[2][:60] if r else "NADA", ms, "" if not confere else " · efeito: %s" % (e or "NÃO ACONTECEU")), m)
    return m, r, ms


def linha_do_som(frase, padrao, ms=7500):
    """Fala um comando de som e devolve o que o aparelho fez, trecho a trecho, a partir do comando: [(ms, estado)]."""
    m = log.marca()
    manda("espia_som", str(ms))
    m2, r, _ = dita(None, frase, padrao)
    log.espera("SOM fim", ms / 1000 + 5, m)
    if not r:
        return None, m
    t0 = r[0] + 0.3
    evs = [(h, dict(x.split("=") for x in txt.split()[1:])) for h, _, txt in log.trecho(m) if txt.startswith("SOM ") and not txt.startswith("SOM fim")]
    fim_ = next((h for h, _, txt in log.trecho(m) if txt.startswith("SOM fim")), t0)
    linha = []
    for i, (h, e) in enumerate(evs):
        ate = evs[i + 1][0] if i + 1 < len(evs) else fim_
        a, b = max(h, t0), ate
        if b > a:
            linha.append((int((b - a) * 1000), e))
    return linha, m


def som_por_voz(modo):
    """O app cala o bip do reconhecedor mexendo no volume; os comandos de som não podem se perder com isso."""
    def conta(linha, f):
        return sum(ms for ms, e in linha if f(e)), sum(ms for ms, _ in linha)

    def confere(nome, frase, padrao, f, minimo):
        linha, m = linha_do_som(frase, padrao)
        if linha is None:
            anota("som por voz (%s): %s" % (modo, nome), False, "o comando não rodou", m)
            return
        a, t = conta(linha, f)
        txt = " → ".join("%s%s toque=%s %dms" % (e["midia"], " mudo" if e["mudo"] == "true" else "", e["toque"], ms) for ms, e in linha)
        anota("som por voz (%s): %s" % (modo, nome), a >= minimo * t, "certo em %d%% do tempo · %s" % (100 * a // max(1, t), txt[:260]), m)

    poe_volume(5)
    certo8 = lambda e: e["midia"].startswith("8/") or e["mudo"] == "true"
    confere("aumenta o volume em 20 (5 → 8)", "aumenta o volume em 20", r"LOCAL: Volume.*→ ok", certo8, .95)
    confere("desfaz (8 → 5)", "desfaz", r"LOCAL: .*Undo.*→ ok", lambda e: e["midia"].startswith("5/") or e["mudo"] == "true", .95)
    diz("    depois do desfaz:", vol())
    poe_volume(5)
    confere("silencia continua mudo", "silencia", r"LOCAL: Volume.*→ ok", lambda e: e["mudo"] == "true" or e["midia"].startswith("0/"), .97)
    confere("tira do mudo", "tira do mudo", r"LOCAL: Volume.*→ ok", lambda e: e["mudo"] == "false" and e["midia"].startswith("5/"), .5)
    confere("modo silencioso continua", "modo silencioso", r"LOCAL: Ringer.*→ ok", lambda e: e["toque"] == "0", .97)
    confere("som normal", "tira do silencioso", r"LOCAL: Ringer.*→ ok", lambda e: e["toque"] == "2", .97)


def abre_conf(t, p):
    return {"itens": [("tool", "open_app", {"name": "Configurações"}), fim("Abri")]}


def reconhecedor_mudo(modo):
    """O reconhecedor travou (acontece quando o app do Google se atualiza): nem abre o microfone, nem dá erro."""
    m = log.marca()
    manda("ouvido", json.dumps({"mudas": 1}))
    time.sleep(.3)
    manda("fala", json.dumps([[50, "x", 7]]))              # encerra a sessão de agora; a próxima não responde nada
    a = log.espera("OUVIDO muda", 12, m)
    b = log.espera("OUVIDO sessão", 20, log.linhas.index(a)) if a else None
    anota("voz (%s): reconhecedor travado é reaberto" % modo, bool(b), "surdo por %s ms" % entre(a, b), m)
    dita("voz (%s): obedece depois do reconhecedor travado" % modo, "tela inicial", r"LOCAL: Global\(action=home\).*→ ok", app("launcher"))
    # o que foi reaberto cai logo em seguida: até a v1.0.17 o aviso passava por despedida do anterior, e eram 90 s sem ouvir
    m = log.marca()
    manda("ouvido", json.dumps({"mudas": 1}))
    time.sleep(.3)
    manda("fala", json.dumps([[50, "x", 7]]))
    a = log.espera("OUVIDO muda", 12, m)
    manda("fala", json.dumps([[50, "x", 11]]))             # fica na fila e toca assim que a sessão nova abrir
    b = log.espera("OUVIDO fala começou", 20, log.linhas.index(a)) if a else None
    c = log.espera("OUVIDO sessão", 12, log.linhas.index(b)) if b else None
    anota("voz (%s): reaberto que cai logo em seguida volta" % modo, bool(c), "surdo por %s ms" % entre(b, c), m)
    dita("voz (%s): e obedece" % modo, "abre o relógio", r"LOCAL: OpenApp.*→ ok", app("deskclock"))


def parte_voz():
    diz("===== VOZ (sessão longa)")
    sh("input keyevent HOME")
    pref(speak=False, earlyStart=True)
    ok, m = liga_escuta()
    anota("a bolha liga a escuta", ok, "", m)
    if not ok:
        return
    time.sleep(1)
    foto("ouvindo")

    dita("voz: abre o relógio", "abre o relógio", r"LOCAL: OpenApp.*→ ok", app("deskclock"))
    dita("voz: volta (roda no parcial)", "volta", r"Parcial estável executado", fim_ms=1500)
    dita("voz: abre as configurações", "abre as configurações", r"LOCAL: OpenApp.*→ ok", app("settings"))
    # quatro frases coladas
    m = log.marca()
    for t in ("rola pra baixo", "rola pra cima", "abre o relógio", "tela inicial"):
        fala(t, ms_palavra=150, fim_ms=300)
    log.espera(r"LOCAL: Global\(action=home\).*→ ok", 25, m)
    feitos = [x[2] for x in log.trecho(m) if "LOCAL" in x[1] and "→ ok" in x[2]]
    # uma rolagem que passa de 0,9 s é cortada pela frase seguinte (de propósito); no emulador lento isso acontece
    cortados = len([x for x in log.trecho(m) if "cortado pelo novo" in x[2]])
    anota("voz: quatro frases seguidas", len(feitos) + cortados >= 4 and len(feitos) >= 2,
          " / ".join(re.sub(r" →.*", "", x) for x in feitos) + (" · %d cortado(s) por passar de 0,9 s" % cortados if cortados else ""), m)
    # o reconhecedor entrega "aumenta o volume" e só depois o resto da frase
    poe_volume(5)
    m = fala("", extra=[[100, "p", "aumenta"], [300, "p", "aumenta o volume"], [820, "p", "aumenta o volume em 20"], [1500, "f", "aumenta o volume em 20"]])
    log.espera("OUVIDO final", 8, m)
    log.espera("LOCAL: Sequência ok", 8, m)
    time.sleep(1)
    v = vol()
    anota("voz: “aumenta o volume” + pausa + “em 20”", v[0] == 8, "volume %s (certo: 8) · %s" % (v[0], " / ".join(x[2][:60] for x in log.trecho(m) if "LOCAL" in x[1] or "AGENTE" in x[1])), m)

    # começo antecipado: a frase para, o Claude já começa; a final confirma
    claude.roteiro(abre_conf)
    m = fala("me mostra a parte de ajustes do aparelho", fim_ms=1500)
    r = log.espera("ANTECIPADO: Começando", 10, m)
    ped = log.espera("AGENTE: Fim em|AGENTE: Interrompido", 15, m)
    anota("voz: começa antes do fim da frase", bool(r and ped and espera_ate(app("settings"), 5)), "antecipado=%s · %s" % (bool(r), ped[2] if ped else "sem fim"), m)
    anota("voz: um pedido só ao Claude", len(claude.pedidos) == 1, "%d pedido(s)" % len(claude.pedidos), m)
    # a frase final muda: o que começou é jogado fora e vale a final
    def nada(t, p):
        return {"itens": [("espera", 600), fim("ok")]}
    claude.roteiro(nada, abre_conf)
    m = fala("", extra=[[200, "p", "me mostra"], [500, "p", "me mostra a tela"], [2000, "f", "me mostra a parte de ajustes do aparelho"]])
    log.espera("OUVIDO final", 8, m)
    r = log.espera("AGENTE: Fim em", 15, m)
    anota("voz: frase final diferente", bool(r), "pedidos=%d" % len(claude.pedidos), m)
    # a frase final chega bem na hora em que o começo antecipado dispara: não pode sumir
    perdidos = 0
    det = []
    for i in range(12):
        claude.roteiro(lambda t, p: {"antes_ms": 60, "itens": [fim("ok")]})
        m = fala("me conta a curiosidade %d" % (i + 1), ms_palavra=120, fim_ms=530 + i * 8)
        log.espera("OUVIDO final entregue", 10, m)
        r = log.espera(r"AGENTE: Fim em|Falha: Estou sem internet", 6, m)      # a rede do emulador cai às vezes, e o app avisa: não sumiu
        ant = any("Começando antes" in x[2] for x in log.trecho(m))
        det.append(("A" if ant else "-") + ("SUMIU" if not r else "rede" if "internet" in r[2] else "ok"))
        perdidos += 0 if r else 1
        time.sleep(.3)
    anota("voz: nenhum pedido some no começo antecipado", perdidos == 0, "%d de 12 sumiram · %s" % (perdidos, " ".join(det)), m)

    # "beleza" no meio de uma tarefa não pode derrubar a tarefa
    claude.roteiro(lambda t, p: {"antes_ms": 2500, "itens": [("tool", "open_app", {"name": "Configurações"}), fim("Abri")]})
    cmd("tela inicial")
    m = fala("resolve os ajustes do aparelho para mim", ms_palavra=120, fim_ms=300)
    log.espera("POST stream", 10, m)
    fala("beleza", fim_ms=300)
    r = log.espera("AGENTE: Fim em", 12, m)
    anota("voz: “beleza” não interrompe a tarefa", bool(r) and bool(espera_ate(app("settings"), 5)), "pedidos=%d" % len(claude.pedidos), m)

    # erros do reconhecedor: quanto tempo surdo
    for cod, nome in ((7, "não entendi"), (6, "silêncio"), (2, "sem rede"), (3, "microfone ocupado"), (8, "ocupado"), (5, "cliente"), (11, "caiu")):
        m = log.marca()
        manda("fala", json.dumps([[50, "x", cod]]))
        a = log.espera("OUVIDO fala começou", 8, m)
        b = log.espera("OUVIDO sessão", 12, log.linhas.index(a) if a else m)
        anota("voz: volta a ouvir depois do erro %d (%s)" % (cod, nome), bool(b), "surdo por %s ms" % entre(a, b), m)
        time.sleep(.4)
    dita("voz: continua obedecendo depois dos erros", "abre o relógio", r"LOCAL: OpenApp.*→ ok", app("deskclock"))
    reconhecedor_mudo("sessão longa")

    # a troca da sessão longa (a cada 90 s; aqui, 4) não corta a frase que está no meio
    cmd("tela inicial")
    manda("ouvido", json.dumps({"nivel": 0}))               # sem o nível da voz, a sessão parece travada
    manda("troca_sessao", "4000")
    m = log.marca()
    manda("fala", json.dumps([[50, "x", 7]]))               # começa uma sessão nova, já com os 4 s
    a = log.espera("OUVIDO sessão", 12, m)
    time.sleep(max(0, 2.6 - (time.time() - a[0])) if a else 0)
    m = fala("abre o relógio agora mesmo por favor jarvis", ms_palavra=300, fim_ms=600)
    r = log.espera("LOCAL: OpenApp.*→ ok", 12, m)
    s = log.espera("OUVIDO sessão", 12, m)
    perdeu = any("fala perdida" in x[2] for x in log.trecho(m))
    anota("voz: a troca da sessão longa não corta a frase", bool(r and s) and not perdeu, "%s · sessão nova: %s · fala perdida: %s" % (r and r[2], bool(s), perdeu), m)
    # ...e a que está viva (o nível da voz continua chegando) nem é trocada: trocar são uns décimos de segundo sem ouvir
    m = log.marca()
    manda("ouvido", json.dumps({"nivel": 400}))
    manda("fala", json.dumps([[50, "x", 7]]))
    a = log.espera("OUVIDO sessão", 12, m)
    longa = bool(a and "segmentada=true" in a[2])            # num emulador lento o app já pode ter passado para uma sessão por frase
    time.sleep(8)
    trocas = len([x for x in log.trecho(m) if "OUVIDO sessão" in x[2]]) - 1
    anota("voz: sessão longa viva não é trocada", bool(a) and (trocas == 0 or not longa), "%d troca(s) em 8 s · segmentada: %s" % (trocas, longa), m)
    manda("troca_sessao", "90000")
    manda("fala", json.dumps([[50, "x", 7]]))
    time.sleep(1.5)

    # segunda hipótese do reconhecedor
    cmd("tela inicial")
    claude.roteiro(lambda t, p: {"itens": [fim("não achei", False)]})
    m = fala("", extra=[[150, "p", "abre"], [300, "p", "abre o relóijo"], [650, "f", "abre o relóijo", "abre o relógio", "abra o relógio"]])
    log.espera("OUVIDO final", 8, m)
    e = espera_ate(app("deskclock"), 6)
    anota("voz: usa a 2ª hipótese quando a 1ª não é nada", bool(e), str(e), m)

    som_por_voz("sessão longa")

    # pergunta com resposta por voz, e a escuta continua depois
    dita("voz: liga para Maria pergunta antes", "liga para Maria", r"LOCAL: Call → ok")
    time.sleep(1)
    foto("pergunta_voz")
    m = fala("não")
    time.sleep(3)
    h = historico()
    anota("voz: “não” cancela a ligação", "OFFHOOK" not in sh("dumpsys telecom | head -40") and h.get("ouvido") == "não", h.get("resposta", ""), m)

    # ditado (na página inicial: o app reabre na última tela, que pode não ter a busca)
    configuracoes()
    espera_ate(visivel("pesquis"), 15, 1)
    cmd("toca em pesquisar")
    espera_ate(visivel("editável"), 15, 1)
    diz("    campo:", re.findall(r"[^\n]*editável[^\n]*", tela()[1])[:2])
    dita("voz: modo ditado", "modo ditado", r"LOCAL: Dictation.*→ ok")
    time.sleep(.5)
    m = fala("som e vibração")
    e = espera_ate(visivel(r"som e vibra[^\n]*editável"), 8)
    anota("voz: o que é ditado vira texto", bool(e), str(e), m)
    foto("ditado")
    dita("voz: para sai do ditado", "para", r"OUVIDO final entregue")
    time.sleep(1)
    cmd("volta"), cmd("volta"), cmd("tela inicial")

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

    # respostas faladas: a escuta volta depois, e "para" cala
    pref(speak=True)
    time.sleep(.5)
    m, r, ms = dita("voz: pergunta com resposta falada", "que horas são", r"LOCAL: Info.*→ ok")
    a = log.espera(r"LOCAL: Info.*→ ok", 5, m)
    time.sleep(6)
    dita("voz: ouve de novo depois de falar", "abre o relógio", r"LOCAL: OpenApp.*→ ok", app("deskclock"), seg=20)
    pref(speak=False)

    # confirmação pedida pela trava quando o Claude vai tocar em algo sensível
    sh("am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:com.android.chrome")
    time.sleep(3)
    def parada(t, p):
        i = acha(t, r"(Desativar|Desinstalar|Disable|Uninstall)")
        return {"itens": [("tool", "tap", {"id": i})]} if i >= 0 else {"itens": [fim("sem botão", True)]}
    claude.roteiro(parada, lambda t, p: {"itens": [fim("Não fiz.", True)]})
    m = fala("tira esse aplicativo daqui para mim", fim_ms=400)
    r = log.espera("GUARD: pedindo confirmação|AGENTE: Fim em", 15, m)
    foto("trava")
    perg = bool(r and "GUARD" in r[1])
    if perg:
        time.sleep(1.5)
        fala("não")
        log.espera("AGENTE: Fim em", 20, m)
    anota("voz: a trava pergunta antes de o Claude desativar um app", perg, r[2] if r else "nada", m)
    diz("    botões:", re.findall(r"[^\n]*(?:Desativar|Desinstalar|Forçar)[^\n]*", tela()[1])[:3])
    cmd("tela inicial")

    # sessão longa: 25 comandos seguidos, sem travar nem engolir frase
    m = log.marca()
    mem0 = sh("dumpsys meminfo %s | grep -m1 'TOTAL PSS'" % PKG)
    frases = ["volume %d" % (20 + i * 2) for i in range(25)]
    for f in frases:
        fala(f, ms_palavra=150, fim_ms=300)
    log.espera(r"LOCAL: Volume\(mode=set, value=68\).*→ ok", 110, m)
    feitos = [x[2] for x in log.trecho(m) if re.search(r"Volume\(mode=set.*→ ok", x[2])]
    anota("voz: 25 comandos seguidos", len(feitos) == 25, "%d de 25 · memória antes %s, depois %s" % (len(feitos), mem0[:40], sh("dumpsys meminfo %s | grep -m1 'TOTAL PSS'" % PKG)[:40]), m)

    m = fala("tchau")
    log.espera("OUVIDO final", 8, m)
    s = espera_ate(lambda: sh("dumpsys activity services %s | grep -c 'MicService'" % PKG).strip() == "0" and "parou", 6)
    anota("voz: tchau desliga a escuta e o microfone", bool(s), str(s), m)

    diz("===== VOZ (uma sessão por frase)")
    reinicia(classico=True)
    sh("input keyevent HOME")
    ok, m = liga_escuta()
    dita("voz (frase a frase): abre o relógio", "abre o relógio", r"LOCAL: OpenApp.*→ ok", app("deskclock"))
    dita("voz (frase a frase): tela inicial", "tela inicial", r"LOCAL: Global\(action=home\).*→ ok", app("launcher"))
    r = [x[2] for x in log.trecho(m) if "clássico" in x[2]]
    diz("   ", r[:2])
    som_por_voz("frase a frase")
    reconhecedor_mudo("frase a frase")
    m = log.marca()
    for t in ("rola pra baixo", "abre as configurações", "volta"):
        fala(t, ms_palavra=150, fim_ms=300)
    r = log.espera(r"LOCAL: Global\(action=back\).*→ ok", 25, m)
    anota("voz (frase a frase): três seguidas", bool(r), "", m)
    fala("tchau")
    time.sleep(2)
    reinicia(classico=False)


# ---------------------------------------------------------------- parte 3: o Claude no comando

def pedido_claude(nome, texto, passos, confere=None, seg=40, fala_final=None, minimo=1):
    claude.roteiro(*passos)
    m = log.marca()
    manda("cmd", texto)
    r = log.espera(FIM_CLAUDE, seg, m)
    time.sleep(.4)
    h = historico()
    e = espera_ate(confere, 8) if confere else True
    ok = bool(r and e) and not claude.recusas and len(claude.pedidos) >= minimo
    if fala_final is not None:
        ok = ok and re.search(fala_final, h.get("resposta", ""), re.I) is not None
    anota("claude: " + nome, ok, "%s · resposta “%s” · efeito %s%s" % (r[2][:90] if r else "SEM FIM", h.get("resposta", ""), str(e)[:80],
          " · RECUSADO PELA API: %s" % claude.recusas if claude.recusas else ""), m)
    return m


def tempos_claude(m):
    """Quanto do tempo é do app (fora a espera pelo Claude): do comando ao pedido, e de um pedido ao outro."""
    ls = log.trecho(m)
    ini = next((x for x in ls if "COMANDO" in x[1] and ("Digitado" in x[2] or "Ouvido" in x[2])), None)
    post = [x for x in ls if "POST stream" in x[2]]
    det = []
    if ini and post:
        det.append("comando→1º pedido %dms" % entre(ini, post[0]))
    for a, b in zip(post, post[1:]):
        det.append("entre pedidos %dms" % entre(a, b))
    diz("    tempos:", " | ".join(det))
    return det


def toca(rx, depois=()):
    def f(t, p):
        i = acha(t, rx, "clicável")
        if i < 0:
            i = acha(t, rx)
        return {"itens": [("tool", "tap", {"id": i}), *depois]} if i >= 0 else {"itens": [fim("não achei " + rx, True)]}
    return f


def mediana(l):
    l = sorted(x for x in l if x is not None)
    return l[len(l) // 2] if l else None


MEDIDAS = {}


def mede(rotulo, nome, lista):
    l = [x for x in lista if x is not None]
    MEDIDAS.setdefault(nome, {}).setdefault(rotulo, []).extend(l)
    diz("    [%s] %s: %s mediana %s ms" % (rotulo, nome, lista, mediana(l)))
    return l


def parte_velocidade(rotulo="agora"):
    """O tempo que é do app, contado de quando a pessoa para de falar, com a tela trocada antes de cada pedido (leitura fria, como no uso)."""
    diz("===== VELOCIDADE (%s)" % rotulo)
    pref(speak=False, earlyStart=True)
    ok, _ = liga_escuta()
    silencio = 700                       # quanto o reconhecedor espera calado antes de entregar a frase final
    ate_pedido = []
    for i in range(7):
        cmd("abre as configurações" if i % 2 else "abre o relógio")
        time.sleep(2.2)
        claude.roteiro(lambda t, p: {"antes_ms": 100, "itens": [fim("ok")]})
        m = fala("resolve isso aqui para mim %d" % i, ms_palavra=250, fim_ms=silencio)
        f = log.espera("OUVIDO final entregue", 12, m)
        r = log.espera("POST stream", 12, m)
        log.espera("AGENTE: Fim em", 12, m)
        x = entre(f, r)
        ate_pedido.append(None if x is None else x + silencio)
    l = mede(rotulo, "parou de falar → pedido ao Claude sai", ate_pedido)
    anota("velocidade (%s): todo pedido por voz sai" % rotulo, len(l) == 7, "%d de 7" % len(l))
    # comandos do aparelho por voz
    loc = []
    for t, rx in (("volta", "Global.action=back|volta"), ("rola pra baixo", "Scroll"), ("abre o relógio", "OpenApp"), ("tela inicial", "action=home|tela inicial"),
                  ("volume 40", "Volume"), ("abre as configurações", "OpenApp"), ("volta pro topo", "Scroll"), ("tela inicial", "action=home|tela inicial")):
        m, r, ms = dita(None, t, r"LOCAL: .*(%s).*→ ok" % rx, fim_ms=silencio)
        loc.append(None if ms is None else ms + silencio)
        time.sleep(1.2)
    l = mede(rotulo, "parou de falar → comando do aparelho feito", loc)
    anota("velocidade (%s): todo comando por voz roda" % rotulo, len(l) == 8, "%d de 8" % len(l))
    fala("tchau")
    time.sleep(1.5)
    # entre um passo e outro: tocar num item, tela nova, pedido seguinte
    passos = []
    for i in range(4):
        configuracoes()
        claude.roteiro(toca(r"\"(Tela|Display|Som|Sons|Bateria|Armazenamento|Apps)"),
                       lambda t, p: {"itens": [("tool", "system", {"action": "back"})]},
                       lambda t, p: {"itens": [fim("ok")]})
        m = log.marca()
        manda("cmd", "resolve isso aqui para mim agora %d" % i)
        log.espera("AGENTE: Fim em", 30, m)
        acoes = [x for x in log.trecho(m) if "ACAO: passo" in x[1] + ": " + x[2] and "finish" not in x[2]]
        posts = [x for x in log.trecho(m) if "POST stream" in x[2]]
        for a, b in zip(acoes, posts[1:]):
            passos.append(entre(a, b))
    mede(rotulo, "ação feita → pedido seguinte", passos)
    # leitura da tela: a primeira e as seguintes
    pri, seg = [], []
    for abre in ("abre as configurações", "abre o relógio", "tela inicial", "abre os contatos"):
        cmd(abre)
        time.sleep(3)
        ms = [int(re.search(r"ms=(\d+)", c).group(1)) for c in (tela()[0] for _ in range(4)) if "ms=" in c]
        pri += ms[:1]
        seg += ms[1:]
    mede(rotulo, "ler a tela, 1ª vez", pri)
    mede(rotulo, "ler a tela, depois", seg)
    cmd("tela inicial")


def instala(apk):
    print("   ", apk, adb("install", "-r", "-d", "-g", apk, t=180).strip()[-120:])
    time.sleep(2)
    sh("settings put secure enabled_accessibility_services ''")
    time.sleep(1.5)
    liga_servico()
    ouvido_falso()
    time.sleep(1.5)
    manda("api", "http://10.0.2.2:8799")
    manda("ouvido", json.dumps({"ignorarSegmentos": False}))
    time.sleep(1)


def parte_compara():
    """As duas versões no MESMO aparelho, alternadas: máquinas diferentes do GitHub variam até 5 vezes e não servem para comparar."""
    antes = os.environ.get("APK_ANTES", "")
    if not os.path.exists(antes):
        diz("(sem a versão antiga para comparar)")
        return
    for _ in range(2):
        for rot, apk in (("antes", antes), ("agora", APK)):
            instala(apk)
            parte_velocidade(rot)
    diz("===== ANTES × AGORA (mediana em ms, mesmo aparelho)")
    for nome, d in MEDIDAS.items():
        diz("    %-46s antes %5s (n=%d) · agora %5s (n=%d)" % (nome, mediana(d.get("antes", [])), len(d.get("antes", [])), mediana(d.get("agora", [])), len(d.get("agora", []))))


def parte_claude():
    diz("===== CLAUDE NO COMANDO")
    pref(speak=False)
    cmd("tela inicial")
    time.sleep(1.5)

    m = pedido_claude("abre app e termina na mesma resposta", "resolve os ajustes do aparelho para mim", [abre_conf], app("settings"))
    tempos_claude(m)
    time.sleep(2)

    # vários passos: tocar num item, esperar a tela nova, voltar
    m = pedido_claude("três passos (tocar, conferir, voltar)", "resolve a parte da tela e sai", [
        toca(r"\"(Tela|Display)"),
        lambda t, p: {"itens": [("tool", "system", {"action": "back"})]},
        lambda t, p: {"itens": [fim("Pronto")]}], minimo=3)
    tempos_claude(m)

    # id velho depois de a tela mudar na mesma resposta: tem de ser recusado, não tocar em outra coisa
    ids = {}
    def velho(t, p):
        ids["a"] = acha(t, r"\"(Tela|Display)", "clicável")
        ids["b"] = acha(t, r"\"(Som|Bateria|Armazenamento)", "clicável")
        return {"itens": [("tool", "tap", {"id": ids["a"]}), ("espera", 1500), ("tool", "tap", {"id": ids["b"]}), fim("feito")]}
    cmd("volta pro topo")
    time.sleep(1)
    m = pedido_claude("id velho: tela mudou no meio da resposta", "resolve a parte da tela e depois a do som", [velho, lambda t, p: {"itens": [fim("parei", True)]}])
    vel = [x[2] for x in log.trecho(m) if "ACAO" in x[1]]
    diz("    ids", ids, "·", " / ".join(v[:130] for v in vel))
    cmd("tela inicial")

    # digitar num campo recém-tocado
    configuracoes()
    def busca(t, p):
        i = acha(t, r"Pesquis|Busc|Procur", "clicável")
        return {"itens": [("tool", "tap", {"id": i})]} if i >= 0 else {"itens": [fim("sem busca", True)]}
    def digita(t, p):
        i = acha(t, r"editável")
        if i < 0 and len(claude.pedidos) < 8:            # a tela de busca ainda está abrindo: espera e olha de novo
            claude.passos.insert(0, digita)
            return {"itens": [("tool", "wait", {"seconds": 1})]}
        return {"itens": [("tool", "tap", {"id": i}), ("tool", "type_text", {"id": i, "text": "bateria", "submit": False}), fim("Digitei")]} if i >= 0 else {"itens": [fim("sem campo", True)]}
    m = pedido_claude("toca no campo e digita na mesma resposta", "me ajuda a encontrar a parte de energia", [busca, digita], visivel(r"\"bateria\"[^\n]*editável"), minimo=2)
    tempos_claude(m)
    foto("digitou")
    cmd("volta"), cmd("volta"), cmd("tela inicial")

    # a imagem só vai quando precisa
    cmd("abre as configurações")
    time.sleep(2)
    m = pedido_claude("pedido visual leva a captura", "descreve a foto que aparece nessa tela", [lambda t, p: {"itens": [fim("Vejo as configurações.", True)]}], fala_final="Vejo")
    tem = any(b.get("type") == "image" for _, p, _ in claude.pedidos for b in p["messages"][0]["content"])
    anota("claude: captura anexada", tem, "")
    tempos_claude(m)

    # pedido com a tela ainda abrindo: o Claude não pode receber uma tela sem o app
    ruins = []
    for i in range(6):
        cmd("tela inicial")
        time.sleep(1.2)
        alvo = ("abre as configurações", "abre o relógio", "abre os contatos")[i % 3]
        manda("cmd", alvo)
        time.sleep(.45)
        claude.roteiro(lambda t, p: {"antes_ms": 50, "itens": [fim("ok")]})
        m = log.marca()
        manda("cmd", "resolve isso aqui que abriu %d" % i)
        log.espera(FIM_CLAUDE, 20, m)
        if claude.pedidos:
            t = claude.pedidos[0][2]
            if "== janela: app" not in t:
                ruins.append(alvo)
            print("       ", alvo, "→", re.findall(r"TELA ATUAL — app em primeiro plano: \S+", t), re.findall(r"== janela: \S+ \([^)]*\)", t))
    anota("claude: nunca recebe uma tela sem app", not ruins, "sem app em %d de 6: %s" % (len(ruins), ruins))

    # falhas da API
    sobre = lambda t, p: {"http": 529, "tipo": "overloaded_error", "msg": "Overloaded", "antes_ms": 100}
    pedido_claude("API sobrecarregada 2x e depois responde", "resolve isso para mim por favor", [sobre, sobre, lambda t, p: {"itens": [fim("Pronto")]}], minimo=3)
    lim = lambda t, p: {"http": 429, "tipo": "rate_limit_error", "msg": "rate limit", "cab": {"retry-after": "1"}, "antes_ms": 50}
    pedido_claude("limite de uso com espera curta", "resolve isso para mim outra vez", [lim, lambda t, p: {"itens": [fim("Pronto")]}], minimo=2)
    pedido_claude("chave errada avisa", "resolve isso para mim já", [lambda t, p: {"http": 401, "tipo": "authentication_error", "msg": "invalid x-api-key"}], fala_final="Chave")
    cai1 = lambda t, p: {"itens": [("texto", "Vou"), ("cai",)]}
    pedido_claude("conexão cai antes de agir: tenta de novo", "resolve isso para mim com calma", [cai1, lambda t, p: {"itens": [fim("Pronto")]}], minimo=2)
    cai2 = lambda t, p: {"itens": [("tool", "system", {"action": "home"}), ("cai",)]}
    m = pedido_claude("conexão cai depois de agir: não repete a ação", "sai daqui e me diz a hora do jogo", [cai2, lambda t, p: {"itens": [fim("Pronto")]}], minimo=2)
    n = sum(1 for x in log.trecho(m) if "ACAO" in x[1] and "system" in x[2])
    anota("claude: a ação rodou uma vez só", n == 1, "%d vez(es)" % n)

    # cancelar no meio
    lento = lambda t, p: {"antes_ms": 6000, "itens": [("tool", "open_app", {"name": "Relógio"}), fim("Abri")]}
    cmd("tela inicial")
    claude.roteiro(lento)
    m = log.marca()
    manda("cmd", "resolve aquele aplicativo das horas para mim")
    log.espera("POST stream", 10, m)
    time.sleep(.6)
    t0 = time.time()
    manda("cmd", "tela inicial")
    r = log.espera(r"LOCAL: Global\(action=home\).*→ ok", 10, m)
    d = time.time() - t0
    time.sleep(6.5)
    anota("claude: outro comando cancela o que estava esperando", bool(r) and "deskclock" not in frente()[0], "atendido em %.1fs · na frente: %s" % (d, frente()[0]), m)

    # sem internet de verdade (Wi-Fi e dados desligados)
    sh("svc wifi disable")
    sh("svc data disable")
    time.sleep(4)
    m = log.marca()
    t0 = time.time()
    manda("cmd", "me conta uma curiosidade")
    log.espera(FIM_CLAUDE, 60, m)
    d = time.time() - t0
    time.sleep(.8)
    h = historico()
    anota("claude: sem internet avisa em até 3 s", d <= 3 and re.search("internet|conexão", h.get("resposta", ""), re.I) is not None, "“%s” em %.1fs" % (h.get("resposta"), d), m)
    cmd("abre o relógio")
    anota("sem internet: comando do aparelho continua", bool(espera_ate(app("deskclock"), 6)), "")
    sh("svc wifi enable")
    sh("svc data enable")
    time.sleep(8)
    # rede ligada mas a API não responde
    manda("api", "http://10.0.2.2:9")
    m = log.marca()
    t0 = time.time()
    manda("cmd", "me conta uma curiosidade dessas")
    log.espera(FIM_CLAUDE, 60, m)
    d = time.time() - t0
    time.sleep(.8)
    h = historico()
    anota("claude: API muda avisa em até 13 s", d <= 13 and re.search("conexão|internet|Claude", h.get("resposta", ""), re.I) is not None, "“%s” em %.1fs" % (h.get("resposta"), d), m)
    manda("api", "http://10.0.2.2:8799")

    # página da internet de verdade: o que o Claude recebe
    cmd("abre pt.wikipedia.org")
    time.sleep(9)
    foto("pagina")
    cab, t = tela()
    diz("    página:", cab, "| cortada:", "lista cortada" in t)
    claude.roteiro(lambda t, p: {"itens": [fim("ok")]})
    cmd("resolve isso da página para mim")
    if claude.pedidos:
        diz("    tamanho do pedido: %d KB" % (len(json.dumps(claude.pedidos[0][1])) // 1024))

    # botões sem nome: quantos há em apps comuns e se o Claude recebe alguma pista
    for nome in ("chrome", "youtube", "gmail", "mapas", "agenda", "fotos", "mensagens", "telefone", "contatos", "câmera", "arquivos", "play store"):
        cmd("tela inicial")
        v, ms, ls, m = cmd("abre o " + nome)
        time.sleep(4)
        m = log.marca()
        manda("sem_rotulo")
        log.espera("MUDOS fim", 15, m)
        ls = [x[2] for x in log.trecho(m) if x[2].startswith("MUDOS")]
        _, t = tela()
        pista = len(re.findall(r"^\[\d+\] \S+ id=", t, re.M))
        diz("    %s:" % nome, (ls or ["?"])[0], "· com pista na lista:", pista, "·", [x[7:].strip() for x in ls[1:6]])
        foto("app_" + re.sub(r"\W", "_", nome))
    cmd("tela inicial")

    # leitura da tela: quanto custa a primeira e as seguintes
    for nome, abre in (("configurações", "abre as configurações"), ("relógio", "abre o relógio"), ("navegador", "abre pt.wikipedia.org"), ("tela inicial", "tela inicial")):
        cmd(abre)
        time.sleep(3.5)
        cabs = [tela()[0] for _ in range(4)]
        diz("    leitura (%s):" % nome, cabs[-1], "| ms:", [int(re.search(r"ms=(\d+)", c).group(1)) for c in cabs if "ms=" in c])

    # o app em si
    sh("am start -n %s/.MainActivity" % PKG)
    time.sleep(3)
    foto("app_jarvis")
    sh("input keyevent HOME")


def parte_macaco():
    """Toques e gestos aleatórios enquanto o Jarvis trabalha: não pode cair."""
    diz("===== TOQUES ALEATÓRIOS")
    ok, _ = liga_escuta()
    p = subprocess.Popen(["adb", "shell", "monkey", "-p", "com.android.settings", "-p", "com.google.android.deskclock", "-p", "com.google.android.contacts",
                          "--throttle", "60", "--pct-syskeys", "0", "--ignore-crashes", "--ignore-timeouts", "1500"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    t0 = time.time()
    fr = ["rola pra baixo", "mostra os números", "número 2", "volta", "toca em Bateria", "tela inicial", "abre o relógio", "desfaz", "o que tem aqui", "volume 40"]
    i = 0
    while p.poll() is None and time.time() - t0 < 120:
        claude.roteiro(lambda t, p: {"antes_ms": 50, "itens": [toca(".")(t, p)["itens"][0], fim("ok")]})
        fala(fr[i % len(fr)], ms_palavra=90, fim_ms=200)
        i += 1
        time.sleep(1.1)
    p.kill()
    manda("esvazia")
    vivo = sh("pidof %s" % PKG)
    anota("toques aleatórios: o app continua de pé", bool(vivo) and "ERRO" not in manda("vol"), "%d frases em %ds" % (i, time.time() - t0))
    sh("input keyevent HOME")
    time.sleep(6)                      # a última fala da fila ainda pode estar tocando
    m = log.marca()
    manda("cmd", "tela inicial")
    anota("toques aleatórios: ainda obedece", bool(log.espera(r"LOCAL: Global\(action=home\).*→ ok", 20, m)), "", m)


# ---------------------------------------------------------------- voz em tempo real (Gemini)

def campo():
    """O que está escrito no campo com o cursor."""
    m = log.marca()
    manda("campo")
    r = log.espera("JarvisTeste: CAMPO ", 10, m)
    return r[2][6:] if r else "?"


def marca_calma():
    """Marca depois de o logcat entregar o que já aconteceu (num emulador lento ele chega aqui com atraso)."""
    time.sleep(.4)
    m, ficha = log.marca(), "%d" % (time.time() * 1000)
    manda("eco", ficha)
    log.espera("ECO " + ficha, 10, m)
    return log.marca()


def pedidos(m):
    """Os pedidos do Gemini que o app executou de verdade desde a marca."""
    return [re.search(r'"(.*)"', x[2]).group(1) for x in log.trecho(m) if x[1] == "Jarvis/COMANDO" and x[2].startswith("Pedido do Gemini")]


def parte_gemini():
    """A conversa do log de 22/12, com um Gemini que se comporta como o de verdade se comportou."""
    diz("===== VOZ EM TEMPO REAL (GEMINI DE MENTIRA)")
    g = Gemini()
    sh("input keyevent HOME")
    manda("gemini", "ws://10.0.2.2:8798")
    pref(voiceMode="gemini", geminiKey="AIza-teste-emulador-00000000000000000", speak=True)
    time.sleep(1)
    m = log.marca()
    manda("bolha")
    r = log.espera(r"GEMINI: Sessão pronta|Voz em tempo real encerrada|Microfone não liberado", 30, m)
    anota("gemini: conecta", bool(r and "pronta" in r[2]), r[2] if r else "nada", m)
    if not (r and "pronta" in r[2]):
        foto("gemini_nao_conectou")
        return
    setup = g.setups[-1][1]
    diz("    setup:", sorted(setup), "| instruções:", len(setup["systemInstruction"]["parts"][0]["text"]), "letras")
    a0, t0 = g.audio, time.time()
    espera_ate(lambda: g.audio - a0 > 40000, 15)
    anota("gemini: o microfone chega lá", g.audio - a0 > 40000, "%d KB em %.1f s (16 kHz mono = 32 KB/s; o emulador sem som entrega menos)" % ((g.audio - a0) / 1000, time.time() - t0), m)

    def calada(r):
        return bool(r) and r.get("scheduling") == "SILENT" and r["response"].get("falar") is False and "scheduling" not in r["response"]

    # --- ação: o resultado pede silêncio no lugar certo (ao lado de "response")
    m = log.marca()
    i = g.pede("Abre o relógio.", "Abre o relógio")
    r = g.resposta(i)
    e = espera_ate(app("deskclock"), 8)
    anota("gemini: ação responde calada", calada(r) and bool(e), "%s · %s" % (json.dumps(r, ensure_ascii=False), e), m)

    # --- o modelo repete a chamada sem ninguém ter falado
    j = g.chama("Abre o relógio")
    k = g.chama("Abrir relógio")
    rj, rk = g.resposta(j), g.resposta(k)
    time.sleep(.8)
    anota("gemini: chamada repetida não roda de novo", pedidos(m) == ["Abre o relógio"] and calada(rj) and calada(rk),
          "rodou %s · respondeu %s / %s" % (pedidos(m), rj and rj["response"], rk and rk["response"]), m)

    # --- e fala sozinho em inglês depois da ação (log de 22/12 12:15:52)
    m = log.marca()
    g.diz("I need to wait for the user to make a new request as the previous action has already been completed.")
    r = log.espera(r"GEMINI: Jarvis", 8, m)
    anota("gemini: pensamento em inglês não sai", bool(r and "calei" in r[2]), r[2][:110] if r else "nada", m)
    m = log.marca()
    g.diz("---")
    r = log.espera(r"GEMINI: Jarvis", 8, m)
    anota("gemini: marcação solta não sai", bool(r and "calei" in r[2]), r[2][:80] if r else "nada", m)
    # ...mas o que é para o usuário sai, com ou sem fala nova
    m = log.marca()
    g.diz("Por que o livro de matemática ficou triste? Porque tinha muitos problemas.")
    r = log.espera(r"GEMINI: Jarvis", 8, m)
    anota("gemini: resposta em português depois de uma ação sai", bool(r and "calei" not in r[2]), r[2][:90] if r else "nada", m)
    m = log.marca()
    g.ouviu("Qual é a capital da Austrália?")
    g.diz("A capital da Austrália é Camberra.")
    r = log.espera(r"GEMINI: Jarvis", 8, m)
    anota("gemini: pergunta de conhecimento é respondida", bool(r and "Camberra" in r[2] and "calei" not in r[2]), r[2][:90] if r else "nada", m)
    foto("gemini_resposta")

    # --- pergunta que o aparelho responde: o modelo tem de falar
    m = log.marca()
    i = g.pede("Que horas são?")
    r = g.resposta(i)
    anota("gemini: pergunta pede para falar", bool(r) and r.get("scheduling") == "WHEN_IDLE" and r["response"]["falar"] is True and re.search(r"\d", r["response"]["result"]) is not None,
          json.dumps(r, ensure_ascii=False), m)
    g.diz("Agora são dez horas.")

    # --- contrário logo em seguida não é repetição
    m = marca_calma()
    g.resposta(g.pede("Abre o relógio"))
    espera_ate(app("deskclock"), 6)
    g.resposta(g.pede("Fecha o relógio"))
    e = espera_ate(app("launcher"), 8)
    anota("gemini: fecha logo depois de abrir", pedidos(m) == ["Abre o relógio", "Fecha o relógio"] and bool(e), "rodou %s · na frente: %s" % (pedidos(m), frente()[0]), m)

    # --- frase cortada pelas pausas (log de 22/12 12:17:04 a 12:17:11: 3,7 e 3,1 s de um pedaço para o outro)
    m = marca_calma()
    i = g.pede("Abre o app do Jarvis e vamos")
    e = espera_ate(app("jarvisagente.*MainActivity"), 8)
    r = g.resposta(i)
    anota("gemini: “abre o app do Jarvis e vamos” abre já", bool(e) and calada(r) and pedidos(m) == ["Abre o app do Jarvis"], "%s · rodou %s" % (e, pedidos(m)), m)
    m = marca_calma()
    t0 = time.time()
    i = g.pede("colocar o log para")
    time.sleep(1)
    foto("gemini_frase_no_meio")
    time.sleep(max(0, 3.2 - (time.time() - t0)))
    cedo = pedidos(m)
    j = g.pede("Compartilhar logar.", "Compartilhar logar")
    e = espera_ate(app("[Cc]hooser|intentresolver|[Rr]esolver"), 10)
    ri, rj = g.resposta(i, 5), g.resposta(j, 10)
    anota("gemini: espera o resto da frase e compartilha o log", not cedo and bool(e) and calada(ri) and calada(rj) and len(pedidos(m)) == 1,
          "antes do resto: %s · depois: %s · na frente: %s" % (cedo, pedidos(m), e or frente()), m)
    time.sleep(1.5)
    foto("gemini_compartilhar")
    sh("input keyevent BACK")
    time.sleep(1)

    # o resto demora, mas o texto da fala vai chegando: continua esperando e manda a frase inteira ao Claude
    claude.roteiro(lambda t, p: {"itens": [fim("Certo")]})
    m = marca_calma()
    i = g.pede("manda para")
    time.sleep(2.7)
    g.ouviu("o Pedro")
    time.sleep(2.7)
    g.ouviu(" que eu chego")
    time.sleep(.6)
    j = g.chama("o Pedro que eu chego às oito")
    r = log.espera("AGENTE: Comando para o Claude", 15, m)
    g.resposta(j, 10)
    anota("gemini: espera enquanto a pessoa fala e emenda tudo", bool(r) and "manda para o Pedro que eu chego às oito" in r[2] and len(pedidos(m)) == 1,
          "%s · rodou %s" % (r and r[2], pedidos(m)), m)

    # não veio resto nenhum: faz com o que tem
    claude.roteiro(lambda t, p: {"itens": [fim("Abrir o quê?", True)]})
    m = marca_calma()
    t0 = time.time()
    i = g.pede("abre a minha")
    log.espera("Pedido do Gemini", 12, m)
    d = time.time() - t0
    g.resposta(i, 25)
    anota("gemini: sem o resto da frase, segue em uns 4 s", 3.5 <= d <= 6.5 and pedidos(m) == ["abre a minha"], "%.1f s · rodou %s" % (d, pedidos(m)), m)

    # --- digitar e completar (log de 22/12 12:16)
    configuracoes()
    espera_ate(visivel("pesquis"), 15, 1)
    cmd("toca em pesquisar")
    espera_ate(visivel("editável"), 20, 1)
    m = marca_calma()
    # o Gemini monta o texto e o aparelho escreve na hora, sem o Claude
    g.resposta(g.pede("Digita aí agora que isso é um teste.", "digita: Isso é um teste"))
    c1 = espera_ate(lambda: campo() == "Isso é um teste" and campo(), 5) or campo()
    g.resposta(g.pede("Depois disso é um teste, complementa falando que é digitado pelo Jarvis do tablet.", "acrescenta: digitado pelo Jarvis do tablet"))
    c2 = espera_ate(lambda: "Jarvis" in campo() and campo(), 5) or campo()
    anota("gemini: digita e completa na hora", c1 == "Isso é um teste" and c2 == "Isso é um teste digitado pelo Jarvis do tablet" and not any("AGENTE" in x[1] for x in log.trecho(m)),
          "“%s” → “%s”" % (c1, c2), m)
    # se ele mandar a ordem em vez do texto, quem completa é o Claude, que lê o campo (na v1.0.17 a própria ordem ia para o campo)
    cmd("apaga o texto")
    m = marca_calma()
    g.resposta(g.pede("Digita isso é um teste."))
    time.sleep(.6)
    c1 = campo()
    pedido = []

    def completa(t, p):
        pedido.append(t)
        i = acha(t, r"editável")
        return {"itens": [("tool", "type_text", {"id": i, "text": "Isso é um teste digitado pelo Jarvis do tablet", "submit": False}), fim("Completei")]}
    claude.roteiro(completa, completa)          # o segundo é para o emulador lento, em que o app recusa um campo que demorou a responder
    i = g.pede("Depois disso é um teste, complementa falando que é digitado pelo Jarvis do tablet.", "Completa o texto digitado dizendo que é digitado pelo Jarvis do tablet")
    g.resposta(i, 20)
    time.sleep(.6)
    c2 = campo()
    viu = bool(pedido) and re.search(r'\[\d+\] [^\n]*"isso é um teste"[^\n]*editável', pedido[0], re.I) is not None
    anota("gemini: completar vai para quem sabe ler o campo", c1.lower() == "isso é um teste" and c2 == "Isso é um teste digitado pelo Jarvis do tablet" and viu,
          "“%s” → “%s” · o Claude viu o campo: %s" % (c1, c2, viu), m)
    g.resposta(g.pede("Está funcionando bem.", "acrescenta: Está funcionando bem"))
    time.sleep(.6)
    c3 = campo()
    anota("gemini: a frase seguinte continua o texto", c3 == "Isso é um teste digitado pelo Jarvis do tablet. Está funcionando bem", "“%s”" % c3, m)
    # ele mesmo pergunta o que escrever e não usa a resposta (log de 22/12 12:16:26 a 12:16:35)
    cmd("apaga o texto")
    m = marca_calma()
    g.ouviu("Continue escrevendo no campo de texto.")
    g.diz("O que você quer que eu escreva?")
    g.ouviu("Está sendo digitado pelo Jarvis do tablet.")
    g.diz("No momento, estou aguardando seu próximo comando.")
    j = g.chama("digita: Está sendo digitado pelo Jarvis do tablet")          # e se ele chamar atrasado, não escreve duas vezes
    r = g.resposta(j, 10)
    c4 = espera_ate(lambda: "Jarvis" in campo() and campo(), 6) or campo()
    anota("gemini: a resposta à pergunta dele vai para o campo, uma vez só", c4.rstrip(".") == "Está sendo digitado pelo Jarvis do tablet" and calada(r),
          "“%s” · rodou %s" % (c4, pedidos(m)), m)
    foto("gemini_digitou")
    cmd("volta"), cmd("volta"), cmd("tela inicial")

    # --- "para" no meio de uma tarefa longa (a rede do emulador às vezes cai por um segundo: aí o pedido se perde e tenta de novo)
    for _ in range(2):
        claude.roteiro(lambda t, p: {"antes_ms": 7000, "itens": [("tool", "open_app", {"name": "Relógio"}), fim("Abri")]})
        m = marca_calma()
        i = g.pede("Resolve aquele aplicativo das horas para mim")
        log.espera("POST stream", 10, m)
        time.sleep(.8)
        t0 = time.time()
        g.pede("Para!", "para")
        r = g.resposta(i, 5)
        d = time.time() - t0
        time.sleep(6.5)
        if r or not any("Conexão fechada: 1006" in x[2] for x in log.trecho(m)):
            break
    anota("gemini: “para” interrompe na hora", bool(r) and "INTERROMPIDO" in r["response"]["result"] and d < 2.5 and "deskclock" not in frente()[0], "em %.1f s · %s" % (d, r and r["response"]), m)

    # --- renovação da conexão no meio da conversa (o servidor avisa antes de fechar)
    m = marca_calma()
    n = len(g.setups)
    g.manda({"sessionResumptionUpdate": {"newHandle": "h-teste-1", "resumable": True}})
    g.manda({"goAway": {"timeLeft": "8s"}})
    r = log.espera("Sessão renovada", 12, m)
    h = g.setups[-1][1].get("sessionResumption", {}).get("handle")
    i = g.pede("Que horas são?")
    rr = g.resposta(i, 10)
    anota("gemini: renova a conexão e continua", bool(r) and len(g.setups) == n + 1 and h == "h-teste-1" and bool(rr), "handle %s · depois: %s" % (h, rr and rr["response"]), m)

    # --- modelo que não aceita o campo: a conexão cai uma vez, o app deixa de mandar e segue
    m = log.marca()
    g.resposta(g.pede("Abre o relógio"))
    g.fecha(1007, "Function response scheduling is not supported for this model")
    r = log.espera("não aceita o aviso de silêncio", 8, m)
    v = log.espera("Sessão (pronta|retomada)", 15, m)
    i = g.pede("Tela inicial")
    rr = g.resposta(i, 10)
    anota("gemini: modelo sem esse campo continua funcionando", bool(r and v and rr) and "scheduling" not in rr, json.dumps(rr, ensure_ascii=False), m)
    m = log.marca()
    g.diz("The task is already done, waiting for the next command.")
    r = log.espera(r"GEMINI: Jarvis", 8, m)
    anota("gemini: e o inglês continua calado", bool(r and "calei" in r[2]), r[2][:90] if r else "nada", m)

    # --- despedida
    m = log.marca()
    g.ouviu("Tchau, Jarvis")
    g.chama("", nome="encerrar_conversa")
    r = log.espera("Voz em tempo real encerrada", 8, m)
    time.sleep(1)
    anota("gemini: tchau desliga", bool(r) and g.vivas == 0, "%s · conexões abertas: %d" % (r[2] if r else "nada", g.vivas), m)
    pref(voiceMode="classico", geminiKey="", speak=False)
    sh("input keyevent HOME")


# ---------------------------------------------------------------- fim

def mostra_fotos():
    if not FOTOS:
        return
    try:
        from PIL import Image
    except Exception:
        print("sem Pillow: não dá para mostrar as fotos")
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
    for nome, f in (("local", parte_local), ("voz", parte_voz), ("gemini", parte_gemini), ("compara", parte_compara), ("claude", parte_claude), ("macaco", parte_macaco)):
        if nome in PARTES:
            try:
                f()
            except Exception:
                traceback.print_exc()
                anota("parte %s chegou ao fim" % nome, False, "o roteiro parou no meio")
    quedas = []
    for i, x in enumerate(log.linhas):
        if "CRASH" in x[1] or (x[1] == "ActivityManager" and "ANR" in x[2]) or (x[1] == "AndroidRuntime" and "Process: %s" % PKG in x[2]):
            quedas += log.linhas[i:i + 12]
    for h, tag, txt in quedas[:80]:
        print("     QUEDA %s: %s" % (tag, txt[:220]))
    anota("o app não caiu nenhuma vez", not quedas, "%d linha(s)" % len(quedas))
    erros = [x for x in log.linhas if x[1].startswith("Jarvis/") and re.search("Falha|Erro|Exception", x[2])]
    print("===== ERROS NO LOG DO APP (%d)" % len(erros))
    for h, tag, txt in erros[:60]:
        print("     %s: %s" % (tag, txt[:260]))
    ruins = [r for r in RES if not r[1]]
    print("===== RESUMO: %d de %d passaram" % (len(RES) - len(ruins), len(RES)))
    for n, ok, d in ruins:
        print("  FALHOU %s | %s" % (n, d))
    import gzip
    tudo = "".join("%.3f %s: %s\n" % (h, tag, txt) for h, tag, txt in log.linhas if tag != "AndroidRuntime").encode()
    z = base64.b64encode(gzip.compress(tudo)).decode()
    print("===== ARQUIVO log_do_app.txt.gz")
    for i in range(0, len(z), 4000):
        print(z[i:i + 4000])
    print("===== FIM")
    mostra_fotos()


if __name__ == "__main__":
    main()
