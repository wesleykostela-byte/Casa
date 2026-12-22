#!/usr/bin/env bash
# Roda dentro do emulador (.github/workflows/tablet-chave.yml): a troca da chave do app do tablet, com os APKs de verdade.
#   velho.apk        = a versão publicada hoje (chave antiga)
#   rotacionado.apk  = a versão nova assinada por rotação
#   falso.apk        = a mesma versão nova assinada só com a chave antiga (o que um estranho conseguiria fazer)
set -uo pipefail
P=com.wesley.jarvisagente
S="$P/$P.AgentService"
passo() { echo "== $*"; }
passo "instala a versão de hoje e usa"
adb install velho.apk | tail -1 | grep -q Success || { echo "FALHOU: a versão de hoje nem instalou"; exit 1; }
adb root >/dev/null; sleep 3; adb wait-for-device
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 4
adb shell settings put secure enabled_accessibility_services $S
adb shell settings put secure accessibility_enabled 1
sleep 4
adb shell "echo '<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\" ?><map><string name=\"model\">marca-do-teste</string></map>' > /data/data/$P/shared_prefs/jarvis_agente.xml; chown \$(stat -c %u:%g /data/data/$P) /data/data/$P/shared_prefs/jarvis_agente.xml; restorecon /data/data/$P/shared_prefs/jarvis_agente.xml" 2>&1
adb shell dumpsys package $P | grep -E "versionName|versionCode" | head -2
passo "a versão nova instala por cima"
adb install -r rotacionado.apk 2>&1 | tee r1.txt
grep -q Success r1.txt || { echo "FALHOU: a versão com a chave nova não instalou por cima"; exit 1; }
sleep 5
adb shell dumpsys package $P | grep -E "versionName|versionCode" | head -2
adb shell cat /data/data/$P/shared_prefs/jarvis_agente.xml | grep -q "marca-do-teste" && echo "configurações: mantidas" || { echo "FALHOU: as configurações se perderam"; exit 1; }
adb shell settings get secure enabled_accessibility_services | grep -q "$P" && echo "acessibilidade: continua ligada" || { echo "FALHOU: a acessibilidade desligou"; exit 1; }
adb shell dumpsys accessibility | grep -A3 -i "Bound services" | grep -q "$P\|Jarvis" && echo "serviço: rodando" || echo "aviso: não vi o serviço rodando (o Android religa ao abrir o app)"
passo "um APK só com a chave antiga é recusado"
adb install -r falso.apk 2>&1 | tee r2.txt
if grep -q Success r2.txt; then echo "FALHOU: o APK só com a chave antiga instalou por cima"; exit 1; fi
# recusado pelo motivo certo (assinatura), não por outro tropeço
grep -qE "INSTALL_FAILED_UPDATE_INCOMPATIBLE|signatures do not match|INSTALL_FAILED_VERIFICATION" r2.txt || { echo "FALHOU: recusou por outro motivo"; exit 1; }
adb shell dumpsys package $P | grep -E "versionName" | head -1
adb shell am start -W -n $P/.MainActivity | grep -E "Status|Activity"
echo "TROCA DE CHAVE OK: a nova instala por cima sem perder nada, e a antiga é recusada depois"
