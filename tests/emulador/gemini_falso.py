"""
Gemini Live de mentira para o teste no emulador: fala o mesmo protocolo (WebSocket + JSON do BidiGenerateContent) com o roteiro que
o teste manda. Não usa chave nem internet. O emulador chega aqui por ws://10.0.2.2:PORTA.

  g.ouviu("abre o relógio")            texto do que o usuário falou (inputTranscription)
  i = g.chama("abre o relógio")        o modelo chama usar_celular; devolve o id da chamada
  r = g.resposta(i)                    o que o app respondeu a essa chamada (functionResponse inteiro), ou None
  g.diz("Agora são 10 horas.")         o modelo fala: pedaços de áudio e de texto, e o fim do turno
  g.fecha(1007, "motivo")              derruba a conexão, como o servidor faz
"""
import base64
import hashlib
import json
import socket
import struct
import threading
import time


class Gemini:
    def __init__(self, porta=8798):
        self.cond = threading.Condition()
        self.setups = []                # (hora, setup) de cada conexão
        self.respostas = {}             # id → [(hora, functionResponse), ...]
        self.audio = 0                  # bytes de microfone recebidos
        self.con = None                 # conexão mais nova que já mandou o setup
        self.vivas = 0
        self.n = 0
        self.segura_setup = False       # True: não responde ao setup
        self.srv = socket.socket()
        self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.srv.bind(("0.0.0.0", porta))
        self.srv.listen(8)
        threading.Thread(target=self._aceita, daemon=True).start()

    # ---- servidor

    def _aceita(self):
        while True:
            s, _ = self.srv.accept()
            threading.Thread(target=self._atende, args=(s,), daemon=True).start()

    @staticmethod
    def _le(s, n):
        b = b""
        while len(b) < n:
            p = s.recv(n - len(b))
            if not p:
                raise ConnectionError("fechou")
            b += p
        return b

    def _atende(self, s):
        try:
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            cab = b""
            while b"\r\n\r\n" not in cab:
                p = s.recv(1)
                if not p:
                    return
                cab += p
            chave = next(l.split(":", 1)[1].strip() for l in cab.decode("latin-1").split("\r\n") if l.lower().startswith("sec-websocket-key:"))
            aceite = base64.b64encode(hashlib.sha1((chave + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
            s.sendall(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n" % aceite).encode())
            self.vivas += 1
            try:
                self._quadros(s)
            finally:
                self.vivas -= 1
        except Exception:
            pass
        finally:
            try:
                s.close()
            except Exception:
                pass

    def _quadros(self, s):
        resto = b""
        while True:
            a, b = self._le(s, 2)
            n = b & 0x7F
            if n == 126:
                n = struct.unpack(">H", self._le(s, 2))[0]
            elif n == 127:
                n = struct.unpack(">Q", self._le(s, 8))[0]
            mascara = self._le(s, 4) if b & 0x80 else b"\0\0\0\0"
            d = bytearray(self._le(s, n))
            for i in range(n):
                d[i] ^= mascara[i & 3]
            op = a & 0x0F
            if op == 8:
                return
            if op == 9:
                self._quadro(s, 10, bytes(d))
                continue
            if op == 10:
                continue
            resto += bytes(d)
            if a & 0x80:
                self._mensagem(s, json.loads(resto))
                resto = b""

    def _quadro(self, s, op, d):
        n = len(d)
        cab = bytes([0x80 | op]) + (bytes([n]) if n < 126 else b"\x7e" + struct.pack(">H", n) if n < 65536 else b"\x7f" + struct.pack(">Q", n))
        s.sendall(cab + d)

    def _mensagem(self, s, m):
        with self.cond:
            if "setup" in m:
                self.setups.append((time.time(), m["setup"]))
                if not self.segura_setup:
                    self.con = s
                    self._quadro(s, 2, b'{"setupComplete": {}}')     # o de verdade manda o JSON em quadros binários
            elif "toolResponse" in m:
                for r in m["toolResponse"]["functionResponses"]:
                    self.respostas.setdefault(r.get("id"), []).append((time.time(), r))
            elif "realtimeInput" in m:
                a = m["realtimeInput"].get("audio") or {}
                self.audio += len(a.get("data", "")) * 3 // 4
            self.cond.notify_all()

    # ---- roteiro

    def manda(self, obj):
        self._quadro(self.con, 2, json.dumps(obj, ensure_ascii=False).encode())

    def ouviu(self, texto):
        self.manda({"serverContent": {"inputTranscription": {"text": texto}}})

    def fim_do_turno(self):
        self.manda({"serverContent": {"turnComplete": True}})

    def chama(self, pedido, nome="usar_celular"):
        self.n += 1
        i = "chamada_%d" % self.n
        self.manda({"toolCall": {"functionCalls": [{"id": i, "name": nome, "args": {"pedido": pedido} if nome == "usar_celular" else {}}]}})
        self.fim_do_turno()
        return i

    def pede(self, fala, pedido=None):
        """O usuário falou e o modelo chamou a ferramenta: o caso normal."""
        self.ouviu(fala)
        return self.chama(pedido or fala)

    def resposta(self, i, seg=20):
        lim = time.time() + seg
        with self.cond:
            while i not in self.respostas and time.time() < lim:
                self.cond.wait(max(0.01, lim - time.time()))
            return self.respostas[i][0][1] if i in self.respostas else None

    def quantas(self, i):
        return len(self.respostas.get(i, []))

    def diz(self, texto, ms_palavra=60):
        """Fala do modelo: 40 ms de som por palavra, com o texto chegando junto."""
        som = base64.b64encode(b"\0" * (24000 * 2 * 40 // 1000)).decode()
        for p in texto.split(" "):
            self.manda({"serverContent": {"modelTurn": {"parts": [{"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": som}}]}}})
            self.manda({"serverContent": {"outputTranscription": {"text": p + " "}}})
            time.sleep(ms_palavra / 1000)
        self.manda({"serverContent": {"generationComplete": True}})
        self.fim_do_turno()

    def fecha(self, codigo, motivo=""):
        try:
            self._quadro(self.con, 8, struct.pack(">H", codigo) + motivo.encode())
        except Exception:
            pass
