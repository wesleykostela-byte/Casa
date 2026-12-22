# Jarvis Agente (Android)

Agente de voz que vê a tela e controla o celular/tablet (S24 Ultra, Tab S12 Ultra).
Híbrido: comandos simples resolvidos no aparelho; o resto vai para o Claude (API Anthropic).

- Toque na bolha: escuta contínua (comandos em sequência, sem tocar de novo).
- Ações em silêncio; perguntas respondidas em voz.
- "parar" interrompe; "parar" de novo, "tchau" ou toque na bolha desliga a escuta.
- Chave da API digitada no app (não fica no código).
- APK gerado pelo GitHub Actions e publicado em Releases (sem virar a "latest" do app do carro).
- A lista de comandos está no app ("Ver lista de comandos") e em `CommandParser.HELP`.

## Testes

- `tests/*.kt`: frases e regras, no computador (rodam antes de cada APK; frase quebrada não publica).
- `tests/emulador/roteiro.py`: o app num Android de verdade (emulador do GitHub Actions, Android 14, 16 e 17), com um ouvido e
  um Claude de mentira. Confere o que aconteceu no aparelho, não o que o app diz, e compara a velocidade com a versão anterior
  no mesmo aparelho. Roda nos branches `tablet-testes*` e não publica nada.
