#!/usr/bin/env bash
# Baixa a voz embutida do app do carro, com versão fixa e conferência do SHA-256 (v107, auditoria COD-07 e SEG-05):
#   - a biblioteca sherpa-onnx (código aberto, Apache 2.0), fixa na 1.13.8: a partir da 2.0 ela parou de usar o espeak-ng,
#     que dá a pronúncia em português às vozes Piper;
#   - a voz Piper pt-BR "faber" (medium).
# Usado pelos dois workflows e por quem compilar em casa. Rodar na raiz do repositório.
#   bash tools/baixar-voz.sh                  # biblioteca + voz (para o APK)
#   bash tools/baixar-voz.sh --so-biblioteca  # só a biblioteca (para compilar e testar)
# Para trocar de versão: mude a versão e o SHA-256 aqui, num commit só para isso.
set -euo pipefail

SHERPA_VERSAO="1.13.8"
SHERPA_SHA256="633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96"
VOZ_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-pt_BR-faber-medium.tar.bz2"
VOZ_SHA256="7add3f923ad6bc25ca8a192805fd1a64d1b3893e4611c4a9719545a825039a83"

TMP=.voz-tmp
mkdir -p app/libs "$TMP"

# baixa só se o arquivo não estiver lá com o SHA-256 certo; depois confere (um arquivo trocado na origem para o build)
baixar() {
  local url=$1 out=$2 sha=$3
  if [ -f "$out" ] && echo "$sha  $out" | sha256sum -c --quiet - 2>/dev/null; then
    echo "já baixado: $out"
    return
  fi
  curl -fL --retry 4 --retry-delay 5 -o "$out" "$url"
  echo "$sha  $out" | sha256sum -c -
}

baixar "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$SHERPA_VERSAO/sherpa-onnx-$SHERPA_VERSAO.aar" \
  "$TMP/sherpa-onnx-$SHERPA_VERSAO.aar" "$SHERPA_SHA256"
cp "$TMP/sherpa-onnx-$SHERPA_VERSAO.aar" app/libs/sherpa-onnx.aar
echo "sherpa-onnx $SHERPA_VERSAO em app/libs"

if [ "${1:-}" = "--so-biblioteca" ]; then
  exit 0
fi

baixar "$VOZ_URL" "$TMP/voz.tar.bz2" "$VOZ_SHA256"
rm -rf "$TMP/vits" && mkdir -p "$TMP/vits"
tar xjf "$TMP/voz.tar.bz2" -C "$TMP/vits"
D=$(ls -d "$TMP"/vits/vits-piper-*/ | head -1)
rm -rf app/src/main/assets/voz && mkdir -p app/src/main/assets/voz
cp "$D"/*.onnx app/src/main/assets/voz/modelo.onnx
cp "$D"/tokens.txt app/src/main/assets/voz/
cp -r "$D"/espeak-ng-data app/src/main/assets/voz/
du -sh app/src/main/assets/voz app/libs
