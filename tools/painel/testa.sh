#!/bin/bash
# roda os roteiros do painel no shell do Android 10 (toybox e mksh), com um "service" de mentira
D=/data/local/tmp; V=/sdcard/Android/data/com.wesley.carhome/files/painel.vivo; X=$D/falso
F=0; ok() { if [ "$2" = "$3" ]; then echo "OK   $1: $2"; else echo "FALHA $1: veio '$2', esperado '$3'"; F=1; fi; }
adb wait-for-device; adb unroot >/dev/null 2>&1; sleep 3; adb wait-for-device
adb shell "getprop ro.build.version.release; id; mkdir -p $X \$(dirname $V)"
adb push tools/painel/fake-service $X/service >/dev/null; adb shell chmod 755 $X/service
sh_() { adb shell "PATH=$X:\$PATH; $1"; }
limpa() { adb shell "rm -f $D/codigos $D/jarvis_painel_fim $D/jarvis_painel_vigia $V"; }
codigos() { adb shell "cut -d' ' -f2 $D/codigos 2>/dev/null" | tr -d '\r' | tr '\n' ' '; }
VIGIA=$(cat tools/painel/vigia.txt); VOLTA=$(cat tools/painel/volta.txt)
sobe() { time adb shell "PATH=$X:\$PATH nohup sh -c '$VIGIA' </dev/null >/dev/null 2>&1 &"; }

echo "== de verdade, sem o serviço: a resposta do Android"
adb shell "$(cat tools/painel/liga.txt)"
echo "== 1. o app vivo por 12 s, depois some com o arquivo"
limpa; adb shell "echo v0 > $V"; sobe
adb shell "n=0; while [ \$n -lt 24 ]; do echo v-\$n > $V; n=\$((n+1)); sleep 0.5; done"
ok "vigia começou" "$(adb shell cat $D/jarvis_painel_vigia | tr -d '\r')" "ok"
ok "nada devolvido com o app vivo" "$(codigos)" ""
T0=$(adb shell date +%s%3N | tr -d '\r'); adb shell "rm -f $V"
sh_ "$VOLTA"
ok "códigos ao tirar" "$(codigos)" "18 0 "
T1=$(adb shell "head -1 $D/codigos" | cut -d' ' -f1); echo "   voltou em $((T1-T0)) ms"
echo "== 2. o app morre e o arquivo fica"
limpa; adb shell "echo v0 > $V"; T0=$(adb shell date +%s%3N | tr -d '\r'); sobe; sleep 9
ok "códigos do vigia sozinho" "$(codigos)" "18 0 "
T1=$(adb shell "head -1 $D/codigos" | cut -d' ' -f1); echo "   voltou em $((T1-T0)) ms"
adb shell cat $D/jarvis_painel_fim
echo "== 3. o vigia não existe: a conferência devolve daqui"
limpa; sh_ "$VOLTA"; ok "códigos da conferência" "$(codigos)" "18 0 "
echo "== 4. o vigia sobrevive ao ADB do computador cair"
limpa; adb shell "echo v0 > $V"; sobe; adb kill-server; sleep 1; adb start-server >/dev/null 2>&1; adb wait-for-device; sleep 8
ok "códigos" "$(codigos)" "18 0 "
exit $F
