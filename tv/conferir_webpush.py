"""v6: confere os avisos do Fire Stick com a biblioteca de referência do Web Push (http_ece) e a assinatura VAPID com a
cryptography. O vetor vem do teste WebPushTest (tv/app/build/webpush-vetor.json). Se a cifra ou a assinatura estiverem
erradas, o navegador do celular jogaria o aviso fora calado: aqui a compilação para."""
import base64
import json
import sys

import http_ece
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature


def d(s):
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


v = json.load(open(sys.argv[1] if len(sys.argv) > 1 else "tv/app/build/webpush-vetor.json", encoding="utf-8"))

# o navegador decifra (aes128gcm, RFC 8291)
privada = ec.derive_private_key(int.from_bytes(d(v["ua_privada"]), "big"), ec.SECP256R1())
publica = privada.public_key().public_bytes(
    encoding=__import__("cryptography.hazmat.primitives.serialization", fromlist=["Encoding"]).Encoding.X962,
    format=__import__("cryptography.hazmat.primitives.serialization", fromlist=["PublicFormat"]).PublicFormat.UncompressedPoint,
)
assert publica == d(v["ua_publica"]), "a chave do navegador do teste não confere"
claro = http_ece.decrypt(d(v["corpo"]), private_key=privada, auth_secret=d(v["auth"]), version="aes128gcm")
assert claro.decode("utf-8") == v["texto"], claro

# o serviço de avisos confere o token VAPID (ES256)
cab, corpo, assinatura = v["jwt"].split(".")
chave = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), d(v["vapid_publica"]))
sig = d(assinatura)
assert len(sig) == 64
chave.verify(
    encode_dss_signature(int.from_bytes(sig[:32], "big"), int.from_bytes(sig[32:], "big")),
    f"{cab}.{corpo}".encode(),
    ec.ECDSA(hashes.SHA256()),
)
assert json.loads(d(cab)) == {"typ": "JWT", "alg": "ES256"}
c = json.loads(d(corpo))
assert c["aud"] == v["aud"] and c["exp"] > 0 and c["sub"].startswith(("https://", "mailto:")), c
print("Web Push conferido: o navegador decifra o aviso e a assinatura VAPID confere")
