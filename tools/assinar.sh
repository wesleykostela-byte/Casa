#!/usr/bin/env bash
# v107 (auditoria SEG-01): assina os APKs com a chave nova, por ROTAÇÃO a partir da chave antiga (a que está no
# repositório público desde o começo). Com a rotação, a versão nova instala por cima da antiga sem perder as configurações;
# e, depois de instalada, o Android passa a recusar por cima qualquer APK assinado só com a chave antiga.
#
# A chave nova fica no repositório só CIFRADA (tools/chave-nova.p12.enc, AES-256): sem a senha ela não serve para nada.
# Só age com o segredo do GitHub ASSINATURA_SENHA (a senha da chave nova). Sem ele, não faz nada: os APKs ficam com a chave
# de sempre. (Também aceita ASSINATURA_B64, o .p12 em base64, usado pelo teste no emulador: .github/workflows/chave.yml.)
#   bash tools/assinar.sh CasaNoCarro.apk JarvisCelular.apk
set -euo pipefail

if [ -z "${ASSINATURA_SENHA:-}" ]; then
  # v108: depois da troca, um APK só com a chave antiga não instala por cima. A publicação (EXIGIR_CHAVE_NOVA=1) para aqui em
  # vez de soltar uma versão que ninguém consegue instalar
  if [ "${EXIGIR_CHAVE_NOVA:-0}" = "1" ]; then
    echo "::error::Falta o segredo ASSINATURA_SENHA no GitHub: desde a versão 108 os apps usam a chave nova, e um APK só com a antiga não instalaria por cima."
    exit 1
  fi
  echo "Sem a chave nova (segredo ASSINATURA_SENHA): os APKs ficam com a chave de sempre."
  exit 0
fi

# a senha não tem espaços: tira espaço ou quebra de linha que tenham vindo junto ao colar o segredo
ASSINATURA_SENHA=$(printf '%s' "$ASSINATURA_SENHA" | tr -d '[:space:]')
export ASSINATURA_SENHA

# v117 (segunda auditoria, SEG2-02): o apksigner de uma versão fixa das build-tools (não "a mais nova que houver no
# executor"); se ela sumir da imagem do GitHub, usa a mais nova e avisa no log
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
ANTIGA=app/carhome.keystore
# a senha da chave antiga é a do build.gradle.kts (ela é pública: é justamente o motivo da troca)
export ANTIGA_SENHA
ANTIGA_SENHA=$(grep -oP 'storePassword = "\K[^"]+' app/build.gradle.kts | head -1)
ALIAS_NOVA="${ASSINATURA_ALIAS:-jarvis}"

# a linhagem: a chave antiga passa a vez para a nova. A antiga fica sem "rollback" (o padrão do apksigner): um APK só com a
# antiga deixa de instalar por cima de uma versão já assinada com a nova (o teste no emulador confere isso)
"$APKSIGNER" rotate --out "$DIR/linhagem.bin" \
  --old-signer --ks "$ANTIGA" --ks-key-alias carhome --ks-pass env:ANTIGA_SENHA \
  --new-signer --ks "$DIR/nova.p12" --ks-key-alias "$ALIAS_NOVA" --ks-pass env:ASSINATURA_SENHA
[ -s "$DIR/linhagem.bin" ] || { echo "a linhagem não foi criada"; exit 1; }
"$APKSIGNER" lineage --in "$DIR/linhagem.bin" --print-certs -v 2>&1 | head -30 || true

for apk in "$@"; do
  # a central é Android 10 (API 29): a rotação vale do Android 9 (API 28) em diante
  "$APKSIGNER" sign --in "$apk" --out "$DIR/assinado.apk" \
    --ks "$ANTIGA" --ks-key-alias carhome --ks-pass env:ANTIGA_SENHA \
    --next-signer --ks "$DIR/nova.p12" --ks-key-alias "$ALIAS_NOVA" --ks-pass env:ASSINATURA_SENHA \
    --lineage "$DIR/linhagem.bin" --rotation-min-sdk-version 28
  mv "$DIR/assinado.apk" "$apk"
  echo "== $apk"
  "$APKSIGNER" verify --verbose --print-certs "$apk" | grep -E "Verified using|Signer|certificate SHA-256" | head -16 || true
done
