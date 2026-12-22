#!/usr/bin/env bash
# Assina o APK do tablet com a chave nova, por ROTAÇÃO a partir da antiga (app/jarvis-release.keystore), que está neste
# repositório público com a senha ao lado: com ela, qualquer um geraria um APK que o Android aceitaria como atualização do Jarvis.
# Com a rotação, a versão nova instala por cima da antiga sem perder a chave da API nem as configurações, e daí em diante o
# Android recusa por cima qualquer APK assinado só com a chave antiga. É o mesmo método (e a mesma chave nova) do app do carro.
#
# A chave nova fica no repositório só CIFRADA (tools/chave-nova.p12.enc, AES-256). A senha é o segredo ASSINATURA_SENHA do
# GitHub: sem ele a publicação para (um APK só com a chave antiga não instalaria por cima).
#   KEYSTORE_PASSWORD=<senha da antiga> ASSINATURA_SENHA=<senha da nova> bash tools/assinar.sh JarvisAgente.apk
# ASSINATURA_B64 (o .p12 em base64) serve ao teste no emulador, que usa uma chave criada na hora.
set -euo pipefail

if [ -z "${ASSINATURA_SENHA:-}" ]; then
  echo "::error::Falta o segredo ASSINATURA_SENHA no GitHub (a senha da chave nova). Nada foi publicado."
  exit 1
fi
: "${KEYSTORE_PASSWORD:?falta a senha da chave antiga}"
ASSINATURA_SENHA=$(printf '%s' "$ASSINATURA_SENHA" | tr -d '[:space:]')
export ASSINATURA_SENHA KEYSTORE_PASSWORD

SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
BT="$SDK/build-tools/${APKSIGNER_BUILD_TOOLS:-35.0.0}"
if [ ! -x "$BT/apksigner" ]; then
  echo "aviso: build-tools ${APKSIGNER_BUILD_TOOLS:-35.0.0} não está no executor; usando a mais nova"
  BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
fi
APKSIGNER="$BT/apksigner"
echo "apksigner: $BT"
DIR=$(mktemp -d)
trap 'rm -rf "$DIR"' EXIT
if [ -n "${ASSINATURA_B64:-}" ]; then
  echo "$ASSINATURA_B64" | base64 -d > "$DIR/nova.p12"
else
  openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -in tools/chave-nova.p12.enc -out "$DIR/nova.p12" -pass env:ASSINATURA_SENHA
fi
ANTIGA=app/jarvis-release.keystore
ALIAS_NOVA="${ASSINATURA_ALIAS:-jarvis}"

"$APKSIGNER" rotate --out "$DIR/linhagem.bin" \
  --old-signer --ks "$ANTIGA" --ks-key-alias jarvis --ks-pass env:KEYSTORE_PASSWORD \
  --new-signer --ks "$DIR/nova.p12" --ks-key-alias "$ALIAS_NOVA" --ks-pass env:ASSINATURA_SENHA
[ -s "$DIR/linhagem.bin" ] || { echo "::error::a linhagem não foi criada"; exit 1; }

for apk in "$@"; do
  # o app exige Android 11 (API 30); a rotação vale do Android 9 (API 28) em diante, então vale em todos
  "$APKSIGNER" sign --in "$apk" --out "$DIR/assinado.apk" \
    --ks "$ANTIGA" --ks-key-alias jarvis --ks-pass env:KEYSTORE_PASSWORD \
    --next-signer --ks "$DIR/nova.p12" --ks-key-alias "$ALIAS_NOVA" --ks-pass env:ASSINATURA_SENHA \
    --lineage "$DIR/linhagem.bin" --rotation-min-sdk-version 28
  mv "$DIR/assinado.apk" "$apk"
  # confere: o Android vai ver a chave nova, e a antiga aparece na linhagem
  "$APKSIGNER" verify --min-sdk-version 30 --print-certs "$apk" | tee "$DIR/certs.txt" | grep -E "certificate SHA-256" || true
  NOVA=$(keytool -list -v -keystore "$DIR/nova.p12" -storetype PKCS12 -storepass:env ASSINATURA_SENHA -alias "$ALIAS_NOVA" 2>/dev/null \
    | grep -m1 "SHA256:" | sed 's/.*SHA256: *//; s/://g' | tr 'A-F' 'a-f' | tr -d '[:space:]')
  grep -qi "$NOVA" "$DIR/certs.txt" || { echo "::error::o APK não ficou assinado com a chave nova"; exit 1; }
  "$APKSIGNER" lineage --in "$apk" --print-certs | grep -cE "^Signer #[0-9]+ in lineage certificate SHA-256" | grep -qx 2 \
    || { echo "::error::a linhagem no APK não tem as duas chaves"; exit 1; }
  echo "assinado com a chave nova: $apk"
done
