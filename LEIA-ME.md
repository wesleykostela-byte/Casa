# Jarvis — app para a multimídia do BYD King

App de voz para a central do carro. Você fala e ele:

- **abre o portão** (pela TV de casa, com a nuvem da Tuya de reserva) e **liga/desliga as luzes** de casa (nuvem da Tuya);
- **calcula a rota e guia** no mapa do próprio Jarvis, com voz nas curvas (ou abre no Waze ou no Google Maps);
- **manda mensagem ao Jarvis pelo WhatsApp** e **lê a resposta em voz alta** quando ela chega;
- **abre e fecha as janelas, liga o ar e abre o porta-malas**, e mostra bateria, tanque e pneus (pelo ADB da própria central);
- conversa com o **Claude** sobre qualquer outra coisa.

Os botões grandes na tela continuam lá como reserva.

> **Estado:** em uso no BYD King. Cada versão nova sai no mesmo link de download e instala por cima, sem perder as configurações.

---

## O que mudou

As versões 106 a 113 trouxeram as correções da auditoria completa dos dois apps (portão, câmera de ré, celular, privacidade,
estabilidade, publicação e código), a chave nova de assinatura e atualizações bem menores (a voz saiu de dentro do APK). A 114
e a 115 trouxeram o recado por voz para o Jarvis da empresa, e as versões 116 a 118, as correções da segunda auditoria (o
portão pelo sinal de luz só chegando ou saindo de verdade, o PIN mais forte, o celular mais certo e a publicação mais
segura). O que mudou em cada versão está no [HISTORICO.md](HISTORICO.md).

## 1. O que você precisa ter

| Item | Para quê | Custo |
|---|---|---|
| Relé Wi‑Fi **compatível com Tuya / Smart Life** (1 canal, contato seco) | Acionar o portão, já que o G Smart 4.0 não tem integração | barato |
| Lâmpadas Elsys Casa+ | Já tem | — |
| Conta gratuita em **platform.tuya.com** | Gerar as chaves de acesso da nuvem Tuya | grátis |
| Chave da API em **console.anthropic.com** | Conversar com o Claude pelo app | pago por uso (o plano Max **não** cobre a API) |
| Conta no **GitHub** | Gerar o APK e o link de download | grátis |

> **Portão:** peça a um eletricista para ligar o relé em paralelo com a botoeira da central do portão (entrada "BOT"/"PUSH"). Não mexe no G Smart: o app do G Smart continua funcionando.

---

## 2. Colocar os aparelhos no Smart Life

1. Instale o app **Smart Life** no celular e crie uma conta.
2. Adicione o **relé do portão** nele.
3. **Lâmpadas Elsys:** a Elsys usa a plataforma Tuya, mas o app Elsys Casa+ pode não vincular direto na Tuya. Se no passo 3 as lâmpadas não aparecerem, remova‑as do Elsys Casa+ e pareie de novo no **Smart Life** (resete a lâmpada ligando/desligando 3 vezes até piscar).

## 3. Pegar as chaves da Tuya

1. Entre em **platform.tuya.com** → **Cloud → Development → Create Cloud Project**.
   - Industry: *Smart Home* · Development Method: *Smart Home* · Data Center: **Western America** (padrão para contas do Brasil).
2. Na tela do projeto, copie o **Access ID** e o **Access Secret**.
3. Aba **Devices → Link App Account → Add App Account** → leia o QR code com o app **Smart Life** (Eu → ícone de leitura no canto).
4. Os aparelhos aparecem na lista. Copie o **Device ID** de cada um (relé e lâmpadas).
5. Em **Service API**, confirme que *IoT Core* está autorizado (vem por padrão).

> A conta de desenvolvedor da Tuya é gratuita, mas o plano de teste do IoT Core vale 1 mês e precisa ser estendido no próprio site (é grátis): **Cloud → Cloud Services → IoT Core → My Subscriptions → Extend Trial Period**. Vencido, o Jarvis não mexe nas luzes; o portão continua obedecendo pela TV de casa (desde a versão 128) e, sem ela, o Jarvis diz "O plano grátis da Tuya venceu".

## 4. Gerar o APK e o link de download

A multimídia não lê pendrive, então o APK é baixado por um link, no navegador da própria central.

1. Crie uma conta no **GitHub** e um repositório **público** (ex.: `casa`). Público porque a central precisa baixar sem login. O código não tem nenhuma chave sua: as chaves são digitadas no app.
2. Envie esta pasta inteira para o repositório (no site: *Add file → Upload files*, arrastando tudo e mantendo as pastas, inclusive a `.github`).
3. Aba **Actions** → "Gerar APK". Ele roda sozinho a cada envio; leva uns 5 minutos.
4. Quando terminar, o link fica sempre o mesmo:
   `https://github.com/SEU-USUARIO/casa/releases/latest/download/CasaNoCarro.apk`

Se a compilação falhar, abra a execução em *Actions*, copie a mensagem de erro e mande ao Claude.

> O projeto traz uma chave de assinatura fixa (`app/carhome.keystore`) para que cada versão nova instale por cima da anterior sem apagar as configurações. Num repositório público essa chave fica visível; por isso, instale o app **só pelo seu link**. Com o segredo `ASSINATURA_SENHA` no GitHub, as versões passam para uma chave nova por rotação (veja "Como compilar e testar").

## 5. Instalar e configurar no carro

1. No navegador da multimídia, abra o link acima e instale o APK baixado. Para atualizar, é o mesmo link.
2. **Chaves sem digitar tudo na tela:** preencha o `config-exemplo.txt` no celular ou no PC, mande o texto para você mesmo (por exemplo, pelo WhatsApp da central), copie e cole em **Configurações → Importar texto colado**. Nunca coloque esse texto num link público.
3. Toque em **Testar Tuya** → deve aparecer "Conexão com a Tuya OK".
4. **Salvar**. Pronto.

## Diagnóstico do carro

Se algum comando do carro não fizer nada, ou um dado aparecer errado:

1. Com o carro ligado e parado, abra **Configurações → Acessos e registro → Diagnóstico do carro (só lê, não aciona nada)**.
2. Se aparecer "Permitir depuração?", toque em **Sempre permitir**.
3. No fim, toque em **Enviar** (vai direto para o WhatsApp cadastrado em "Acessos e registro") ou em **Enviar registro para o Claude** e anexe o arquivo na conversa com o Claude.

O diagnóstico é **somente leitura**: lê o ajudante do carro, as funções que a central oferece e os valores, sem enviar comando ao carro. Ele usa o ADB da própria central (porta 5555); se o ADB estiver desligado, ele avisa.

## Como usar (por voz)

O microfone só abre quando você chama: dois toques no mudo do volante ou o botão **Falar**. Ele ouve um pedido e desliga. A tela mostra "Abrindo o microfone…" e depois "Ouvindo": fale a partir daí. Em **Configurações → Voz** dá para ligar um bipe para essa hora. (Nas Configurações dá para ligar "começar a ouvir quando o app abre" e "continuar ouvindo depois de cada resposta", que vêm desligados.)

| Você fala | O que acontece |
|---|---|
| "Abre o portão" / "Fecha o portão" | Aciona o portão (direto, mesmo com o Claude fora do ar) |
| "Acende a luz da varanda" / "Desliga todas as luzes" | Liga/desliga pela Tuya |
| "Me leva para o aeroporto" / "Me leva pra casa" | Calcula a rota e guia no mapa do Jarvis; "... no Waze" abre no Waze |
| Com a rota aberta: "Quanto falta?" / "Repete" / "Encerra a rota" / "Abre no Waze" / "Tira a voz da rota" | Responde na hora, sem o Claude |
| "Jarvis, abre o portão" | É com o próprio carro (o app se chama Jarvis) |
| "**Pergunta pro Jarvis** como estão as obras de hoje" / "**Manda pro Jarvis** ..." / "**Avisa o Jarvis** que ..." | Vai direto ao Jarvis do trabalho pelo WhatsApp |
| "**Manda uma mensagem pro meu Jarvis da empresa**" (sem o recado) | Pergunta o que mandar, repete o recado ("Pode mandar?") e só manda com um sim |
| "Me mostra as pizzarias aqui perto" | Abre o Waze com as pizzarias no mapa, fala as opções e pergunta qual; responda "a segunda" e ele toca nela e inicia a rota (experimental: depende de ler a tela do Waze) |
| Qualquer outra pergunta | O Claude responde em voz alta |

- **Palavra de ativação ainda não existe:** chame com dois toques no mudo do volante ou pelo botão Falar.
- **Portão pelo botão da tela:** dois toques para abrir (o primeiro só "arma" por 3 s); **segure** o botão para fechar.
- O reconhecimento de voz usa o do Android (app Google). Se a central não tiver, use o campo de texto.

## Voz (o app fala as respostas)

A central da BYD costuma vir **sem** voz em português no Android. Por isso o app traz uma **voz embutida**, que roda dentro da própria central, sem internet e sem instalar mais nada (sherpa-onnx com uma voz Piper em português do Brasil, ambos de código aberto).

- Na primeira vez que fala, o app leva alguns segundos preparando a voz.
- Em **Configurações → Voz** há um botão **Testar voz** e uma linha de estado.
- Se a central tiver um motor de voz do Android com português, o app usa esse; senão, usa a embutida.
- Por causa da voz, o APK ficou grande (por volta de 100 MB).

## Modo live (conversa contínua)

Dois toques no mudo do volante abrem a conversa. Daí em diante é como falar com uma pessoa:

- **Você fala, ele responde e volta a ouvir sozinho.** Não precisa chamar de novo a cada frase.
- **A resposta começa logo:** a voz fala a primeira frase enquanto o resto ainda está chegando.
- **Pode interromper falando:** se você começar a falar enquanto ele fala, ele se cala e ouve. (Dois toques no mudo também interrompem.)
- **Termina sozinho** depois de uns 15 segundos de silêncio, quando você diz "tchau", "valeu" ou "pode fechar", ou tocando na janelinha.
- A música pausa enquanto a conversa está aberta.

**Filtro de voz e sensibilidade** (Configurações → Modo live):

- O microfone ouve em modo de chamada, com cancelamento de eco e filtro de ruído da central (quando ela oferece), para não confundir a voz do carro com a sua.
- **Calibrar com o barulho do carro:** 3 segundos em silêncio e 4 falando. O app mede o ruído e a sua voz e escolhe a sensibilidade. Faça com o carro como você costuma andar (ar ligado, vidros fechados).
- **Sensibilidade:** Baixa, Média, Alta (padrão) ou Máxima. Aumente se ele não percebe quando você fala por cima; diminua se ele se interrompe sozinho com o barulho ou com a própria voz.
- Se ele se cortar sozinho mesmo na Baixa, desligue "Cortar a voz quando eu começar a falar" e use os dois toques para interromper.

## Chamar a voz pelo volante (janelinha por cima dos apps)

Dois toques rápidos no botão de **mudo** do volante abrem uma **janelinha de voz** por cima do app que estiver na tela (Waze, música...). Ela ouve o pedido, responde em voz alta e some. A tela cheia do app não abre.

- Depende das liberações pelo ADB: se o volante parar, toque em **Configurações → Acessos e registro → Liberar pelo ADB da central** (isso também libera a janelinha a aparecer por cima).
- **Enquanto a voz fala:** dois toques no mudo interrompem e ela já começa a ouvir (para escolher uma opção sem esperar).
- **Responder por cima (experimental):** quando a resposta termina em pergunta, o microfone também ouve enquanto a voz fala; se você disser a escolha, ela para e segue. Pode confundir a própria voz do carro com a sua; vem desligado e dá para ligar em Configurações.
- Enquanto a janelinha está aberta, a música e o rádio ficam pausados; voltam quando ela some.
- Opções aparecem na janelinha em lista numerada; a voz fala só o essencial.
- Tocar na janelinha cancela.
- **Depois de desligar e ligar o carro, ou de atualizar o app:** o app tem um serviço fixo (aparece um aviso discreto "Jarvis") que confere o serviço do volante a cada minuto e o religa sozinho, sem ADB, com uma permissão dada uma vez pelo botão **Liberar pelo ADB**. Deixe a **inicialização automática** do app ligada nos ajustes da central. Em Configurações, "religar sozinho: liberado" confirma que está tudo certo.
- **Volante parado depois de ligar o carro ("ligado mas parado"):** às vezes o Android trava o serviço do volante ao reiniciar, e desligar e ligar o serviço não resolve; só a parada forçada destrava, que é o que a atualização do app faz. O Jarvis percebe isso sozinho em até 1 minuto: fecha e reabre a si mesmo pelo ADB da central (no máximo 3 vezes por partida). O que aconteceu aparece em Configurações, em "Registro do volante". Se mesmo assim não voltar, toque em **Enviar registro para o Claude** e mande o arquivo para o Claude.
- O mudo continua funcionando normalmente (dois toques = muda e desmuda).
- Só funciona se a central entregar a tecla do volante ao Android. Para conferir: aperte o mudo uma vez, abra **Configurações → Acessos e registro** e veja a linha **Última tecla vista pelo app**. No BYD King o mudo chega como código 293, que o app já reconhece. Se aparecer outro código, escreva ele em **Configurações → Voz → Códigos da tecla que ativa a voz**. Se não aparecer nada, a central não repassa essa tecla.

## Portão sem abrir tela nenhuma (módulo Garen no Smart Life)

O G.Smart 4.0 é feito sobre a plataforma Tuya, e o módulo Wi-Fi da Garen também (no modo de configuração ele cria uma rede "SmartLife_..."). Passando o módulo para o app **Smart Life**, ele entra no seu projeto Tuya e o Jarvis abre e fecha o portão direto pela internet, sem abrir app nenhum.

1. Antes de mexer, confira no manual ou no vídeo da Garen como colocar o módulo em modo de pareamento (normalmente o LED pisca rápido).
2. No G.Smart, remova o portão (Editar → Remover dispositivo).
3. No **Smart Life**: "+" → Adicionar dispositivo. Use o Wi-Fi de 2,4 GHz de casa. Se ele não achar sozinho, escolha a categoria de interruptor e siga o modo de pareamento.
4. Se o Smart Life recusar o módulo, pareie de novo no G.Smart do mesmo jeito: nada se perde.
5. Na plataforma Tuya, ligue a conta do Smart Life ao projeto (QR code) e copie o **Device ID** do portão.
   - **Permissão de controle:** o aparelho entra como "Read" (só leitura). Na aba **Devices**, na lista de todos os aparelhos, toque em **Change** na coluna "Device Permission" e escolha **Controllable**. Faça o mesmo com cada lâmpada.
6. No Jarvis: apague o campo **App do portão**, preencha o Device ID e toque em **Ler o portão na Tuya**. Mande a lista que aparecer para o Claude acertar os comandos, se preciso.
7. Teste "abre o portão" com o Jarvis fechado.

Se o módulo tiver sensor de portão aberto/fechado, o Jarvis respeita: "abre" com o portão já aberto não faz nada (em vez de fechar).

**Módulo Wi-Fi da Garen (G.Smart):** o comando que mexe o portão é o `gate1` (portão 1; `gate2` é o portão 2). Cada mudança nele (de desligado para ligado ou o contrário) é um pulso, igual a apertar o botão do controle uma vez; por isso o Jarvis manda um comando só, com o contrário do valor atual. Os sensores são `gate1_fca` e `gate1_fcf` (fins de curso). Neste portão, pelo registro de 11/12/2026, `gate1_fca` ligado = portão fechado, e `gate1_fcf` nunca liga: com o portão aberto ou andando, os dois ficam desligados. O `gate1_status` acompanha (2 = fechado, 1 = não fechado). Para comandar o portão 2, cole `portao_codigo=gate2`. O módulo também tem `social_gate` (fechadura do portão social, pulso) e `luz` (saída que fica ligada); para controlar a saída de luz por voz, cadastre-a como uma lâmpada: `luz=Refletor=DEVICE-ID-DO-PORTAO:luz`.

**Módulo de fabricante (como o da Garen):** no "modo padrão" da Tuya ele não lista comando nenhum. O Jarvis percebe e passa a falar com o módulo "por DP" (a API nova da Tuya), sozinho. Em **Ler o portão na Tuya** aparecem os dois jeitos: "Comandos (modo padrão)" e "DPs do módulo".

**Modo do portão** (opcional, pelo texto colado em Configurações, sem atualizar o app):

```
portao_codigo=switch_1
portao_modo=auto
```

- `portao_codigo`: qual comando (DP) aciona o portão, como aparece em "Ler o portão na Tuya".
- `portao_modo`:
  - `auto` (padrão): se o módulo for de portão de garagem (tem sensor ou é da categoria de portão), "ligado" abre e "desligado" fecha; senão, um pulso.
  - `pulso`: liga e desliga em 1 segundo, como apertar o botão do controle.
  - `abre_fecha`: ligado abre, desligado fecha.
  - `alternar`: manda o contrário do estado atual.
- `portao_sensor` (módulo Garen): como ler os fins de curso. `auto` (padrão) usa o que o app aprendeu (com o botão **O portão está fechado agora**, ou quando você pede de novo depois de um "já está aberto"); `normal` = `gate1_fca` ligado quer dizer aberto; `invertido` = `gate1_fca` ligado quer dizer fechado (é o caso deste portão); `desligado` = não olha os sensores (aciona sempre, como o controle).
- `portao_raio`: distância máxima de casa, em metros, para abrir e fechar (padrão 500).
- `casa_coordenadas`: a coordenada de casa, como o Google Maps mostra (latitude, longitude). O jeito mais fácil é o botão **Usar a posição atual do carro como casa**.
- `portao_valor_abrir` e `portao_valor_fechar`: o valor exato que abre e o que fecha, se o módulo usar outros valores (ex.: `open` e `close`). Com eles preenchidos, o modo é ignorado.

Observação: depois disso o portão sai do G.Smart e passa a ser controlado pelo Smart Life e pelo Jarvis.

## Jarvis pelo WhatsApp

Funciona com o WhatsApp instalado **na multimídia**, conectado à sua conta como aparelho complementar.

1. Em **Configurações**, preencha o **número do Jarvis** (55 + DDD + número) e o **nome do contato** exatamente como aparece no WhatsApp da central.
2. Toque em **Configurações → Acessos e registro → Liberar pelo ADB da central**. Na BYD, a tela de ajustes responde "o sistema IVI não suporta esta operação", então o app usa o ADB da própria multimídia. Se aparecer "Permitir depuração?", toque em Sempre permitir. A linha de estado, na parte do Jarvis, deve mostrar a leitura das respostas e o envio automático como liberados.
   - Funciona com o **WhatsApp** e com o **WhatsApp Business** (o app usa o que estiver com a sua conta; para fixar, `whatsapp=business` ou `whatsapp=normal`).
3. Se nada disso funcionar, os comandos pelo ADB, a partir de outro aparelho, são:
   ```
   adb shell cmd notification allow_listener com.wesley.carhome/com.wesley.carhome.JarvisListener
   adb shell settings put secure enabled_accessibility_services com.wesley.carhome/com.wesley.carhome.WhatsAppSender
   adb shell settings put secure accessibility_enabled 1
   ```

**Como funciona e o que fica onde**

- **Envio:** o app abre a conversa do Jarvis com o texto pronto, aperta "Enviar" e volta para a tela dele. Você vê o WhatsApp piscar por um segundo.
- **Resposta:** o app lê a notificação do WhatsApp vinda do contato do Jarvis e fala o texto. **A resposta não passa pelo Claude nem por nenhum servidor**: vai da notificação direto para a voz do carro.
- **Sem abrir o WhatsApp:** se a conversa com o Jarvis do trabalho tiver uma notificação na central (a última resposta dele, por exemplo), o recado sai pelo "Responder" da notificação. Se não tiver, o app abre o WhatsApp na conversa e aperta Enviar.
- **Pergunta:** frases como "manda pro Jarvis ...", "pergunta pro Jarvis ..." ou "avisa o Jarvis que ..." vão direto ao WhatsApp, sem passar pelo Claude. Se você pedir de outro jeito (por exemplo, um assunto de trabalho sem citar o Jarvis), quem monta a mensagem é o Claude, então o pedido passa pela API da Anthropic. Só "Jarvis, ..." no começo da frase é com o próprio carro.
- Os avisos que o Jarvis manda por conta própria também são lidos em voz alta (dá para desligar nas Configurações). **Quem estiver no carro ouve.**
- Mensagens de outros contatos são ignoradas.

**Pontos frágeis**

- Se o WhatsApp mudar a tela numa atualização, o envio automático pode parar; a mensagem fica escrita e basta tocar em enviar.
- A resposta só é lida se o WhatsApp mostrar a notificação. Se a conversa do Jarvis ficar aberta na tela, ou as notificações dele estiverem silenciadas, nada é lido.
- Respostas muito longas são lidas até uns 900 caracteres.

## Rota

Desde a versão 130 a rota é do próprio Jarvis: aparece no mapa da aba **Estrada**, com a voz avisando as viradas.

- **Pedir:** "me leva para...", "me leva pra casa", "rota pro trabalho"; ou, na tela, aba Estrada → **Mapa** → **Nova rota** (a casa, o
  trabalho, os últimos destinos e, com o carro parado, um lugar digitado). O lugar é procurado no OpenStreetMap, dando
  preferência ao que fica perto do carro; o app fala o que achou, para você conferir.
- **Na tela:** a próxima virada, a distância e a rua em cima; a hora da chegada, o tempo e os quilômetros embaixo, com os botões
  **Encerrar** (dois toques), **Waze** (continua o mesmo destino lá) e **Voz** (liga e desliga). Um toque no cartão de cima repete
  o aviso. No modo Carro e no pop-up aparece o cartão da próxima virada.
- **Errou a rua:** outro caminho é calculado de onde o carro está, no sentido em que ele anda. Sem internet, a rota de antes
  continua na tela e o app refaz quando o sinal voltar.
- **Parou no meio** (posto, almoço): ao ligar o carro de novo em até 3 horas, a rota continua.
- **Para casa**, ela acaba sozinha uns 120 m antes: ali o assunto é o portão.
- **O que ela não sabe:** o trânsito de agora, radares, acidentes e obras. A hora da chegada usa os tempos do OpenStreetMap
  corrigidos pelas suas viagens. Para isso, o Waze está no botão.
- **Escolher outro navegador:** Configurações → Rota, ou diga "no Waze", "pelo Maps". Pedidos genéricos ("posto mais próximo") e a lista
  de lugares por perto continuam no Waze, que sabe o que está aberto.

## Localização do carro

- Enquanto o serviço fixo roda, o app acompanha o GPS (e aproveita a posição que o Waze já pede), então "o que tem aqui perto" sai na hora.
- A janelinha por cima do Waze conta como "segundo plano" para o Android, que exige a permissão de **localização em segundo plano**. Ela é dada sozinha pelo ADB da central (uma vez por versão) e também pelo botão **Liberar pelo ADB**.
- Em **Configurações → Portão → Testar a localização do carro** aparece de quando é a posição e de qual provedor ela veio.

## App do celular (Jarvis Celular)

Mostra o carro no celular (Android): ligado ou desde quando está desligado, bateria, tanque e autonomia, travas, janelas, portas,
porta-malas e capô, pneus, onde o carro está (com "Ver no mapa" e "Ir até o carro"), as viagens e o placar da economia; e tem widget.

- **Baixar:** https://github.com/wesleykostela-byte/Casa/releases/latest/download/JarvisCelular.apk (sai junto com cada versão).
- **Como o carro manda:** pelo seu próprio Firebase (Realtime Database, plano grátis). Com o carro ligado, a cada minuto; ao desligar,
  na hora; desligado com a central acordada (carregando), a cada 10 minutos se a bateria mudou. As horas vêm do relógio do servidor.
- **Para ligar:** no console do Firebase, um projeto, um Realtime Database no modo bloqueado com as regras abaixo, o login por e-mail e
  senha ativado em Authentication e um usuário. No Jarvis da central (Configurações > App do celular) e no Jarvis Celular: o endereço
  do banco, a chave de API da Web, o e-mail e a senha, e Conectar/Entrar. A senha não fica guardada em lugar nenhum (só o "refresh
  token", no aparelho), e nada disso vai para o GitHub ou para o registro.
- **As regras do banco** (cada usuário só lê e escreve na parte dele; o app avisa se o banco estiver aberto):

```
{
  "rules": {
    ".read": false,
    ".write": false,
    "carros": {
      "$uid": {
        ".read": "auth != null && auth.uid === $uid",
        ".write": "auth != null && auth.uid === $uid"
      }
    }
  }
}
```

## Ajustes

- **Pesquisa na internet:** vem ligada. O Claude pesquisa quando a pergunta pede informação atual. A API cobra US$ 10 a cada 1.000 pesquisas, mais os tokens dos resultados. Dá para desligar nas Configurações. Se a pesquisa estiver desativada na sua conta da Anthropic Console, o app segue funcionando sem ela.
- **Modelo:** vem `claude-haiku-5-5` (rápido e barato). Pode trocar por `claude-sonnet-5-5` nas Configurações.
- **Comando do portão:** veja "Modo do portão" acima. Relés Tuya comuns usam `switch_1` com um pulso de 1 segundo, como apertar o controle.
- **Lâmpada:** o app descobre sozinho o comando de liga/desliga (`switch_led`, `switch_1`...). Se precisar forçar um, escreva `Sala=DEVICEID:switch_1`.
- **Erro de região/token:** confira o data center escolhido nas Configurações (o mesmo do projeto na Tuya).

## Segurança

- As chaves ficam guardadas só na multimídia. Quem estiver com o carro destravado consegue abrir o portão, igual a um controle remoto, e também falar com o Jarvis pelo seu WhatsApp.
- O que fica aberto e com quem o app fala: o ajudante do carro escuta só dentro da própria central (127.0.0.1, com senha), e
  para isso o ADB por rede da central (porta 5555) fica ligado. Para fora, o app fala com o Fire Stick de casa pelo Tailscale (a
  câmera e o portão, este com uma chave conferida a cada ligação), a Tuya (as luzes, e o portão de reserva), a Anthropic
  (Claude), o Firebase (o app do celular), a TomTom (trânsito), o GitHub (a voz, uma vez), o Open-Meteo (tempo) e o
  OpenStreetMap (mapas e limites), e usa o WhatsApp que já está na central.
- Na rota (v130): a posição do carro e a do destino vão para o serviço que calcula o caminho (OSRM: `router.project-osrm.org` ou
  `routing.openstreetmap.de`), só quando uma rota é calculada ou refeita; e os pedaços do mapa do caminho vêm do OpenFreeMap.
  A posição durante a viagem não sai do carro. As linhas da rota no registro não têm nome de rua, destino nem posição; a conversa
  (o que você pediu e a resposta) continua indo para ele, como sempre.
- O serviço de acessibilidade só age quando você pede: aperta "Enviar" no WhatsApp, lê a lista de lugares do Waze e percebe os dois toques no mudo. Fora disso, ele ignora o que passa na tela.
- Apague a mensagem com o texto de configuração depois de importar: ela tem as suas chaves.

## Onde fica cada coisa no código

| O quê | Onde |
|---|---|
| A conversa por voz (o que é comando, o Claude, as perguntas de sim ou não) | `Brain.kt`, `Conversa.kt`, `ClaudeClient.kt` |
| A trava do portão (distância, casa salva, PIN, liberar de longe) | `Portao.kt` (e o comando e o sensor no `Brain.kt`) |
| O portão pela TV de casa (v128) | `PortaoCasa.kt` (no carro), `PortaoFio.kt` no módulo `nuvem` (a conversa, igual nos dois lados), `PortaoDoCarro.kt` (no app da TV, branch `casa-na-tv`) |
| Portão pelo sinal de luz, chegando e saindo de casa | `FlashWatch.kt`, `FlashYes.kt`, `HomeWatch.kt`, `GateAuto.kt` |
| A leitura do carro (o ajudante que fala com a BYD) | `CarHelper.kt`, `CarBus.kt`, `CarLink.kt`, `CarLive.kt`, `CarWatch.kt`, `CarNow.kt` |
| A voz | `Voice.kt`, `LocalTts.kt`, `VozBaixar.kt` |
| A janelinha por cima dos outros apps e a tela principal | `OverlayService.kt`, `MainActivity.kt`, `MainScreen.kt` |
| A aba Estrada e o mapa | `EstradaView.kt`, `CenaEstrada.kt`, `MapaRuas.kt` |
| A rota do Jarvis (v130) | `Navegador.kt` (a viagem, a voz, os pedidos), `Guia.kt` (onde o carro está nela e o aviso da vez), `Rota.kt` (a resposta do OSRM), `FalaRota.kt` (as frases), `MapaAberto.kt` (as ruas do OpenFreeMap), `VistaRota.kt`, `RotaTela.kt`, `RotaDialogo.kt` |
| As configurações (ajustes, chaves e estado) | `Config.kt`, `ConfigSegredos.kt`, `ConfigEstado.kt`, `SettingsActivity.kt` |
| O app do celular e o que vai para a nuvem | `Celular.kt` (no carro), módulo `nuvem` (Firebase e o formato do estado), módulo `celular` |
| O registro (o log que você manda para o Claude) | `Registro.kt`, `LogShare.kt` |
| A câmera da garagem (a janelinha no carro) | `CameraJanela.kt` |
| O app do Fire Stick de casa (Casa na TV: a ponte da câmera pelo Tailscale) | módulo `tv` (`Ponte.kt`, `PonteService.kt`) |

## Como compilar e testar

Tudo roda no GitHub Actions; não precisa de Android Studio.

- **Verificar (sem publicar):** roda em qualquer branch que não seja a `main`. Compila o APK de release, roda os testes dos três
  módulos (o app do carro como Android 10, o da central, e como Android 14) e o lint dos três. Teste falhando deixa a verificação
  vermelha. As telas montadas nos testes aparecem no log em base64.
- **Gerar APK:** roda na `main`, em dois passos. "compilar" roda os testes (falhou, não publica) e monta os APKs de release do
  carro e do celular, sem nenhum segredo; "publicar" assina com a chave nova (o único que recebe a senha dela) e cria a
  release `vN` com os dois APKs e o SHA-256 de cada um nas notas.
- **Número da versão:** `VERSAO` = número da execução do "Gerar APK" + o número em `versao-salto.txt` (o salto existe para a
  numeração continuar de onde parou quando o fluxo foi recriado). O celular usa o mesmo número do carro.
- **Compilar em casa:** `./gradlew assembleRelease` (o Gradle Wrapper do repositório baixa o Gradle 8.9, conferindo o SHA-256).
  O APK feito em casa sai só com a chave antiga: desde a versão 108 ele não instala por cima do publicado (só a release, assinada
  com a chave nova por rotação, instala). Serve para testar num aparelho sem o Jarvis.
- **Voz embutida:** `tools/baixar-voz.sh --so-biblioteca` baixa a biblioteca sherpa-onnx numa versão fixa, conferindo o SHA-256.
  A voz em si não entra no APK: o fluxo "Voz embutida (release)" (`voz.yml`, pelo botão, só da `main`) monta um zip sempre igual
  e o publica na release fixa `voz-pt-br-3`, só se o SHA-256 for o que os apps conferem (voz nova é release nova); o app usa a voz que já está no aparelho ou baixa esse zip uma vez, conferindo o
  SHA-256 que está no código (`VozBaixar.kt`).
- **Lint:** as regras ficam em `lint.xml` e os avisos antigos em `lint-baseline.xml` de cada módulo. Um erro novo (como um
  vazamento de memória ou um objeto criado durante o desenho) deixa a verificação vermelha.
- **Mapa de velocidades:** o fluxo "Mapa de velocidades" só publica a partir da `main`, e o arquivo é conferido por
  `tools/conferir_limites.py` antes de subir.
- **Chave de assinatura (rotação):** a chave antiga (`app/carhome.keystore`) ficou pública no repositório. A chave nova fica
  cifrada em `tools/chave-nova.p12.enc`, e a senha dela está no segredo **`ASSINATURA_SENHA`** do GitHub (repositório →
  *Settings → Secrets and variables → Actions*). Desde a versão 108, os APKs saem assinados com a chave nova por rotação
  (`tools/assinar.sh`): instalaram por cima da 107 sem perder as configurações, e um APK feito só com a chave antiga não instala
  mais por cima. As notas de cada versão dizem qual chave assinou. Sem o segredo, a publicação para com um aviso (uma versão só
  com a chave antiga não instalaria por cima): não apague o segredo, e guarde a senha num lugar seguro.
