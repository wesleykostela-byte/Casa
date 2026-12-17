#!/usr/bin/env bash
# v107: roda dentro do emulador (veja .github/workflows/chave.yml). Prova que:
#   1. a versão assinada com a chave nova (por rotação) instala por cima da antiga, como uma atualização comum;
#   2. depois disso, um APK assinado só com a chave antiga (a pública) é recusado.
set -uo pipefail
adb install velho.apk | tee r0.txt
grep -q Success r0.txt || { echo "FALHOU: a versão antiga nem instalou"; exit 1; }
adb install -r rotacionado.apk 2>&1 | tee r1.txt
grep -q Success r1.txt || { echo "FALHOU: a versão com a chave nova não instalou por cima"; exit 1; }
adb shell dumpsys package com.wesley.jarviscelular | grep -iE "versionCode|signatures|pastSigningCertificates" | head -8 || true
adb install -r novo.apk 2>&1 | tee r2.txt
if grep -q Success r2.txt; then
  echo "FALHOU: o APK só com a chave antiga instalou por cima da versão com a chave nova"
  exit 1
fi
echo "troca de chave OK: a nova instala por cima e a antiga é recusada depois"
