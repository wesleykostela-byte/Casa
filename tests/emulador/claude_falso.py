"""
Claude de mentira para o teste no emulador: responde à Messages API (streaming) com o roteiro que o teste manda.
Não gasta crédito nem precisa de chave. O emulador chega aqui por http://10.0.2.2:PORTA.

Cada passo do roteiro é uma função(tela, pedido) que devolve um dicionário:
  itens       lista de ("tool", nome, {entrada}) | ("texto", "...") | ("espera", ms) | ("erro", tipo) | ("cai",)
  antes_ms    quanto demora para o primeiro byte (padrão 250)
  http        responde esse código de erro em vez do fluxo; msg = texto do erro; cab = cabeçalhos
  stop        motivo de parada (padrão: tool_use se houve ferramenta, senão end_turn)
"""
import json
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def texto_da_tela(pedido):
    """O último texto que o app mandou (memória curta + tela + pedido, ou resultado das ferramentas + tela)."""
    partes = []
    msgs = pedido.get("messages") or []
    if not msgs:
        return ""
    c = msgs[-1].get("content")
    if isinstance(c, str):
        return c
    for b in c:
        if b.get("type") == "text":
            partes.append(b["text"])
        elif b.get("type") == "tool_result":
            r = b.get("content")
            if isinstance(r, str):
                partes.append(r)
            else:
                partes += [x["text"] for x in r if x.get("type") == "text"]
    return "\n".join(partes)


def acha(tela, padrao, tipo=None):
    """id do primeiro elemento cuja linha casa com o padrão (regex, sem diferenciar maiúsculas)."""
    for l in tela.split("\n"):
        m = re.match(r"^\[(\d+)\] (\S+)(.*)$", l)
        if m and re.search(padrao, m.group(3), re.I) and (tipo is None or re.search(tipo, l, re.I)):
            return int(m.group(1))
    return -1


def fim(msg="", falar=False):
    return ("tool", "finish", {"message": msg, "speak": falar})


class Claude:
    def __init__(self, porta=8799):
        self.passos = []
        self.pedidos = []           # (hora, pedido, tela)
        self.aquece = 0
        self.quedas = 0
        self.lock = threading.Lock()
        eu = self

        class H(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *a):
                pass

            def _json(self, code, obj, cab=None):
                b = json.dumps(obj).encode()
                self.send_response(code)
                self.send_header("content-type", "application/json")
                self.send_header("content-length", str(len(b)))
                self.send_header("request-id", "req_teste")
                for k, v in (cab or {}).items():
                    self.send_header(k, v)
                self.end_headers()
                self.wfile.write(b)

            def do_GET(self):
                eu.aquece += 1
                self._json(200, {"data": [], "has_more": False})

            def do_POST(self):
                t = time.time()
                n = int(self.headers.get("content-length") or 0)
                corpo = self.rfile.read(n)
                try:
                    pedido = json.loads(corpo)
                except Exception:
                    return self._json(400, {"type": "error", "error": {"type": "invalid_request_error", "message": "json"}})
                tela = texto_da_tela(pedido)
                with eu.lock:
                    eu.pedidos.append((t, pedido, tela))
                    passo = eu.passos.pop(0) if eu.passos else None
                erro = eu.valida(pedido)
                if erro:
                    print("   !! a API de verdade recusaria este pedido:", erro, flush=True)
                    eu.recusas.append(erro)
                    return self._json(400, {"type": "error", "error": {"type": "invalid_request_error", "message": erro}})
                r = passo(tela, pedido) if passo else {"itens": [fim("(sem roteiro)")]}
                if r.get("http"):
                    time.sleep(r.get("antes_ms", 250) / 1000)
                    return self._json(r["http"], {"type": "error", "error": {"type": r.get("tipo", "api_error"), "message": r.get("msg", "erro de teste")}}, r.get("cab"))
                try:
                    self.fluxo(r)
                except (BrokenPipeError, ConnectionResetError):
                    eu.quedas += 1
                    self.close_connection = True

            def ev(self, nome, obj):
                b = ("event: %s\ndata: %s\n\n" % (nome, json.dumps(obj))).encode()
                self.wfile.write(b"%x\r\n%s\r\n" % (len(b), b))
                self.wfile.flush()

            def fluxo(self, r):
                time.sleep(r.get("antes_ms", 250) / 1000)
                self.send_response(200)
                self.send_header("content-type", "text/event-stream")
                self.send_header("transfer-encoding", "chunked")
                self.send_header("request-id", "req_teste")
                self.end_headers()
                self.ev("message_start", {"type": "message_start", "message": {"id": "msg_t", "type": "message", "role": "assistant",
                        "content": [], "model": "claude-haiku-5-5", "stop_reason": None,
                        "usage": {"input_tokens": 100, "output_tokens": 1, "cache_read_input_tokens": 0, "cache_creation_input_tokens": 0}}})
                i = 0
                usou = False
                for it in r["itens"]:
                    if it[0] == "espera":
                        time.sleep(it[1] / 1000)
                        continue
                    if it[0] == "erro":
                        self.ev("error", {"type": "error", "error": {"type": it[1], "message": "erro de teste no fluxo"}})
                        self.wfile.write(b"0\r\n\r\n")
                        return
                    if it[0] == "cai":
                        self.wfile.flush()
                        self.connection.close()
                        self.close_connection = True
                        return
                    if it[0] == "texto":
                        self.ev("content_block_start", {"type": "content_block_start", "index": i, "content_block": {"type": "text", "text": ""}})
                        self.ev("content_block_delta", {"type": "content_block_delta", "index": i, "delta": {"type": "text_delta", "text": it[1]}})
                    else:
                        usou = True
                        ident = "toolu_%d_%d" % (int(time.time() * 1000) % 10_000_000, i)
                        self.ev("content_block_start", {"type": "content_block_start", "index": i,
                                "content_block": {"type": "tool_use", "id": ident, "name": it[1], "input": {}}})
                        s = json.dumps(it[2], ensure_ascii=False)
                        meio = len(s) // 2
                        for p in (s[:meio], s[meio:]):
                            if p:
                                self.ev("content_block_delta", {"type": "content_block_delta", "index": i, "delta": {"type": "input_json_delta", "partial_json": p}})
                                time.sleep(0.03)
                    self.ev("content_block_stop", {"type": "content_block_stop", "index": i})
                    i += 1
                self.ev("message_delta", {"type": "message_delta", "delta": {"stop_reason": r.get("stop") or ("tool_use" if usou else "end_turn")},
                                          "usage": {"output_tokens": 40}})
                self.ev("message_stop", {"type": "message_stop"})
                self.wfile.write(b"0\r\n\r\n")
                self.wfile.flush()

        self.recusas = []
        self.srv = ThreadingHTTPServer(("0.0.0.0", porta), H)
        self.srv.daemon_threads = True
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    @staticmethod
    def valida(p):
        """As regras da API que o app poderia quebrar (tool_use sem tool_result, texto vazio, papéis trocados...)."""
        msgs = p.get("messages") or []
        if not msgs or msgs[0].get("role") != "user":
            return "messages: first message must use the user role"
        pend = set()
        for i, m in enumerate(msgs):
            c = m.get("content")
            if isinstance(c, str):
                if not c.strip():
                    return "messages.%d: content must be non-empty" % i
                blocos = []
            else:
                if not c:
                    return "messages.%d: content must be non-empty" % i
                blocos = c
            if m["role"] == "assistant":
                pend = {b["id"] for b in blocos if b.get("type") == "tool_use"}
            else:
                res = {b["tool_use_id"] for b in blocos if b.get("type") == "tool_result"}
                if pend - res:
                    return "messages.%d: tool_use ids were found without tool_result blocks: %s" % (i, pend - res)
                if res - pend:
                    return "messages.%d: unexpected tool_use_id found in tool_result blocks: %s" % (i, res - pend)
                pend = set()
            for j, b in enumerate(blocos):
                if b.get("type") == "text" and not b.get("text", "").strip():
                    return "messages.%d.content.%d: text content blocks must be non-empty" % (i, j)
        if msgs[-1]["role"] != "user":
            return "messages: the final message must use the user role"
        if len(p.get("system") or []) == 0:
            return "sem system"
        cc = sum(1 for b in p.get("system", []) if "cache_control" in b)
        for m in msgs:
            for b in (m["content"] if isinstance(m["content"], list) else []):
                cc += 1 if "cache_control" in b else 0
                for x in (b.get("content") if isinstance(b.get("content"), list) else []):
                    cc += 1 if "cache_control" in x else 0
        if cc > 4:
            return "A maximum of 4 blocks with cache_control may be provided. Found %d." % cc
        return None

    def roteiro(self, *passos):
        with self.lock:
            self.passos = list(passos)
            self.pedidos = []
            self.recusas = []
