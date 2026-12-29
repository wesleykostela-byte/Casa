# Histórico de versões do Jarvis

O que mudou em cada versão, da mais nova para a mais antiga. Como instalar, configurar e usar está no [LEIA-ME](LEIA-ME.md).

## Versão 131: a tela de "Desativar inicialização automática" não abre mais sozinha

Pedido do Wesley em 29/12, com o registro ("está abrindo a tela de desativar início toda vez que liga, mas já está desativado").

- **O que era:** ao começar a andar, o Jarvis abre o app de radar por 5 s e volta para a tela que estava na frente. Em 15 das
  partidas de 21 a 29/12, a central tinha avisado que a tela da BYD de inicialização automática estava na frente, sem ninguém
  ter aberto, e o Jarvis "voltava" para ela. Não era a conferência da chave: essa rodou pela última vez em 23/12, e a chave
  estava mesmo desligada.
- **Agora:** essa tela e o descanso de tela da BYD não contam como "a tela de antes". Nesses casos o Jarvis volta para a tela
  inicial (ou para o mapa, com uma rota aberta).
- A conferência da chave depois de cada atualização continua igual.

## Versão 130: a rota no próprio Jarvis

Pedido do Wesley em 22/12 ("o nosso mapa, conseguimos criar rotas com ele? para eu não precisar usar o Waze"). A rota aparece no
mapa da aba Estrada, com voz nas curvas, a hora da chegada e outro caminho quando o carro erra a rua. O Waze fica num botão.

- **Pedir:** "me leva para...", "me leva pra casa", "rota pro trabalho"; ou aba Estrada → Mapa → "Nova rota".
- **Com ela aberta:** "quanto falta?", "repete", "encerra a rota", "abre no Waze", "tira a voz da rota".
- **Na tela:** a próxima virada em cima, com a seta no chão; embaixo, a chegada e os botões Encerrar (dois toques), Waze e Voz. No modo
  Carro e no pop-up, só o cartão da próxima virada. O mapa anda liso, 20 quadros por segundo.
- **A voz** avisa uns 24 e uns 7 segundos antes de cada virada (na estrada, também a 2 km), com o nome da rua. As frases ficam prontas
  antes da hora, para não atrasar, e esperam uma conversa acabar.
- **Errou a rua:** percebe de 25 a 60 m depois da esquina e refaz de onde o carro está. Sem internet, tenta de novo a cada 6 s.
- **Túnel ou GPS ruim:** segue pela velocidade do carro por até 1 minuto e meio.
- **Parou no meio:** o carro ligado de novo em até 3 horas continua a rota. Para casa, ela acaba 120 m antes, por causa do portão.
- **O que ela não sabe:** o trânsito de agora, radar, acidente e obra. A hora da chegada vem dos tempos do OpenStreetMap e vai se
  corrigindo com as suas viagens.
- **O caminho vem do OpenStreetMap** (serviço OSRM), e as ruas da tela, do OpenFreeMap: os termos da TomTom não permitem navegação
  com a chave grátis. Com a rota aberta, o app não pede nada à TomTom; sem rota, o mapa com o trânsito continua como era.
- Quem usava o Waze como navegador passou para a rota do Jarvis; em Configurações → Rota dá para voltar. Pedidos como "posto mais
  próximo" e a lista de lugares por perto continuam no Waze.
- **Conserto antigo, achado neste teste:** com o carro desligado e o Jarvis aberto na tela, ela se redesenhava sem parar, à toa.
- **Testada sem carro:** 738 viagens simuladas, com rotas de verdade entre lugares públicos e o GPS balançando; e num Android 10
  (emulador), com os serviços de verdade, uma viagem de 10 km com curva errada, a internet caindo e o app fechado no meio.
  **Falta a rua:** nas primeiras viagens, confira o caminho. No fim de cada uma, o registro diz como foram o GPS e o desenho do mapa.

## Versão 129: o painel de instrumentos, com o pedido que faltava (teste no carro)

Em 15/12 a janela do Jarvis abriu na tela do painel e nada apareceu. O registro de 21/12 mostra que a central tem o serviço que
manda o painel mostrar essa tela, e o app nunca pediu. Agora pede, pelo ADB da própria central. É a explicação mais provável, não
uma certeza: **falta o teste no carro.**

- **Como testar:** carro ligado e parado em P, aba Estrada, botão "painel" (ou "manda para o painel"). Leva uns 5 s. Para voltar,
  o mesmo botão ou "tira do painel".
- **Continua só em P.** Ao sair do P, desligar o carro ou parar a leitura, o painel original volta sozinho em 1 a 3 s.
- **A volta não depende do app.** Antes de ligar, um vigia começa a rodar na central, fora do app. Se o Jarvis travar ou for
  fechado, ele devolve o painel em uns 4 s. Sem o vigia no ar, o app não liga a projeção.
- Os comandos de tamanho dos painéis de 12,3 e 10,25 polegadas são proibidos no código: em outros BYD com o painel de 8,8, como o
  do King, eles deixaram o painel num modo simplificado.
- O registro anota cada passo e a resposta da central.
- O caminho veio de dois projetos abertos, BYD-DashCast (Cedric Carre) e ESMER-UI (akyuznet), licença MIT.

## Versão 128: o portão pela TV de casa, sem a nuvem da Tuya

Pedido do Wesley em 22/12 ("como o portão na rede de casa vai funcionar no carro"). O app Casa do Fire Stick já fala direto com o
módulo do portão; agora o carro chega nele pelo Tailscale, o mesmo caminho da câmera: carro -> Tailscale -> Fire Stick -> portão.
Testado com um portão de mentira que conta os pulsos e com o app da TV num Android de verdade. Falta o teste no carro.

- **Nada muda no uso:** voz, botão, dois sinais de luz e as perguntas da chegada e da saída, com a mesma trava de distância e o
  mesmo PIN (os dois continuam no carro, antes de qualquer comando).
- **Não depende mais do plano grátis da Tuya.** Vencido ele, ou com a Tuya fora do ar, o portão obedece do mesmo jeito.
- **A tela mostra o portão andando na hora:** a TV avisa cada mudança do sensor. Antes o carro perguntava à nuvem de tempos em
  tempos.
- **A nuvem fica de reserva.** Sem o Fire Stick (desligado, sem internet em casa, Tailscale caído), o comando vai pela Tuya, como
  antes. E se a nuvem falhar antes de o comando sair, o carro espera a TV por até 4 s.
- **Um pedido nunca vira dois pulsos** (o mesmo botão abre, para e fecha). Cada comando tem um número, a TV executa cada número uma
  vez só, e o que chega atrasado por falta de sinal é recusado. Sem resposta, o carro pergunta à TV o que houve; só troca de caminho
  com a certeza de que o comando não saiu. Na dúvida, diz "não veio a confirmação" e não repete.
- **Quem pode mandar:** só quem chega pelo Tailscale e prova que tem a chave, tirada do que os dois apps já têm guardado (a Tuya e
  o ID do portão). Não há nada novo para digitar, e a chave nunca passa pela rede.
- Precisa do app Casa v17 na TV e do endereço 100.x do Fire Stick na ponte da câmera (já configurado). Em Configurações, na parte da
  câmera, a linha "Portão pela TV de casa" diz como está; a caixa ao lado desliga.

## Versão 127: o portão obedece na hora, e "Ouvindo" só com o microfone aberto

Revisão do app em 21/12: o código do portão rodado fora da central, contra um portão, uma internet e um GPS de mentira, e o da
voz lido de ponta a ponta. Falta o teste no carro.

**Portão**
- **Os dois sinais logo ao ligar, antes de o GPS pegar.** A v121 era para isso e não fazia nada: a posição guardada de casa é da
  noite anterior, e a regra dos 2 minutos valia também para ela. Agora ela vale pelo hodômetro (o carro não saiu dali), com o
  carro parado ou até 15 km/h. Já andando na rua sem GPS, os sinais não mexem no portão.
- **Sem esperar o GPS à toa.** Na garagem coberta, o sinal, o botão e a voz esperavam 6 s por ele a cada comando. Parado ou
  manobrando, a posição boa de até 2 minutos, ou a guardada, responde na hora; andando, espera como antes.
- **"Portão acionado" só se acionou.** Cada mudança do botão do módulo é um pulso, então o app precisa saber como ele está para
  mandar o contrário. Quando essa leitura falhava, ele mandava "ligado" às cegas: em metade dos casos o portão não mexia e a voz
  dizia que sim. Agora lê de novo e, se não der, diz que não conseguiu.
- **Depois de uma falha (sem internet), os sinais valem de novo na hora.** Antes ficavam 10 s ignorados, sem aviso. E quando o
  portão ainda está andando, a voz diz por que não apertou de novo.
- **"Abre o portão" e "fecha o portão" por voz não dependem mais do Claude:** a frase inteira vai direto, funciona sem crédito
  ou com ele fora do ar, e responde em menos de 1 s (eram uns 3). O que nega, pergunta ou pede mais coisa continua com ele, que
  fica sabendo do que foi feito ("agora fecha" faz sentido depois).
- **O plano grátis da Tuya vencido é dito pelo nome** (voz, sinal e tela), com onde estender. Antes aparecia como falta de
  permissão.
- Por dentro: o primeiro comando do dia usa o perfil guardado do módulo e o confere depois (eram três consultas antes de o
  portão mexer); um pedido de acesso à Tuya que falhou não segura mais os seus comandos por 20 s; com o ajudante do carro
  reaberto, os sinais dados logo em seguida não se perdem mais (eram até 25 s).
- Segue igual: longe de casa, com o hodômetro andado, com a posição imprecisa ou de GPS falso, o portão fica travado.

**Voz**
- **"Ouvindo" só com o microfone aberto.** A palavra aparecia antes de o Google abrir o microfone, e quem falava na hora perdia o
  começo da frase. Agora aparece "Abrindo o microfone…" e, com ele aberto, "Ouvindo". Em Configurações > Voz há um bipe para
  essa hora, que vem desligado (o microfone já está aberto e ouve o próprio bipe: só no carro dá para saber se atrapalha).
- **"Não entendi. Pode repetir?" toca gravado,** sem 1 a 2 s gerando a voz.
- **A tela principal ouve como a janelinha:** pede para repetir (até 2 vezes; se ninguém falou, 1), usa o que apareceu no meio
  quando o Google não fecha a frase, e anota no registro quanto o microfone levou para abrir.
- Com o modo live ligado, a janelinha não diz mais "Não ouvi. Pode falar." no fim de toda conversa.
- **O Claude responde com o esforço baixo,** o indicado para quem espera a resposta na hora (sem dizer nada, ele trabalha no
  médio). Se o modelo escolhido em Configurações não aceitar, o app segue sem isso.

## Versão 126: o modo voz pede para repetir em vez de fechar

Registro do Wesley de 21/12 ("falo as coisas e ele fecha, falo e não entende"): 18 tentativas pela janelinha, 9 voltaram
"não entendeu" do reconhecimento do Google, e com o modo live desligado a janelinha fechava na hora. Às 18:38 o começo da
frase se perdeu ("na br-364 na data de hoje"); "imagens da garagem" foi para o Claude, que disse não ter câmera.
- **Não entendeu: pede para repetir.** "Não entendi. Pode repetir?" e ouve de novo, até 2 vezes; ninguém falou: "Não ouvi. Pode
  falar.", 1 vez. Só depois se despede. Vale com o modo live desligado (com ele ligado, continua como antes).
- **O que apareceu no meio vale.** Quando o Google não fecha a frase (não entendeu ou voltou sem texto), o que ele já tinha
  mostrado na janelinha enquanto você falava segue como pedido.
- **Pausas:** o pedido ao reconhecedor espera 1,5 s de silêncio para encerrar a vez (o Google pode não seguir).
- **O microfone no registro:** a cada vez de ouvir, quanto levou para ficar pronto, se você já estava falando quando ele abriu
  (o começo se perde) e o pico do volume da voz. Não há como aumentar o ganho do microfone pelo app (o reconhecimento é o do
  Google, e a central não deixa mexer); a "Sensibilidade" de Configurações é a do filtro para interromper a voz do Jarvis.
- **A câmera por mais frases:** "imagens/imagem/vídeo da garagem", "câmera do portão", "mostra o portão", "ver o portão",
  "abre a câmera" ("liga a câmera de ré" continua sendo a do carro), e o Claude ganhou a ferramenta camera_da_garagem.

## Versão 125: a câmera abre sozinha com o portão, e o Tailscale liga sozinho

Pedidos do Wesley em 20/12, depois de a câmera funcionar pela ponte na Starlink e no 4G do carro.
- **Acionou o portão pelo carro, a câmera da garagem abre sozinha** (voz, tela, sinal de luz, de longe com o PIN; a qualquer
  distância), para ver se há alguém ou alguma coisa perto do portão. Aberta assim, fecha sozinha em 90 s se ninguém mexer
  nela (um toque na janelinha a deixa aberta); outro acionamento recomeça o prazo. De ré ela não abre por cima da câmera de
  ré: espera sair da ré (até 30 s). Configurações > Câmera da garagem: "Abrir a câmera sozinha quando o portão for acionado
  pelo carro" (ligada).
- **O Tailscale liga sozinho no carro:** o app pede ao Tailscale para conectar (o pedido com.tailscale.ipn.CONNECT_VPN, o
  mesmo do Tasker) quando o carro liga e quando o app abre, e confere de novo 45 s depois. Ao abrir a câmera com a VPN
  desligada, liga o Tailscale e espera até 6 s por ele antes de tentar a ponte ("Ligando o Tailscale…"). Opção em
  Configurações > Câmera da garagem.
- **O Tailscale liga sozinho no Fire Stick (Casa na TV):** quando o aparelho liga, depois de atualizar e a cada minuto, se o
  endereço 100.x sumiu. Botão novo "Ligar o Tailscale" na tela.

## Versão 124: a ponte da câmera no Fire Stick (app Casa na TV)

Teste do Wesley em 20/12: a câmera abria em casa e pelo 4G, mas não na Starlink. A Starlink dá à rede dela a mesma faixa da
de casa (192.168.1.x): no carro ligado a ela, o 192.168.1.2 era procurado na rede da Starlink ("No route to host" em 1,5 s),
e o Tailscale não leva para casa uma faixa que coincide com a rede onde o aparelho está (nem com a rota só da câmera, /32).
- **App novo, Casa na TV (CasaNaTV.apk), para o Fire Stick de casa:** a ponte da câmera. Escuta na porta 8554 e repassa cada
  conexão para a câmera na rede de casa. O carro chega nela pelo endereço 100.x do Fire Stick no Tailscale, que nunca coincide
  com a rede onde o carro está. Só aceita quem vem do Tailscale, da rede de casa ou do próprio aparelho, e só leva para a
  câmera configurada. Fica ligada sozinha (liga com o Fire Stick e depois de atualizar) e segura o Wi-Fi acordado só enquanto
  há vídeo passando. A tela mostra se a ponte está ligada, o endereço para pôr no carro, se a câmera responde e os últimos
  acontecimentos; o IP da câmera pode ser trocado lá.
- **No carro, Configurações > Câmera da garagem > Ponte no Fire Stick:** o endereço 100.x que o Casa na TV mostra. Ao abrir a
  câmera, o app confere a câmera direto e a ponte ao mesmo tempo: o direto tem a preferência (1,5 s); sem ele, vai pela ponte.
- O registro diz como cada caminho respondeu (ex.: "direto 192.168.1.2:554: EHOSTUNREACH (No route to host) (1500 ms); ponte
  100.x:8554: respondeu em 300 ms") e por onde a imagem veio.

## Versão 123: a câmera só pelo ExoPlayer

Teste do Wesley em 20/12: a imagem da câmera veio pelo ExoPlayer, e a LibVLC não abriu.
- A LibVLC saiu do app; o vídeo é só pelo ExoPlayer (Media3, RTSP por TCP). O app ficou menor.
- Sem imagem em 10 s, tenta mais uma vez antes de dizer "Não consegui abrir o vídeo da câmera".
- A imagem que cai (o Wi-Fi piscou) reconecta sozinha, até 3 vezes seguidas, conferindo antes se a câmera responde: fora do
  alcance de casa, "Câmera disponível só no Wi-Fi de casa" e fecha.
- O registro diz o formato e o tamanho da imagem que chegou (ex.: hevc 640x360), sem o login e a senha.

## Versão 122: a câmera da garagem numa janelinha

Pedido do Wesley em 20/12: a imagem ao vivo da câmera da garagem (iCSee X6E-WEQ) numa janelinha por cima dos outros apps.
- Abre pelo botão "Câmera da garagem" da tela principal (embaixo dos botões do portão), pelo "Salvar e testar a câmera" das
  Configurações e pela voz ("câmera da garagem", "mostra a garagem").
- Em Configurações, seção "Câmera da garagem": o IP (padrão 192.168.1.2), o login e a senha, digitados no aparelho. Nada
  disso vai para o código, para o GitHub ou para o registro (a senha nem volta para o campo depois de salva).
- O mesmo endereço que abre no VLC, com stream=1 (a imagem leve). Primeiro o Media3 (RTSP por TCP, sem som); se ele der erro
  ou não mostrar imagem em 8 s, a LibVLC. O registro diz qual dos dois abriu.
- A câmera tem 5 s para responder; sem resposta: "Câmera disponível só no Wi-Fi de casa", e a janelinha fecha. Fora de casa,
  ela responde por uma VPN de casa (o mesmo IP); com a VPN ligada e sem resposta, a frase diz isso.
- O vídeo só roda com a janelinha aberta; ao fechar (o X), o player é liberado na hora. De ré a janelinha some e volta ao
  sair da ré; se o carro desligar com ela aberta, fecha.
- "Abrir portão" na janelinha: o mesmo comando do Abrir da tela principal (a mesma regra de distância de casa), com o mesmo
  toque duplo. A janelinha pode ser arrastada pelo título.
- O app ficou maior (a LibVLC).

## Versão 121: o sinal de luz pronto logo que o sistema liga

Pedido do Wesley em 19/12: "depois que o app liga e eu dou sinal de luz, demora para aceitar".
- Com a central recém-ligada, a primeira leitura do carro vem em 5 s (eram 20 s, e até ela os dois sinais não eram vistos), e
  a completa, com o hodômetro, logo depois.
- O aviso do sistema de que o carro ligou já liga o vigia dos dois sinais, e ele vê o carro ligando em até 1 s (eram 3 s).
- Logo depois de ligar, sem GPS ainda, a posição guardada de casa (o carro parado desde ela) é conferida na hora, com uma
  leitura do hodômetro, e o portão abre (antes esperava a leitura completa do vigia).
- Falhas seguidas ao ver a luz alta (o ajudante ainda abrindo) esperam 5, 10, 15 s até no máximo 1 minuto; antes, 3 falhas
  deixavam os sinais 5 minutos sem ser vistos.

## Versão 120: o registro de 18/12

- **Abre, entra e fecha:** depois de acionar o portão, outro par de sinais espera 10 s (eram 30 s). No registro das 13:23, o
  "fecha" 24 s depois de abrir foi recusado.
- **O pedido do resumo ao Jarvis do trabalho guardado para a parada em P fica gravado:** o app atualizado no caminho (07:13)
  recomeçou e esqueceu o pedido, e na parada em P (07:18) nada foi pedido.
- **Resposta do Jarvis do trabalho ignorada por vir sem o número:** o registro agora diz que identificação a notificação trouxe
  (o telefone de outra conversa, só o "@lid" novo do WhatsApp ou nada), sem os números, para descobrir o motivo.

## Versão 119: o portão de volta à regra simples do sinal de luz

Pedido do Wesley em 18/12: "2 toques na luz a menos de 200 metros de casa, ele abre o portão e fecha".
- **Dois sinais de luz alta a até 200 m de casa acionam o portão, como o controle**, sem outra condição. As condições da 116
  (chegando com a distância caindo, saindo só de ré ou parado em casa, até 15 km/h na frente, sem a velocidade nada) recusavam
  os sinais em silêncio. Continua: precisa de posição boa do GPS, e não aperta de novo em 30 s (o portão ainda anda).
- **Com uma pergunta no ar**, os dois sinais perto de casa acionam o portão e a pergunta sai (antes os sinais eram ignorados).
- **As perguntas de abrir por voz (chegando em casa e na ré) saem**, uma vez; dá para religar em Configurações > Portão. O aviso
  de portão aberto ao sair continua.

## Versão 118: o que tinha ficado pela metade

- **Dois sinais de luz longe de casa, andando, chamam a janelinha de voz** (como os dois toques no mudo), não a tela cheia por
  cima do Waze; parado, a tela cheia como antes (USO-01).
- **Cancelou depois de uma ação** (o portão, por exemplo): a tela ou o aviso curto dizem o que foi feito (USO-10).
- **PIN do portão guardado com PBKDF2** (120 mil voltas); o PIN já cadastrado vale e é trocado para o formato novo no primeiro
  acerto (SEG-03).
- **Celular:** o cartão "O carro" não conta como travado ou fechado o que não veio; o widget pede para entrar quando a conta
  saiu, e o largo também mostra "atualizando" e "sem conexão"; as viagens e a configuração são lidas a cada 5 minutos e a cada
  hora, não a cada 20 s (CEL-01, CEL-07, CEL-10, CEL-18).
- **Por dentro:** o vigia e o próprio CarLink não reabrem o ajudante no meio de um comando (EST-02); o agendamento não mexe em
  nada com o serviço vivo e o carro desligado (EST-01); mais falhas anotadas no registro (EST-06); a música enquanto o Jarvis
  ouve num lugar só para a tela e a janelinha (COD-11); as listas do mapa juntadas fora da linha da tela (EST-05); testes do
  PATCH, do banco lento, dos avisos que não repetem e do PIN novo.
- **Ficaram de fora, de propósito:** o trânsito da TomTom continua só na memória (regra da TomTom, EST-11); o mapa de limites
  sem assinatura própria (a conferência viria do mesmo lugar que o arquivo, SEG-05); e as reorganizações grandes do código
  (o portão fora do Brain, as cores e datas num lugar só, COD-10, COD-12 e COD-18), que ficam para depois do registro do carro
  e da terceira auditoria, para não mexer no portão sem necessidade.

## Versão 117: os problemas baixos da segunda auditoria

**O que você nota**
- **PIN do portão mais forte:** o bloqueio por PIN errado cresce (5 min, 15 min, 1 h, 24 h), não zera até acertar e não encurta
  mudando a hora do carro; o PIN novo tem de 6 a 8 números (o de 4 já cadastrado continua valendo); o celular é avisado.
- **Os números do Jarvis do trabalho e do registro** só mudam com o PIN (também pelo texto e pelo arquivo), e o celular avisa.
- **Trocar ou desconectar o celular** nas Configurações pede o PIN, e antes de desconectar o carro avisa o celular.
- **Posição falsa** (app de "GPS falso") não vale para o portão nem para o vigia de casa, e o celular é avisado.
- **"Pode fechar" depois de "Quer que eu feche?"** vai para o Claude (antes era despedida e o portão não fechava).
- **Sem a voz baixada**, a tela avisa e mostra a resposta escrita (antes ficava mudo sem avisar).
- **Levado ao painel de instrumentos pelo Electro**, o Jarvis segue a trava do P.
- **Tela principal sem a casa salva:** os botões do portão ficam travados e o "Liberar de longe" aparece (a mesma regra da voz).
- **Com o carro desligado**, a partida é vista em até 5 s mesmo sem o aviso do sistema; o comando do ar espera até 30 s.
- **Celular:** a frase grande não diz "Rodando" com leitura velha; a tela não é refeita inteira a cada 20 s; sem internet o
  erro diz "sem internet" (não "endereço errado"); entrar com a internet caindo no meio funciona; perto de casa (500 m) nem
  a rua nem a posição vão para a nuvem, e a distância de casa vai arredondada; o desligar não apaga mais a autonomia e a
  revisão no celular.

**Por dentro**
- No GitHub, a senha da chave nova fica num passo separado, que só assina e publica (os testes e o Gradle rodam sem ela); o
  apksigner tem versão fixa; a publicação e a voz só saem da main, e a voz só se o SHA-256 for o que os apps conferem.
- Os prazos entre o app e o ajudante usam o relógio desde que a central ligou, e o prazo vale em cada chamada do comando.
- O registro não copia o texto das linhas para o logcat da central no APK de verdade.
- A voz que não confere espera cada vez mais para baixar de novo (no máximo 3 downloads inteiros por dia).
- As imagens dos testes de tela saem de uma versão do Android só; a linha de base do lint que faltar reprova a verificação.

## Versão 116: portão e direção (segunda auditoria)

- **Portão pelo sinal de luz só chegando ou saindo de verdade (USO2-01):** chegando é a distância caindo agora (antes, passando
  em frente de casa, continuava "chegando" depois de passar), e bem na frente do portão só até 15 km/h; saindo é de ré ou
  parado em casa há até 2 minutos (o "ligado há 5 minutos" saiu). Sem a velocidade do carro, só de ré.
- **O aviso "O portão pode ter ficado aberto" não some mais** depois de um comando ao sair: o sensor é conferido de novo uns
  3 minutos depois, e o aviso vem se o portão não estiver fechado.
- **Dois sinais logo depois de abrir pela voz, pela tela ou pelo "sim" não apertam o portão de novo (USO2-02)**, e o comando do
  sinal de luz sem confirmação da Tuya conta como comando.
- **A ré segura as janelas do Jarvis até outra marcha ser lida (USO2-04)**; sem a velocidade, o "sim" pela luz alta não vale e a
  saída de casa conta o carro como andando (o pedido ao Jarvis do trabalho não abre o WhatsApp no trajeto).
- **Importar por arquivo também pede o PIN para mudar a casa e o raio do portão (SEG2-01).**
- **Celular:** com o relógio da central fora, os avisos "ficou aberto" e "Mudança no portão" não se repetem mais (CEL2-01).

## Versões 114 e 115: o recado por voz para o Jarvis da empresa

- **114:** "manda mensagem pro meu Jarvis da empresa", "do serviço" ou "mandar para o meu Jarvis" vão direto para o Jarvis do
  trabalho, como o botão do menu (antes só "pro Jarvis do trabalho" ia direto). Sem o recado, o app pergunta o que mandar.
  Na tela principal, a música pausa já no toque para falar.
- **115 (segunda auditoria, USO2-03):** na 114, depois de "O que você quer mandar?", qualquer fala nos 60 s seguintes virava
  recado, mesmo depois de a conversa acabar ("abre o portão" ia para o Jarvis do trabalho e o portão não mexia). Agora:
  - o recado pendente acaba com a conversa (despedida, toque, silêncio, outra conversa) e vale no máximo 45 s;
  - um comando do carro ou da casa (portão, luz, janela, ar, porta-malas, música, rota, protocolo) segue como comando;
  - o recado é repetido antes de sair ("Vou mandar para o Jarvis do trabalho: ... Pode mandar?") e só vai com um sim.

## Versões 109 a 113: o que faltava da auditoria

Pedido do Wesley em 17/12: "pode seguir conforme falou aí, e me avisa no final para atualizar uma única vez".

**O que você nota**
- **Aviso no celular quando a casa, o raio ou o PIN do portão mudam no carro** ("se não foi você, confira as Configurações").
- **Atualizações bem menores:** a voz saiu de dentro do APK (o do carro passou de 109 para uns 37 MB). O app usa a voz que já
  está no aparelho; numa instalação do zero, baixa uma vez de uma release fixa do repositório ("voz-pt-br-3"), conferindo o
  SHA-256, e continua de onde parou se a internet cair.
- **A velocidade e a marcha não congelam mais enquanto o ar ou as janelas são comandados:** os comandos rodam numa linha
  própria no ajudante, e só cada chamada ao carro passa pela linha do carro.
- **Aba Estrada mais leve:** a linha de cima e os cartões são gravados uma vez por leitura; a cada quadro vai só a visão do carro.
  No modo Mapa, a vista é montada fora da linha da tela e as ruas são desenhadas numa passada só.
- **TomTom:** o trânsito é baixado só dos pedaços no caminho à frente.
- **Botões do pop-up da Estrada maiores** (68 dp).
- **Tela principal:** o texto aparece enquanto você fala, e na conversa que continua sozinha "tchau" ou "valeu" encerram.

**Por dentro**
- A trava do portão (quando pode acionar, o liberar de longe com PIN) num arquivo próprio (Portao.kt), testada caso a caso.
- As configurações separadas em ajustes, chaves (ConfigSegredos.kt) e estado (ConfigEstado.kt); as migrações rodam uma vez só.
- As regras da conversa (despedida, "fechar" sozinho) num lugar só para a tela e a janelinha (Conversa.kt).
- Mais erros que sumiam em silêncio agora vão para o registro.
- Menos repetição: cores, o anel da bateria do celular e um cliente de internet só.
- Ferramentas atualizadas (AGP 8.7.3, Gradle 8.9, compileSdk 35, AndroidX), Gradle Wrapper no repositório, testes do portão
  num arquivo próprio e as telas dos testes também como artefato.

## Versão 108: a chave nova de assinatura

- Os dois apps passam a ser assinados com a chave nova, por rotação a partir da antiga (a que ficou pública no repositório):
  instalam por cima da versão 107 sem perder as configurações, e daqui em diante um APK feito só com a chave antiga não instala
  mais por cima. O Wesley colocou o segredo `ASSINATURA_SENHA` no GitHub em 17/12.
- As notas de cada versão dizem qual chave assinou os APKs, conferido no próprio APK.

## Versão 107: as correções da auditoria (segunda parte)

Pedido do Wesley em 17/12: "pode fazer todas as melhorias e versões necessárias sem eu pedir de novo". Esta versão fecha as
correções da auditoria completa dos dois apps (74 achados); o relatório "Correções da auditoria" diz o que foi feito em cada um.

**No celular**
- "Travado" só aparece com as travas realmente lidas; sem leitura delas, o app diz "janelas e porta-malas fechados; travas sem leitura".
- As horas vêm do relógio do servidor (Firebase): a central com o relógio errado não bagunça mais "desligado às", as viagens e o widget.
  Sem a hora exata de desligar, aparece "desligado antes das...".
- Avisos sem repetir (cada aviso fica guardado por 3 dias); o aviso de "ficou aberto" some quando fecha ou liga o carro; aviso suave
  quando o carro está "ligado" sem notícias há 10 minutos.
- Widget mais honesto: "leitura às HH:mm", a temperatura só com leitura de menos de 1 hora, "sem conexão agora" quando não consegue ler.
- Cartões na tela quando as notificações estão desligadas, quando a economia de bateria pode atrasar os avisos e quando as regras do
  banco do Firebase estão abertas.
- O Firebase renova o login sozinho quando ele vence e só aceita endereços do próprio Firebase. Em casa, a posição não vai para a nuvem.
- Mapa: a atribuição do OpenStreetMap e o cache limitado a 300 pedaços.

**Privacidade e voz no carro**
- Conversas em grupo do WhatsApp nunca são tratadas como o Jarvis do trabalho.
- Outros apps da central não conseguem abrir o Jarvis já ouvindo nem religar o serviço (só o próprio app e o ADB).
- A posição de casa vai com menos precisão para fora (rota); o registro esconde senhas, coordenadas, telefones e endereços.
- Só as regiões conhecidas da Tuya são aceitas.

**Estabilidade no carro**
- Cada pedido ao carro leva um prazo: um comando que ficou na fila depois de o app desistir não é mais executado (antes o ar ou a
  janela podiam mudar "do nada" depois de o Jarvis dizer que o carro demorou). O ajudante não é reaberto no meio de um comando.
- Com o carro desligado há mais de 2 minutos, o app lê o carro a cada 15 s (e não a cada 5 s) e não carrega a voz; o agendamento de
  15 minutos não acorda tudo com o carro desligado.
- Erros que antes sumiam em silêncio ficam no registro (no máximo uma vez a cada 10 minutos por parte).
- A aba Estrada redesenha a 20 quadros por segundo (eram 30) e sem criar objetos novos a cada quadro.
- A abertura não carrega a voz na partida: fala a frase gravada ("Sistemas online."), ou fica sem a fala até a frase ser gravada.
- A captura de diagnóstico do ACC vem desligada (liga em Configurações para investigar); o registro mostra os KB baixados do mapa.

**Por dentro (código e publicação)**
- A trava do portão ("posso acionar?") virou uma função testada caso a caso; a assinatura da Tuya tem teste com valor conhecido;
  o Firebase tem testes próprios (login, 401, região, todos os campos).
- Os testes rodam como Android 10 (a central) e como Android 14; o lint tem regras e linha de base nos três módulos.
- O histórico das versões saiu do LEIA-ME e veio para este arquivo.
- **Chave nova de assinatura:** com o segredo `ASSINATURA_SENHA` no GitHub (veja "Como compilar e testar" no LEIA-ME), as versões
  passam a ser assinadas com uma chave nova, por rotação: instalam por cima da atual sem perder nada, e um APK feito só com a chave
  antiga (que ficou pública) deixa de instalar por cima.

## Versão 106: portão, câmera de ré e publicação (auditoria, primeira parte)

- **Portão pelo sinal de luz alta só na hora certa:** chegando devagar (até 30 km/h), saindo de ré ou logo depois de ligar em casa.
  Passando rápido pela rua de casa, não aciona. Sem posição boa perto de casa, avisa que o portão ficou travado.
- **Sim pelo sinal de luz:** só um sinal curto, até 20 s depois da pergunta, e só nas perguntas do portão e de casa.
- **Câmera de ré livre:** a abertura some na ré ou sem leitura nova; a bolinha e o cartão do Jarvis somem com a ré engatada.
- **Painel só em P**, com leitura nova; fecha sozinho se a marcha sair do P.
- **Sem a casa salva, o portão fica travado** (antes ficava liberado de qualquer distância), a não ser liberado de longe com o PIN.
- Com PIN cadastrado, mudar a casa, o raio ou o PIN pede o PIN (3 erros bloqueiam por 5 minutos). Colar a configuração não muda a
  área do portão, e a área de transferência é limpa depois de colar.
- Depois de pesquisar na internet, o Claude não aciona nada no carro nem em casa na mesma resposta.
- Perguntas de chegada e saída de casa separadas, e não logo depois de um comando seu.
- "Pela BYD" na autonomia do tanque baixo; "(est.)" quando a autonomia é estimada; calibrar os pneus não vira "vazamento".
- **Publicação:** os testes rodam antes de publicar (teste falhando não publica); a voz embutida com versão e hash fixos; o mapa de
  velocidades só da main e conferido antes de subir; ações do GitHub fixadas; notas da versão com o SHA-256 dos APKs.

## Novidades da versão 105: o widget do celular refeito

- **Mais informação e o espaço bem usado.** No tamanho 4x2 (ou 6x2): a frase principal, os anéis da bateria e do tanque
  com os km de cada um, e quatro linhas: onde o carro está (em casa ou a quantos km, com a rua), ligado ou desligado
  (com a hora), a autonomia total e os pneus (de quantos a quantos psi; o pneu baixo aparece em amarelo).
- **Outros tamanhos.** Aumentando para 3 fileiras, aparecem também a temperatura lá fora, os km da semana e a próxima
  revisão. Numa fileira só: os anéis, a frase e a autonomia. Pequeno (2x1): a frase, a bateria e o tanque.
- **Botão de atualizar.** Lê o carro na hora (mostra "atualizando"); no canto, a hora em que o celular leu o carro.
- Carregando, aparece "carregando" embaixo do anel da bateria. O carro "ligado" sem notícias há 3 minutos ou mais
  não aparece como rodando: o widget mostra desde quando não tem notícias.
- Correção: "Desligado ontem às 18:32" (antes saía "Desligado às ontem às 18:32" no app).

## Novidades da versão 104: o app do celular refeito

Pedido do Wesley em 16/12: "repense o app do celular, mude o layout e coloque mais informações úteis, para ser um app utilizável mesmo".

- **A tela nova, de cima para baixo:** a frase do que importa (tudo certo, ou o que ficou aberto: janela, porta-malas, capô, pneu baixo) e a bateria e o tanque em dois anéis, com os km de cada um e a autonomia total; o mapinha de onde o carro está (satélite com os nomes das ruas, pelo TomTom: o carro passa a chave ao celular pelo Firebase, e as imagens ficam só na memória; sem a chave, o mapa aberto escurecido), o nome da rua, a que distância de casa ele está, e os botões de abrir no mapa e de ir até o carro; o carro, com as janelas, as portas, as travas e os pneus desenhados no lugar deles; as últimas viagens (quando, km, tempo, % no elétrico, litros); a economia (o placar), os km da semana e do mês e o consumo real; e os detalhes (hodômetro, temperatura lá fora, ar, a próxima revisão).
- **Honesto com o carro desligado:** a leitura da hora de desligar é feita com você ainda dentro do carro, antes de travar. Então as travas e as portas só valem numa leitura de depois (com a central acordada, carregando); senão a tela diz "sem leitura depois de desligar". Janelas, porta-malas e capô valem sempre.
- **Avisos no celular, mesmo com o app fechado:** a cada 15 minutos o celular olha o carro e avisa uma vez se ele ficou desligado com janela, porta-malas ou capô aberto (ou destravado, quando dá para saber), e se um pneu está com o alerta do carro (uma vez por dia). No Android 13 ou mais novo, o app pede a permissão de avisos.
- **Widget da tela inicial:** a frase do que importa, a bateria, o tanque, a autonomia e de quando é a leitura. Toque abre o app.
- **O carro manda mais:** o nome do lugar, a distância até a casa (a casa em si não sai do carro), se está carregando, o consumo real, os km da semana e do mês, a próxima revisão e as últimas 10 viagens.

## Novidades da versão 103

- **O portão no sinal de luz.** Com o carro a até 200 m de casa, dois sinais de luz alta seguidos acionam o portão como o controle, sem perguntar, e a janelinha fala "Portão acionado". O mesmo toque abre ou fecha, como no controle; quem decide é você, olhando o portão (o sensor erra quando o portão é mexido pelo controle, então ele não recusa por causa do sensor). Mais longe que 200 m, os dois sinais seguem abrindo o Jarvis, e o portão fica travado como o botão. Um sinal só (piscar para alguém na esquina) não aciona nada.
- **As perguntas da ré e do D saíram.** Saindo, ele ficava uns 10 segundos no meio da rua esperando a pergunta do D; agora fecha com os dois sinais ainda de ré, depois de passar do portão. As duas perguntas ficam desligadas e podem ser religadas em Configurações > Portão. O portão por voz, a pergunta da chegada e o aviso de portão aberto ao sair continuam.

## Novidades da versão 102

- **O endereço do banco como for colado.** Em 16/12 o Wesley colou o endereço do Firebase e os dois apps recusaram, então nem deu para testar. Agora vale o endereço do banco de qualquer jeito (com ou sem https, com barra, espaço ou letra maiúscula), o link da página do banco no console do Firebase e até só o nome do projeto: o app monta o endereço certo e mostra no campo. Se o banco morar em outra região, a primeira resposta dele indica o endereço certo, e ele fica guardado.
- **O Conectar testa de verdade.** No carro, o Conectar entra no Firebase e já grava o estado do carro no banco; no celular, o Entrar entra e já lê o banco. Se o endereço estiver errado, a mensagem diz isso (e o celular volta para a tela de entrar).

## Novidades da versão 101: o app do celular

Pedido do Wesley em 15/12: um app no celular (Android) para ver o carro, ligado ao Jarvis da central.

- **Jarvis Celular.** Um app novo, baixado pelo link https://github.com/wesleykostela-byte/Casa/releases/latest/download/JarvisCelular.apk (sai junto com cada versão). Mostra se o carro está ligado ou desde quando está desligado; a bateria, o tanque e a autonomia; se as portas estão travadas e se ficou janela, porta, porta-malas ou capô aberto; os pneus em psi (o com alerta em âmbar); onde o carro está, com "Ver no mapa" e "Ir até o carro" (pelo Waze); a viagem e o placar da economia. Atualiza a cada 20 segundos com o app aberto e guarda o último estado para aparecer na hora.
- **Como o carro manda.** Pelo Firebase do próprio Wesley (Realtime Database, plano grátis): com o carro ligado, a cada minuto; ao desligar, na hora (a BYD fecha o app uns 2 segundos depois, então às vezes vale o do último minuto); desligado com a central acordada (carregando na tomada), a cada 10 minutos se a bateria mudou. Com o carro desligado, o celular mostra o último estado com a hora.
- **Para ligar.** No console do Firebase: um projeto, um Realtime Database no modo bloqueado com as regras abaixo, o login por e-mail e senha ativado em Authentication e um usuário. No Jarvis da central (Configurações > App do celular) e no Jarvis Celular: o endereço do banco, a chave de API da Web, o e-mail e a senha, e Conectar/Entrar. A senha não fica guardada em lugar nenhum (só o "refresh token", no aparelho), e nada disso vai para o GitHub ou para o registro.
- **As regras do banco** (cada usuário só lê e escreve na parte dele):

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

- Comandos pelo celular (abrir janela, ligar o ar) ficam para uma próxima fase, com PIN.

## Novidades da versão 100 (o Mark 100)

O Wesley escolheu em 15/12 o que entra no Mark 100. A numeração pulou de 97 para 100 (o arquivo `versao-salto.txt` soma 2 ao número da compilação); daqui em diante segue 101, 102...

- **A abertura.** Quando o carro liga, o Jarvis aparece sozinho por cima da tela por uns 3 segundos: um mostrador de 60 traços se acende, a bolinha nasce no meio com um clarão, e entram o nome, o "Mark" da versão e "sistemas online", que também é falado. Depois some e a tela de antes continua. A abertura da BYD continua igual. Só na partida de verdade (não quando a central reabre o app com o carro ligado), no máximo uma vez a cada 20 minutos, e só parado em P: se a marcha sair do P (a ré logo depois de ligar), ela some na hora, para não cobrir a câmera. Dá para desligar e para ver na hora em Configurações > Carro ("Ver a abertura agora").
- **A conversa com a bolinha.** A janelinha de voz ganhou uma bolinha de luz à esquerda, como no vídeo: ouvindo, ela cresce e solta ondas com a sua voz, e o que você fala vai aparecendo escrito; pensando, um cometa dá voltas num anel em volta dela; falando, ela pulsa. O título diz "Ouvindo", "Pensando..." e "Falando". A conversa continua como antes: ela volta a ouvir sozinha depois de responder, começa a falar assim que a primeira frase chega, e dois toques no mudo enquanto ela fala cortam a fala e ela já ouve.
- **Protocolos por voz.** "Jarvis, protocolo viagem" abre o Waze (com a rota, se você disser o destino: "protocolo viagem para Cuiabá"), põe o pop-up da Estrada por cima, liga a vista do mapa, toca a música e diz o tanque, a bateria, a autonomia e os pneus. "Protocolo cidade" volta para a janelinha pequena e a vista do carro, toca a música e diz quanto dá no elétrico. "Protocolo casa" abre a rota para casa e diz se dá para chegar sem abastecer. A frase com "protocolo" é resolvida no próprio carro, sem esperar o Claude; "ativa o modo viagem" também funciona, pelo Claude.
- **Placar da economia.** Quanto o King economizou em reais, comparado com um sedã só a gasolina rodando os mesmos km: hoje, nos últimos 7 dias e no mês. Aparece como um cartão na aba Viagem, no resumo da semana e pela voz ("quanto eu economizei?"). O sedã é o Corolla 2.0 com gasolina no Inmetro (13 km/l), e dá para trocar em Configurações. O King conta a gasolina gasta e, com o preço do kWh preenchido em Configurações, a energia da tomada (a bateria gasta andando, com 10% a mais das perdas do carregador). Precisa do preço do litro.
- **Posto no caminho.** Andando, quando a autonomia não chega com folga até o destino (a rota aberta pelo Jarvis ou, sem ela, a casa), o Jarvis avisa sozinho e diz o próximo posto na rota e o último que dá para alcançar com folga, e pergunta se coloca o próximo no Waze. A rota vem do mesmo serviço de rotas da casa; os postos, da busca do TomTom ao longo da rota (com a chave que já está em Configurações), com até 5 minutos de desvio. Sem a chave, ele oferece mostrar os postos perto no Waze. Avisa uma vez no limite e outra se passar a não dar; abastecendo, zera.
- **Pneu perdendo pressão aos poucos.** Pelas leituras dos pneus dos últimos 7 dias, um pneu que cai sozinho (e não junto com os outros, como no tempo frio) é avisado por voz uns 40 segundos depois de ligar o carro, no máximo uma vez por dia, antes do alerta do carro.
- **O painel de instrumentos** ainda não funciona com a janela por cima (o botão muda, mas nada aparece). Esperando o registro do teste.

## Novidades da versão 97

Pelo teste do Wesley em 15/12 com a v96: o mapa ficou bom; faltava a pressão dos pneus nessa tela.

- **Os pneus no mapa.** Um cartão em cima, na direita do mapa, mostra o carro visto de cima com a pressão de cada pneu do lado dele, em psi. Um pneu com alerta fica em âmbar, e embaixo aparece qual é. Sem a leitura dos pneus, o cartão não aparece. Os nomes das ruas ficam longe dele.
- **Menos memória com o mapa.** No teste, a memória do app subiu de 145 MB para 320 MB em 5 minutos com o mapa na tela. Agora o mapa é desenhado numa imagem só quando a vista muda (uma vez por segundo, andando); nos outros quadros vão só a imagem e o carro por cima, com as setas piscando. O registro anota a memória do app a cada 5 minutos com o mapa (Java, nativa e gráficos), para ver se ainda sobe.
- **Quem fecha o Jarvis à força.** A parte do retrato do sistema que mostra isso ficava de fora: o retrato era cortado em 14.000 letras e essa parte era a última. Agora ela vem em primeiro, e o retrato vai até 20.000 letras.

## Novidades da versão 96

Pelo teste do Wesley em 15/12 com a v95: o mapa da avenida funcionou, mas ele pediu um mapa 3D com as ruas por perto. O botão "painel" fazia o Jarvis reiniciar.

- **Mapa 3D com as ruas por perto.** O botão **Mapa** da aba Estrada agora mostra as ruas em volta do carro vistas de cima e de trás, girando com o carro, até uns 600 m à frente. Aparecem os nomes das ruas principais.
- **Uma faixa só do nosso lado,** com o carro no meio e do tamanho dela (pedido do Wesley). Numa mão dupla, a outra mão fica à esquerda, mais escura. Numa mão única, a faixa fica no meio da via.
- **Trânsito em todas as ruas que o TomTom conhece,** e não só na avenida: verde quando está livre, laranja quando está lento e vermelho quando está parado. Continuam o aviso da curva ("curva à direita em 300 m") e o da próxima mudança do trânsito ("lento em 400 m"), pela via em que o carro está, seguida pelo próprio mapa.
- **Pedaços de mapa em vez de consultas.** As ruas e o trânsito vêm em pedaços de uns 1,2 km do TomTom, com a mesma chave. A chave precisa do Map Display API e do Traffic API. As ruas são baixadas quando o carro chega numa área nova. O trânsito é baixado a cada 2 minutos (parado, a cada 4), só com o mapa na tela. O app baixa no máximo um lote a cada 10 segundos e para em 4.000 pedaços por dia e 150.000 por mês. Os pedaços ficam só na memória enquanto o app está aberto, porque as regras do TomTom não deixam guardar o mapa deles.
- **Saiu a consulta por trecho da v95.** Em 15/12, perto do fim de uma avenida, ela consultava o TomTom a cada segundo: foram de 6 para 166 consultas em pouco mais de um minuto.
- **Painel sem reiniciar (teste).** Na v95, a tela do painel abria como uma tela do Android no painel. Três segundos depois o carro tirava a tela de lá e um outro processo fechava o Jarvis à força. Agora a tela do painel é uma janela do Jarvis por cima da tela do painel, como o Electro faz, já no tamanho dele (1280×480).
- **Tirar do painel e voltar ao original,** de três jeitos: o botão **sair do painel** na aba Estrada; o botão **Tirar do painel** na barra de cima, que aparece em todas as abas enquanto o Jarvis está no painel; ou pela voz, "tira do painel". Pela voz também dá para mandar: "manda para o painel". Se foi o Electro que levou o Jarvis para o painel, tira pelo botão dele.
- **Quem fecha o Jarvis à força:** depois de um fechamento à força (o do painel ou o de quando o carro desliga), o registro guarda as linhas do sistema de todos os apps logo antes, para descobrir quem fez.

## Novidades da versão 95

O "mapa A" (ideia de um amigo do Wesley, escolhida em 15/12): a avenida à frente com o trânsito, sem rota.

- **Botão Carro/Mapa na aba Estrada,** embaixo na direita da visão. **Carro** é a visão de sempre (ACC, carro da frente, linhas e setas). **Mapa** mostra a avenida à frente em perspectiva, com as curvas de verdade e o nosso sedã embaixo. A escolha fica guardada.
- **O trânsito do nosso lado da via:** verde quando está livre, laranja quando está lento e vermelho quando está parado. A cor é calculada pela velocidade de agora em relação à velocidade de via livre, que vêm do TomTom. Onde o trânsito muda aparece o aviso, por exemplo "400 m: lento". Embaixo na esquerda fica a legenda, com a fonte do trânsito.
- **A próxima curva,** embaixo da velocidade: por exemplo, "curva à direita em 300 m".
- **A chave do TomTom fica só no aparelho:** cole a **Key** da sua conta (com o Traffic API) em Configurações, na seção "Trânsito no mapa (TomTom)". Ela não vai para o registro nem para o GitHub. Sem a chave, o mapa diz onde colar.
- **Poucas consultas:** o mapa só consulta o TomTom quando está na tela. Com o carro andando, consulta uma vez por minuto; parado, a cada 3 minutos. Também consulta antes disso se o carro virar numa rua ou chegar perto do fim da via conhecida. Cada vez são no máximo 4 consultas, para montar 1,5 km de via à frente na estrada ou 800 m na cidade. Para em 2.000 consultas por dia (o plano grátis dá 2.500). Sem internet, a via continua na tela, e depois de 5 minutos fica sem as cores.
- **O registro anota** se a chave está preenchida, se a aba está no carro ou no mapa e um resumo da via à frente (os trechos, o trânsito e quantas consultas o dia já teve), sem a chave e sem a posição.

## Novidades da versão 94

O painel de instrumentos (8,8 polegadas no King) é uma segunda tela do mesmo Android da central. Em 15/12 o botão flutuante do Electro levou o Jarvis para lá, mas com o desenho da central, espremido.

- **Uma tela própria para o painel.** Quando o Jarvis vai para o painel, ele mostra uma tela feita para lá, sem abas e sem cartões. Na esquerda ficam a velocidade e a plaquinha da máxima, no meio a visão do carro (estrada, carro da frente, linhas e setas) e na direita o ACC, a distância e a marcha. Em uma tela mais estreita, a visão ocupa tudo e os números ficam por cima. A tela se ajusta ao tamanho que a central der, porque a BYD não publica a resolução do painel.
- **O Jarvis manda a tela para o painel sozinho (teste).** A aba Estrada ganhou o botão **painel**, ao lado do "pop-up". Ele abre a tela do painel no painel de instrumentos, sem passar pelo Electro. Primeiro tenta pelo Android e, se a central recusar, pelo ADB da própria central. Com a tela aberta, o botão vira **sair do painel**.
- **O registro anota as telas da central:** o número, o nome, o tamanho em pixels e a densidade de cada uma, e em qual tela o Jarvis está. É assim que vamos saber o tamanho exato do painel.

## Novidades da versão 93

Pelo relato do Wesley em 15/12: saindo de casa, o Jarvis perguntou "quer que eu feche o portão?", o bom dia começou por cima e só deu para fechar com o sinal de luz alta.

- **O bom dia a 200 m de casa.** O carro ligado em casa só prepara a saída de casa. O bom dia, o tempo, o pedido do resumo ao Jarvis do trabalho e a pergunta da rota começam quando o carro está a 200 m de casa, com a ré e o portão para trás. Se ainda houver uma pergunta no ar ou o portão para fechar, espera mais um pouco. Vale até 20 minutos depois de ligar o carro (eram 10).
- **Uma pergunta do app não é mais cortada.** Enquanto a janelinha espera a resposta de uma pergunta (o portão, a rota), os avisos e as respostas do Jarvis do trabalho esperam. Eles são falados depois da resposta, por voz ou pelo sinal de luz, ou quando acaba o tempo da pergunta. Antes, um aviso que chegava parava de ouvir a resposta para falar por cima.

## Novidades da versão 92

Pelo teste do Wesley em 15/12 e pelas capturas de 14/12:

- **O carro da frente na mesma hora que o painel.** Na v91 o carro verde apareceu uma vez só, rápido e fora da hora do painel. O número que a central mais manda seguindo um carro é o 6, e a v91 o tratava como nenhum carro. Às 12h57 de 14/12, com o ACC em 115 e o carro a 77 km/h, era 6. Às 18h50, quando "o carrinho verde fica aceso", também era 6, e ele sumiu quando virou 2. Agora:
  - 6 é carro com a faixa verde, como o 5;
  - 1 é carro sem faixa, como diz a própria central;
  - só o 2 é nenhum carro, e o carro preto da v90 continua fora.
- **O carro da frente mais fácil de ver:** mais perto (a faixa verde termina a 8 m depois das barras, eram 20), um quarto maior e com um contorno claro, para não sumir em cima da faixa verde. Ele também fica meio segundo a mais na tela quando o número pisca entre um carro e nenhum de uma leitura para a outra.
- **"Fechar" e depois "portão".** Com uma pausa depois do "fechar", a janelinha entendia "fechar" sozinho como despedida e encerrava. Agora ela mostra "Fechar o quê?" e ouve mais uma vez: "portão" vira "fechar portão". Se ninguém falar mais nada, aí ela encerra. "Pode fechar", "fecha a janelinha" e "tchau" continuam encerrando na hora.

## Novidades da versão 91

Pelo registro de 14/12, 19h09, e pelas anotações do Wesley dirigindo (18h40 às 19h00):

- **O carro da frente como o painel.** A central manda 5 para a faixa verde (distância segura), 4 para a laranja e 3 para a vermelha (muito perto). A tela agora mostra o carrinho verde com a faixa no chão nessa cor, com o ACC ligado ou não. Os outros números (1, 2 e 6) são o painel sem carro. A v90 tratava o 2 como "perto", e por isso aparecia o carro preto sem ninguém na frente. O texto "carro à frente" saiu.
- **As linhas da faixa como o painel:** verdes quando a câmera vê a linha, apagadas quando não vê, e em âmbar quando o carro está cruzando (como às 18h51, com o volante vibrando).
- **A seta de um toque** (a que pisca três vezes) agora pisca na tela. Ela só chega pelo sinal do pisca, que a v90 não olhava.
- **O ponto cego** não aparece em nenhum sinal que o app consegue ler: nada mudou às 18h40 nem às 18h42, e a central só informa se ele está ligado ou com defeito.
- **O consumo pelos litros da bomba.** Em 14/12 o tanque foi de 27% a 100% com 32,54 L. Pelo ponteiro, com 0,48 L por ponto, seriam 35 L. Na média são 0,446 L por ponto, e abaixo do cheio uns 0,40 L. Depois de encher, o ponteiro fica parado em cima enquanto o carro gasta uns 4,4 L. A conta agora:
  - deixa de fora o trecho com o tanque cheio (98% ou mais), que fazia o número começar alto (24 km/l de manhã, 15 à tarde);
  - usa os litros por ponto medidos na bomba. Pela bomba, a viagem de 14/12 fez uns 15 km/l só na gasolina e quase 17 contando a bateria.
- **"Jarvis, abasteci 32,54 litros"**: falar os litros depois de encher o tanque ajusta a conta, com a média dos três últimos abastecimentos de cheio a cheio. Se falar antes de o ponteiro subir, ele guarda e usa quando subir. O abastecimento de hoje (27% a 100%) também vale: é só falar os litros depois de instalar.
- **Registro pelo WhatsApp** sem o texto junto com o arquivo. O app aperta enviar uma vez só, então a suspeita dos dois arquivos é esse texto.

## Novidades da versão 90

A aba **Estrada** redesenhada na opção B, a que você escolheu:

- **A visão do carro**, grande na esquerda, como a da Tesla:
  - a estrada em perspectiva, com os traços da faixa andando no ritmo da velocidade (parado, ou com a leitura parada, eles param);
  - o nosso sedã branco visto de trás, desenho próprio, sem logo. Ele acende a luz de freio, pisca a seta (e as duas no pisca-alerta) e acende a luz de ré, tudo pelo que o carro informa;
  - o carro da frente, no nível que a central dá. Ele chega aos poucos quando o nível muda;
  - o ACC: em verde com a velocidade programada quando está controlando, em cinza quando está em espera;
  - as barras da distância escolhida no volante, no chão e no canto;
  - "carro à frente: perto" (muito perto, perto, a média distância, longe, muito longe). Não aparece em metros: a central só dá o nível, e a BYD não publica quantos metros é cada um;
  - o alerta de saída de faixa: a linha daquele lado fica âmbar e aparece "saindo da faixa";
  - a pressão de cada pneu ao lado da sua roda.
- **Em cima da visão:** a velocidade e a plaquinha da máxima.
- **Na direita:** a marcha, a bateria e o tanque, o motor a combustão e quanto sobra para chegar em casa. Em pé, a visão fica em cima e os cartões embaixo.
- **Acima da máxima a velocidade continua branca.** Só a plaquinha muda, e fica vermelha. Vale também para o pop-up.
- **Mais leve fora da aba:** o ACC, a faixa e as luzes são lidos junto com o painel só com a aba Estrada aberta na tela. São nove perguntas a mais à central, uns 13 ms a cada meio segundo. Com a aba fechada, ou só o pop-up por cima do Waze, o painel fica como antes.
- O ponto cego ainda não aparece: nenhum sinal dele foi achado até agora. A captura da v89 continua procurando.

## Novidades da versão 89

Pelo registro de 14/12, 14h45 (a viagem até em casa e a garagem):

- **Confirmado:**
  - a seta: esquerda ou direita, toque curto ou longo;
  - o freio (luz e quanto o pedal foi pisado), o acelerador e a ré;
  - os sensores de estacionamento: a distância em cm (150 quer dizer nada perto) e a cor de cada um, como na garagem às 14h44 (50 e 60 cm, amarelo);
  - o alerta de saída de faixa: a posição do carro na faixa (no meio, saindo pela esquerda, saindo pela direita) mudou umas dez vezes na estrada, quase sempre sem seta.
- **Corrigido:** a v88 pedia as funções por número no tipo errado e a central respondia "falhou" em todas. O catálogo mostrou o tipo certo: com ele, a linha esquerda da faixa respondeu "1" na estrada. Agora a captura lê a cada segundo as linhas da faixa (esquerda e direita), o ângulo do volante, o giro do carro e os alertas mais prováveis do ponto cego. Outras 46 funções de estado da assistência são lidas em rodízio, para achar o que muda quando um carro passa do lado.
- **Mais leve:** as chaves de ajuste da assistência (LKS, BSD, AEB...) não mudaram em 3 horas e saíram da leitura de cada segundo; continuam nas leituras completas. A seta "pela luz" vinha sempre 0 e saiu.

## Novidades da versão 88

Pelo registro de 14/12, 12h59 (a primeira captura do ACC, 23 minutos de estrada):

- **O que já deu para entender:**
  - o ACC ligado ou ativo, pela cor do ícone: branco é em espera, verde é controlando;
  - a velocidade programada;
  - o nível de distância escolhido no volante (1 a 4);
  - o carro da frente, numa escala de 6 (nenhum) até 1 (colado). O carro da frente aparece mesmo com o ACC desligado, como no teste das 12h56.
- **O que faltava e agora é lido a cada segundo:**
  - a seta e o pisca-alerta, a luz de freio e a ré;
  - os pedais;
  - a posição do carro na faixa;
  - pelo número das funções da central: as linhas da faixa (esquerda e direita), o ponto cego e os alertas, o reconhecimento de placas, o ângulo do volante e o giro do carro.

  Pelos métodos de antes, as faixas vinham sempre "sem sinal".
- **Menos barulho:** um valor que muda quase todo segundo, como o acelerômetro, deixa de ir a cada segundo e fica só nas leituras completas. Antes ele enchia a captura.

## Novidades da versão 87

Primeiro passo da tela "tipo Tesla" (o carro, as faixas, o carro da frente e os sensores em volta):

- **Captura do ACC.** Com o carro andando, o Jarvis lê a cada segundo o que a central recebe do ACC e da assistência ao motorista: velocidade programada, distância, linhas da faixa, estados do LKA/TJA, ponto cego e outros. Abaixo de 20 km/h, lê também os sensores de estacionamento. Grava num arquivo à parte só o que muda, com a hora e a velocidade, e o arquivo vai no fim do registro enviado. É só leitura: nenhum comando vai ao carro. Se a central pesar, o ritmo cai para uma leitura a cada 2 s.
- Até a v86, o diagnóstico só listava os nomes dessas funções (get2in1AccDistance, getLaneLineState, getTJAState, getAllRadarObstacleDistances...). Os valores nunca tinham sido lidos. O que cada número quer dizer vai sair da captura.
- **"Marca ..."**: com a captura rodando, "Jarvis, marca carro na frente" vira uma linha no arquivo, na hora certa, sem passar pelo Claude. Ajuda a casar cada número com o que aconteceu na estrada.
- O diagnóstico do carro (em Configurações) também traz o catálogo do ACC: os métodos, as constantes e os valores de agora.
- Para desligar: Configurações → "Gravar os dados do ACC e dos sensores".

**Como testar:** numa estrada, ligue o ACC com um carro à frente e mude a distância (+/−). Passe por trechos com e sem faixa pintada, deixe um carro passar pelo ponto cego e, devagar, chegue perto de alguma coisa com os sensores. Depois, "Enviar registro para o Claude".

## Novidades da versão 86

Pelo registro de 14/12, 10h23 (a v85 na volta para casa):

- **"Para casa" vai para a casa salva.** Antes virava uma busca pela palavra "casa", e o Waze foi aberto para um lugar com esse nome em outro estado.
- **Consumo no começo da viagem:** a viagem de agora só entra na conta do km/l depois de gastar uns 5 pontos do tanque. Antes, na primeira hora, o consumo medido foi de 19,5 a 24,3 km/l e a autonomia subiu uns 150 km à toa (depois voltou a 19).
- **CamSam ao sair:** depois dos 5 s, o Jarvis não volta mais para a câmera da BYD; volta para a tela inicial.
- **Registro:** a central trocou de fuso (UTC-3 e UTC-4) umas dez vezes em três horas de estrada, e as horas das linhas iam e voltavam. Agora as horas andam sempre para a frente (o fuso vai na linha "processo iniciado"), e cada troca de relógio ou fuso vira uma linha só. O motor ligando e desligando no HEV vira um resumo a cada 10 minutos (eram 217 linhas em 3 horas).

## Novidades da versão 85

Auditoria completa do app depois do registro de 13/12, 22h17: cinco revisões em paralelo (o registro inteiro e o código, por partes). As correções:

- **Respostas às perguntas do Jarvis.** "Pode fechar", "fecha" e "deixa" eram tomados como despedida: a janelinha fechava e o portão (ou a janela) ficava aberto. Agora, com uma pergunta no ar, isso é a resposta. E só vale como "sim" uma resposta curta ("sim", "pode", "abre o portão, por favor"): antes bastava a primeira palavra, e "abre o Spotify" ou "pode tocar uma música" com a pergunta do portão no ar acionavam o portão. "Tchau" com uma pergunta no ar desiste dela (nem o sinal de luz aciona depois). "Fecha a janela" agora é a janela do carro; a da tela é "fecha a janelinha".
- **Janelinha de voz:** uma tentativa de ouvir atrasada podia cortar um aviso e deixar a janelinha presa até fechar sozinha; uma pergunta que chegava numa resposta que ia fechar era falada e a janelinha fechava sem ouvir; tocar para cancelar durante a espera do GPS não cancelava (o portão e a luz eram acionados depois). Corrigidos.
- **Inicialização automática da BYD:** sem leitura do carro, a tentativa ia em frente e podia abrir a tela da BYD por cima do Waze com o carro andando. Agora só com uma leitura de agora dizendo parado em P. E tenta também quando o volante volta e quando o carro para em P (em 13/12 a parada no posto passou sem tentativa, e o Jarvis ficou fora do ar das 20h20 às 22h12). **Dica:** depois de instalar uma versão nova, deixe o carro em P uns 10 segundos antes de sair ou de desligar.
- **Autonomia:** a conta de "chega em casa?" podia usar uma posição de até uma hora atrás. Agora pede uma nova; enquanto não vem, mostra como estimativa, com a idade. Leituras erradas do carro (tanque ou hodômetro zerado, um pulo no hodômetro, o ponteiro balançando) não estragam mais a viagem e o consumo.
- **Portão:** só com posição do GPS (até 50 m); a da rede, que pode errar por quilômetros, não abre. A posição guardada da garagem deixa de valer depois de uns 45 s andando sem GPS. Um comando de cada vez; um comando que saiu e não teve resposta conta como mandado (repetir logo em seguida fecharia o portão). A hora da Tuya é corrigida se o relógio da central pular.
- **Mapa de velocidades:** quando o mapa do mês for trocado no GitHub, o app percebe e baixa o índice novo (antes ficaria baixando sem parar, sem plaquinha). Nada é guardado sem conferir; a área da cidade grande é montada fora da tela; posições imprecisas não escolhem a rua errada; a leitura do limite no Waze pega o número certo.
- **Desligar o carro:** o aviso de janela aberta se perdia porque a BYD fecha o app 2 s depois de desligar. Agora o painel avisa o vigia na hora, e o app reaberto ainda avisa.
- **Relógio da central pulando uma hora:** o destravar do volante, o fechar o portão depois da ré, a liberação de longe e o registro não se confundem mais (o registro anota "relógio mudou" e usa o fuso de agora).
- **Serviços:** a leitura das telas dos outros apps (Waze, WhatsApp, BYD) saiu da thread da tela; um erro na saída de casa não derruba o app; o "Enviar" do WhatsApp não fica armado depois de uma falha; o religar do volante que nunca funcionou saiu e o que funciona vem antes.
- **Privacidade:** o registro não leva mais coordenadas, o endereço do trabalho (nem no pedido e na resposta) nem o nome de outras conversas do WhatsApp; o arquivo compartilhado só dá acesso à pasta do registro.
- **Outros:** a cidade aparece mesmo sem o serviço de nomes do Android (pelo mapa aberto); "Cáceres, MT" vira a cidade, não a rua; o resumo da semana não sai duas vezes no primeiro domingo nem conta a mesma viagem duas vezes, e volta para o Waze depois de mandar; o GPS para com o carro desligado; menos linhas repetidas no registro.

## Novidades da versão 84

- **A chave da inicialização automática da BYD é desligada assim que o carro parar em P.** Em 13/12, as atualizações das 20h18 e das 22h12 foram instaladas com o carro andando. Por segurança, o Jarvis só mexe na tela da BYD com o carro parado em P, e a conferência de cada minuto só tentava nos 10 minutos depois da atualização. Passado esse tempo, a chave ficava ligada até a próxima partida.
  - Agora a conferência continua enquanto a chave não for desligada. Com o carro andando, ela só anota que vai tentar depois, sem mexer na tela; na primeira parada em P, desliga.
- O registro de 13/12, 22h17, confirmou as correções da autonomia:
  - a rota até em casa veio do serviço de rotas, com uns 540 km pela estrada, 1,2 vezes a linha reta;
  - depois da v83, a média da gasolina caiu de 25,0 para 19,0 km/l;
  - o abastecimento de 53% para 100% foi reconhecido;
  - o mapa de Rondônia e Mato Grosso (3,2 MB) foi baixado em 14 segundos.

## Novidades da versão 83

- **Correção do consumo da gasolina numa viagem que começou antes da atualização.** Em 13/12, às 21h, a tela dizia "chega com 80 km de sobra", parecido com a conta da BYD. A viagem tinha começado de manhã, antes da v81, e a soma da bateria só começou a contar na atualização. Assim, a queda da manhã, de 82% para 31%, ficou de fora, e a média da gasolina continuou inflada, em uns 24 a 25 km/l em vez de uns 19.
  - Agora o desconto usa o maior entre a soma feita com o carro ligado e a queda da bateria desde o começo da viagem.
  - Com carga na tomada no meio da viagem, vale a soma, que é a maior.
- O número em verde "km/l no HEV" no topo da aba Estrada é o mesmo que entra na conta do tanque.

## Novidades da versão 82

- **O mapa de velocidades de Rondônia e Mato Grosso fica guardado inteiro no aparelho** (pedido do Wesley em 13/12). Ele é baixado sozinho depois da atualização, com o carro ligado e com internet. São uns 3,4 MB, 1.624 quadradinhos, em uns 45 pedidos. Com ele, a plaquinha funciona sem internet nesses dois estados.
  - O APK não muda de tamanho, porque o mapa não vai dentro dele. O Brasil inteiro daria 51 MB; fora de RO e MT, continuam vindo só os quadradinhos por onde o carro passa, de poucos KB cada.
  - Quando sai o mapa do mês, os dois estados são baixados de novo.
  - Em Configurações, a seção "Mapa de velocidades" mostra como está e tem o botão "Baixar agora".
- Como está o mapa, medido em 13/12/2026: 1,15 milhão de vias, 486 mil com limite. Perto de Cuiabá e Cáceres, as BRs (trunk) têm limite em 87% a 100% do comprimento; as estradas menores (tertiary), quase nada.

## Novidades da versão 81

Correções da viagem de volta de Cuiabá (13/12). Na saída, a tela disse "280 km de sobra"; duas horas depois, "falta combustível".

- **Autonomia para chegar em casa.** As três causas foram corrigidas:
  - **A bateria da tomada contava como gasolina.** O consumo real agora é só o da gasolina: os km rodados menos os que a bateria pagou. Para isso, o Jarvis soma a queda da bateria com o carro ligado; o que a tomada põe com o carro desligado não entra. Em 13/12, a bateria saiu com 82% e pagou uns 60 km. A conta antiga deu 25 km/l, e a gasolina mesmo fez uns 19. Nas telas continua escrito "no HEV".
  - **Antes de medir 5 litros, valia o número da BYD**, que era de 24 km/l. Agora vale o consumo das viagens anteriores. Sem nenhuma medição, vale 16 km/l, um consumo conservador de estrada; a tela mostra "(estimado)" e a autonomia da BYD não entra mais na conta.
  - **A distância de casa era a linha reta vezes 1,3.** Agora o Jarvis pergunta a rota até em casa a um serviço gratuito de rotas do mapa aberto (OSRM), a cada 15 km andados ou 20 minutos. As pontas vão arredondadas a uns 100 m. Sem internet, volta a ser a estimativa, e a aba Viagem diz que é estimativa.

  "Dá para chegar" agora só aparece com pelo menos 10% de folga, no mínimo 20 km. Abaixo disso, aparece "no limite: abasteça no caminho". A cada 30 minutos com o carro ligado, o registro ganha a conta inteira, sem posição. A voz também responde com essa conta.
- **Mapa de velocidades guardado no carro.** Na volta de Cuiabá, o servidor gratuito do mapa respondeu uma vez em quatro horas. Os limites existiam: as 53 posições daquela vez tinham limite. O que não dava conta era o servidor.
  - Agora o GitHub monta, uma vez por mês, os limites das vias do Brasil inteiro a partir do OpenStreetMap, em quadradinhos de uns 27 km, num arquivo só na release "mapa-limites" (`tools/limites.py`, workflow "Mapa de velocidades"). Essa release nunca vira a "latest", então o link do APK continua o mesmo.
  - O Jarvis baixa só os quadradinhos por onde o carro passa e os vizinhos, guarda no aparelho e funciona sem internet depois disso. O servidor de antes fica só para quando o quadradinho ainda não veio.
  - Entram todas as vias principais e as ruas que têm limite cadastrado. Uma rua atravessada não dá mais o limite dela num cruzamento.

  Dados © colaboradores do OpenStreetMap (ODbL). Não há foto da tela do painel: com o Waze lá, quem dá o limite é o mapa.

## Novidades da versão 80

Correções do teste de 13/12: o Wesley pediu "me leva ao Shopping Estação" num estacionamento coberto em Cuiabá.

- **A janelinha ouve a resposta quando pergunta algo.** O Jarvis achou outros shoppings, perguntou "qual você quer?" e a janelinha fechou sem ouvir. Com o modo live desligado, ela sempre fechava depois de responder, mesmo quando a resposta terminava com uma pergunta. Agora, quando a resposta termina com pergunta, ela continua ouvindo por até 20 segundos, com o modo live e o modo conversa ligados ou não. A tela cheia faz o mesmo.
- **Sem GPS, a cidade da última posição.** Com a posição de mais de 15 minutos, o Jarvis ficava sem nenhuma localização e procurava o lugar no Brasil todo. Agora ele usa a última posição conhecida e diz de quando ela é. A busca no mapa também prefere os resultados perto dessa última posição.

## Novidades da versão 79

- **Plaquinha de velocidade máxima.** O King do Wesley não lê placas, então o Jarvis desenha a plaquinha redonda: na aba Estrada ela fica do lado da velocidade, e no pop-up fica embaixo da marcha. Passando do limite, a plaquinha e o número da velocidade ficam vermelhos. A folga é de 2 km/h, porque o painel do carro marca um pouco acima da velocidade real. O limite vem de duas fontes:
  - **Waze:** com o pop-up por cima do Waze, o Jarvis lê o limite que o próprio Waze mostra. Para isso, no Waze, em Configurações > Velocímetro, o limite precisa estar para aparecer sempre;
  - **mapa aberto (OpenStreetMap):** pela posição do carro, o Jarvis acha a via e o limite cadastrado nela, no sentido em que o carro anda. Isso vale quando o Waze não está na frente, por exemplo com a aba Estrada aberta, em que o Waze fica por baixo.

  O do Waze tem preferência. Sem limite cadastrado na via, a plaquinha some, em vez de mostrar um número errado. Embaixo da plaquinha, na aba Estrada, aparece de onde veio ("pelo Waze" ou "pelo mapa").

  Só funciona com o carro ligado e a aba Estrada ou o pop-up na tela. Nesse caso, o GPS passa a mandar a posição a cada 2 segundos, mesmo longe de casa. As vias em volta são baixadas de uma vez, num raio de 600 m a 2 km conforme a velocidade, e só de novo perto da borda.

  O registro ganha uma linha a cada 10 minutos com quantas vezes o mapa foi baixado e com que frequência a via tinha limite. A linha também diz se o limite do Waze foi achado; quando não foi, traz só os ids e os números da tela do Waze, sem nomes de rua, para ajustar a leitura.
- **Configurações na barra de cima.** O botão saiu da aba Jarvis e foi para a linha de cima, depois do tempo, então aparece em todas as abas (pedido do Wesley). Na central em pé, aparece só a engrenagem.

## Novidades da versão 78

Três pedidos do Wesley de 13/12. Tudo pode ser ligado e desligado em Configurações, nas seções "Resumo da semana e manutenção" e "Saída de casa".

- **Resumo da semana no WhatsApp.** Vai para o número do registro no domingo depois das 18h, na primeira vez que o carro estiver ligado e parado em P. Se o carro não rodar no domingo, vai na próxima vez. O resumo traz:
  - quilômetros, viagens e tempo ligado;
  - quanto foi no elétrico;
  - litros, gasto e abastecimentos;
  - o consumo da semana e o consumo real;
  - o tempo de motor a combustão;
  - os pneus e a próxima revisão.

  Pela voz: "manda o resumo da semana". Em Configurações também tem o botão "Mandar o resumo da semana agora".
- **Manutenção.** Segue o plano da BYD para o King DM-i: revisão a cada 12.000 km ou 12 meses, o que vier primeiro, com o número e o preço sugerido de cada revisão. A troca de óleo começa a cada 12.000 km e o rodízio dos pneus a cada 10.000 km; os dois intervalos dá para mudar em Configurações.
  - Sem a última feita, a conta vai pelos marcos (12.000, 24.000...).
  - Para acertar, diga por exemplo "fiz a revisão com 24 mil" ou "fiz o rodízio hoje", ou digite em Configurações.
  - Uma vez por dia, com o carro ligado, avisa por voz quando faltar 500 km ou 15 dias.
  - Para saber quando é a próxima, pergunte: "quando é a próxima revisão?".
- **Saída de casa.** Nos dias úteis, entre 5h e 9h30, uns 20 segundos depois de ligar o carro em casa, uma vez por dia:
  1. pede o resumo do dia ao Jarvis do trabalho pelo WhatsApp; a resposta é lida quando chegar;
  2. dá bom dia com o tempo de agora e do dia;
  3. pergunta "Abro a rota para o trabalho no Waze?" e, no sim, lê na tela do Waze o tempo de viagem e fala.

  O trabalho fica só no aparelho e não vai para o registro. Para salvar, diga "salva o trabalho aqui" quando estiver lá, ou digite o endereço em Configurações. Pela voz também: "me leva pro trabalho" (com o tempo de viagem) e "testa a saída de casa".

## Novidades da versão 77

- **Portão travado sem sinal de GPS.** Em 13/12, num estacionamento coberto a 700 km de casa, o app ficou sem nenhuma posição e a tela liberou os botões do portão (e escondeu o "Liberar de longe"). Pela voz ele já recusava, mas a tela não podia ficar assim. Agora:
  - posição nova (até 2 minutos) vale como sempre;
  - sem ela, vale a última posição guardada só se o carro não andou desde então, pelo hodômetro (até 2 km). É o caso da garagem coberta de casa: o carro chegou com GPS e não saiu do lugar;
  - sem nada disso, o portão fica travado, na tela e na voz, com o aviso "Sem sinal de GPS". O "Liberar de longe" com o PIN continua aparecendo;
  - a pergunta da ré em casa também usa essa posição guardada, e passa a funcionar na garagem coberta.
- **Consumo no pop-up.** No meio da linha da velocidade, entre o número e a marcha: o consumo real no HEV, em verde, e o geral embaixo (ideia do Wesley). Enquanto mede, aparece "consumo medindo".

## Novidades da versão 76

- **Consumo real, medido pelo Jarvis.** A autonomia que a BYD mostra diverge muito do que o carro faz. Agora o Jarvis faz a conta do Wesley: os quilômetros rodados no modo HEV divididos pelos litros que saíram do tanque (pela porcentagem, 48 L; os abastecimentos não contam). Junta as últimas viagens, até uns 100 L, e a de agora. Mostra também o geral: todos os quilômetros pelos litros, contando o EV.
  - O número só aparece depois de 5 L medidos, porque cada 1% do tanque são 0,48 L e em trecho curto a conta oscila. Até lá aparece "consumo real: medindo".
  - Com ele, o tanque passa a dar a autonomia pelo consumo real (litros no tanque vezes os km/l no HEV). Isso vale na aba Estrada, no pop-up, no "dá para chegar em casa?" da Estrada e da Viagem, e no que a voz responde. Enquanto ainda está medindo, o tanque mostra a autonomia da BYD com "(BYD)" do lado.
- **Linha de cima da aba Estrada.** O botão pop-up foi para a esquerda. Do lado dele aparecem a hora e a temperatura, a viagem (tempo e quilômetros), o consumo real (no HEV, em verde, e o geral) e a distância de casa. Se não couber tudo, com a central em pé, saem primeiro a distância de casa, depois a hora e depois a viagem.
- **Bateria e depois tanque.** Na aba Estrada e no pop-up, a ordem agora é bateria e depois tanque, como na aba Jarvis. O tanque mostra os litros entre parênteses: "75% (36 L)".
- **Pop-up vai para a tela inicial.** O botão pop-up não abre mais o Waze: ele troca a janelinha e vai para a tela inicial, para você abrir por baixo o app que quiser (Waze, YouTube...).
- **Dois toques na janelinha abrem o Jarvis.** Na pequena, o Jarvis abre na aba em que estava; na maior, fora dos botões, abre na aba Estrada.
- **Abrir apps pela voz.** Com a janelinha de voz aberta (dois toques no mudo): "abre o Spotify", "abre o YouTube", "abre o radar" (o app escolhido para abrir com o carro) ou "abre o Jarvis na Estrada". Ele procura entre os apps instalados pelo nome.

## Novidades da versão 75

- **Pop-up da Estrada por cima do Waze.** Na aba Estrada, o botão **pop-up** (na linha de cima, à direita) abre o Waze em tela cheia e troca a janelinha pequena do carro por uma maior (na v76, ele passou a ir para a tela inicial em vez de abrir o Waze), com:
  - a velocidade e a marcha (a ré em âmbar);
  - o tanque e a bateria com as autonomias;
  - os pneus no carrinho e o motor com a rotação (EV ou HEV).
  Ela se arrasta para onde você quiser e guarda o lugar dela, separado do da pequena. Embaixo tem dois botões: **diminuir** volta para a janelinha pequena, e **Jarvis** abre o Jarvis na aba Estrada (com o Jarvis na tela, a janelinha some, como a pequena). A pequena continua sendo a de sempre: a maior só aparece pelo botão e fica até você tocar em diminuir ou até a viagem seguinte (6 horas com o carro desligado). Ela gasta o mesmo que a pequena: só redesenha quando chega leitura nova do carro. Se o navegador escolhido em Configurações for o Google Maps, o botão abre o Maps.

## Novidades da versão 74

- **Volante pronto na partida, sem fechar o app (em teste).** Quando o carro desliga, a central fecha o Jarvis e o reabre logo depois com o botão do volante parado. Até a v73 ele só era destravado na partida seguinte, fechando e reabrindo o app na sua frente (uns 11 s). Agora:
  - o Jarvis destrava já com o carro desligado e a tela apagada, para o volante estar pronto quando você ligar o carro;
  - antes de fechar e reabrir, ele tenta religar só o serviço do volante, sem fechar o app (espera até 5 s);
  - se nada disso der certo, fica como antes: fecha e reabre na partida;
  - na hora em que acha o volante parado, guarda um retrato do sistema (o que o Android diz do serviço do volante e quem fechou o app), que vai no próximo registro. É com ele que dá para ver a causa;
  - no registro, o aviso de carro ligado diz "volante já pronto" quando deu certo.
- **Inicialização automática da BYD.** A cada atualização, a BYD liga de novo a chave do Jarvis em Ferramentas utilitárias > Desativar inicialização automática. Agora, uns 25 s depois de atualizar e com o carro parado em P, o Jarvis abre essa tela, desliga só a chave dele (se estiver ligada), confere que desligou e volta para a tela de antes. Ele nunca liga chave nenhuma e não toca nos outros apps. Se a tela for diferente do esperado, não toca em nada e avisa por voz para desligar à mão. Em Configurações > Acessos e registro há um botão para fazer isso na hora.
- **GPS na partida.** O Jarvis pede uma posição assim que o carro liga. Se a primeira não vier em 45 s, religa o GPS (antes levava uns 3 minutos). O registro agora diz "nenhuma posição N s depois de o carro ligar"; antes mostrava o tempo desde que a central ligou, um número que parecia de horas sem GPS.
- **Menos trabalho para a central em P.** Com o carro em P e parado, a leitura do painel é uma por segundo (andando continua a cada meio segundo).
- **Registro.** O cabeçalho mostra qual reconhecimento de voz a central usa e o resultado da última conferência da inicialização automática. O "Diagnóstico completo do carro" também lê, sem mudar nada, onde a BYD guarda a lista de inicialização automática.

## Novidades da versão 73

Ajustes depois do primeiro uso das abas no carro (fotos e registros de 13/12):

- **Tamanho de verdade da tela.** O app não tem a tela inteira: a barra de cima (56 dp) e a de baixo (60 dp) da BYD deixam 1280 x 604 dp. As abas estavam desenhadas para 720 de altura, por isso o "Liberar de longe por 5 minutos" sumiu e alguns textos ficaram pequenos. Agora:
  - na aba Jarvis, o desenho do portão encolhe para os botões e o liberar de longe caberem sempre;
  - as abas desenhadas não repetem o título grande, porque a barra das abas já diz o nome, e os números ficam maiores;
  - na Viagem, "Como a viagem foi feita" e "Dá para chegar em casa?" ficam lado a lado;
  - os testes do computador desenham as telas no tamanho de verdade, e o app anota no registro o tamanho da área dele.
- **Estrada.** Os pneus saíram da linha de números e foram para o quadrado entre a velocidade e o motor, no carrinho, cada pressão do lado da sua roda. A marcha (P R N D) foi para o lugar deles, embaixo.
- **Última hora.** O texto "leitura parada" vai para uma faixa acima do gráfico, fora das linhas. O Jarvis fechando e reabrindo para destravar o volante na partida não conta mais como leitura parada.
- **Um envio só.** "Enviar registro para o Claude" é o único envio. Depois do primeiro toque, os botões ficam parados até o WhatsApp mandar; em 13/12 um segundo toque gerava outro arquivo, que ficava esperando no WhatsApp. O "Diagnóstico completo do carro" não tem mais o "Enviar": ele só lê e guarda, e vai junto no próximo registro. Use só quando o Claude pedir.
- **App do radar.** Ele continua abrindo quando o carro começa a andar para a frente. Agora a marca de "já abri nesta partida" também zera no aviso de carro ligado: em 13/12 o desligar não chegou ao Jarvis, e o radar não abriria na partida seguinte.
- **Voz pronta antes do primeiro pedido.** Uns 20 s depois de o carro ligar e o volante funcionar, a voz já carrega. Em 13/12 ela só carregou quando a janelinha foi chamada e levou 9 s.

## Novidades da versão 72

- **Mais três abas: Última hora, Pneus e Portão.** A ordem fica Jarvis, Estrada, Viagem, Última hora, Pneus e Portão, sempre trocadas à mão. As três começam vazias e enchem com o uso.
- **Última hora.** O gráfico da velocidade da última hora, com:
  - as faixas em que o motor a combustão estava ligado;
  - a faixa do modo, EV ou HEV;
  - a bateria;
  - os trechos em âmbar onde a leitura do carro parou (como os 84 km/h presos de 12/12).
  Do lado: minutos com o motor ligado, quilômetros no EV e no total, e as paradas de 1 minuto ou mais. Uma leitura a cada 10 s com o carro ligado, guardada no aparelho.
- **Pneus.** O carro com as quatro pressões e, para cada pneu, a pressão de agora, a tendência e o gráfico dos últimos 7 dias. Um pneu que perde pressão devagar (0,4 psi por dia ou mais, pelo menos 1,5 psi no total) fica em âmbar, com o aviso embaixo, antes de o alerta do carro acender. O aviso precisa de 6 leituras em 2 dias ou mais: uma leitura a cada 2 horas com o carro ligado, guardadas por 14 dias. A linha tracejada é a pressão mínima que você puser em Configurações > Carro.
- **Portão.** As últimas 60 vezes em que o Jarvis abriu, fechou, recusou (longe de casa, já estava fechado...) ou você marcou à mão. Mostra de onde veio o pedido (voz, botão da tela, pergunta ao chegar, ré em casa...) e o que o sensor disse depois: em verde confirmado, em âmbar sem confirmação.
- **Viagem mais arrumada.** Deitada, as linhas de "Como a viagem foi feita" não encostam mais na borda. Em pé, as linhas ficam uma embaixo da outra e o terceiro cartão ocupa a largura toda. Sem viagem, o botão "Nova viagem" some.

## Novidades da versão 71

- **Abas na tela principal: Jarvis, Estrada e Viagem.** Ficam numa faixa logo abaixo da barra de cima e trocam só com um toque. Nada troca sozinho, nem pela velocidade (na cidade passa de 60 km/h). A janelinha de voz continua aparecendo por cima de qualquer aba.
- **Estrada.** Os números grandes para olhar de relance:
  - velocidade e marcha;
  - o motor a combustão em 3D, com a rotação e o modo (EV ou HEV);
  - tanque e bateria com as autonomias;
  - os quatro pneus;
  - quanto sobra de autonomia para chegar em casa.
  Com a leitura parada, a velocidade fica apagada, como na aba Jarvis.
- **Viagem.** A viagem começa quando o carro liga, continua pelas paradas e recomeça depois de 6 horas com o carro desligado (ou no botão "Nova viagem", que pergunta antes). Mostra:
  - os quilômetros rodados, pelo hodômetro, e o tempo com o carro ligado;
  - os litros gastos, pelo tanque de 48 L, e os quilômetros por litro;
  - quanto foi no modo EV;
  - o custo, se você preencher o preço do litro em Configurações > Carro;
  - a barra EV x HEV, o tempo com o motor a combustão ligado, bateria e tanque de saída e os abastecimentos;
  - se dá para chegar em casa sem abastecer. É uma estimativa: a distância em linha reta vezes 1,3 (a estrada é mais longa), comparada com a autonomia que o carro informa.
  A conta fica guardada no aparelho, então reabrir o app não perde a viagem.

## Novidades da versão 70

Melhorias por dentro, saídas da auditoria de 12/12:

- **Portão fechado conferido de novo.** Em 12/12 o sensor de fechado não avisou nenhum dos 3 fechamentos no primeiro minuto, mas já marcava fechado antes da abertura seguinte. Quando o sensor não confirma em 60 s, o Jarvis confere de novo 2, 5 e 15 minutos depois. Se confirmar, o aviso "o sensor não confirmou" some sozinho.
- **Avisos falados.** Ligam e desligam em Configurações > Carro:
  - o tanque abaixo de 15%, com os litros e a autonomia (no máximo a cada 3 horas);
  - ao ligar o carro, um pneu com pressão baixa ou vazando, pelo alerta do próprio carro.
  O aviso de janela ou porta-malas aberto ao desligar já existia e continua igual.
- **Menos consultas à Tuya.** Em 11 e 12/12 foram 373. O token e o jeito de falar com cada aparelho ficam guardados entre uma abertura e outra do app (o token até vencer; o resto por 24 horas). Com a tela aberta, o portão é lido conforme a distância de casa: a cada 5 s bem perto (com ele aberto), 30 s até 2 km, 2 minutos até 50 km e 30 minutos mais longe. As leituras que deram certo não vão mais para o registro.
- **A voz não carrega duas vezes na partida.** Quando a central abre o Jarvis ao ligar o carro, ele precisa fechar e reabrir para destravar o botão do volante. A voz agora espera esse passo, no máximo 12 s, em vez de carregar, ser perdida e carregar de novo na hora em que a central está mais ocupada.
- **Cache do Claude.** As regras e as ferramentas são iguais em todo pedido: mais de 5 mil dos cerca de 6 mil tokens de entrada de cada chamada. Agora a API guarda essa parte por 1 hora, e as chamadas seguintes pagam 10% dela e começam a responder antes. O registro mostra quanto veio do cache.
- **Previsão do tempo a cada 30 minutos**, ou antes se o carro andar 20 km. Fica guardada no aparelho: reabrir o app não busca de novo.
- **Mais frases gravadas** ("Até mais.", "Feito.", "Pronto.", "O portão já está fechado."...), que tocam na hora, sem gerar a voz.
- **Bipe de "entendi".** Um bipe curto quando o reconhecimento devolve a frase, antes da resposta. Desliga em Configurações > Voz.
- **"Não ouvi" e "não entendi" separados.** Na tela e no registro, ninguém falar é diferente de falar e não ser entendido.
- **Registro mais enxuto, e sem dados pessoais se quiser.**
  - O diagnóstico do carro fica num arquivo à parte, só o último, e vai uma vez no fim do registro enviado.
  - Cada leitura da posição vai para o registro com a distância de casa, sem as coordenadas.
  - Nova opção em Configurações, "Enviar o registro sem dados pessoais": tira coordenadas, telefones, nomes de rua e ids dos aparelhos.

## Novidades da versão 69

- **Dois sinais de luz alta abrem o Jarvis.** Com o carro ligado, dois sinais seguidos abrem o app em tela cheia, como um toque no ícone. Antes abriam a janelinha de voz. Se o Jarvis já está na tela, nada acontece. Logo depois de um "sim" com sinal de luz para uma pergunta, também não.
- **Voz começando mais cedo.** No registro de 12/12, as respostas levavam de 3 a 10 s para começar a ser faladas, porque a primeira frase inteira era gerada antes do primeiro som, e a central estava sobrecarregada por outros apps: o de radar com 51% do processador, as câmeras com uns 80%, o Waze com 39%. Agora:
  - o primeiro pedaço da fala é curto: até a primeira vírgula, quando a frase passa de 60 letras;
  - os pedaços seguintes vão até 110 letras, para cada um ficar pronto antes de o anterior acabar;
  - a geração da voz roda com prioridade acima dos apps comuns, e o som com a prioridade de áudio.
  O registro passa a mostrar quanto a geração levou em relação ao tempo da fala: acima de 1x, o som para no meio esperando.
- **Diagnóstico confirmado no carro (v68).** No EV a central dá 8191 de rotação e o Jarvis mostra o motor desligado. O modo de energia é 1 no EV e 3 no HEV. A leitura do painel e a localização a cada hora (a mais de 200 km de casa) estão funcionando.

## Novidades da versão 68

- **A causa do motor "ligado" no EV.** O diagnóstico do carro de 12/12, 19:04, feito no modo EV, mostrou a rotação 8191. É o maior número que esse sinal comporta e quer dizer "o motor não está mandando a rotação", o que acontece com ele parado. O Jarvis aceitava até 10.000 e mostrava "8.191 rpm", em laranja. Agora 8191 vale como motor desligado, e qualquer outro número acima de 7.000 fica "sem leitura" (o motor do King não chega lá). O registro anota quando o motor fica sem sinal.
- **Uso da central no registro.** O mesmo diagnóstico mostrou a central com carga 16, o dobro dos 8 núcleos dela. O registro agora traz quem está usando o processador e quanta memória sobra, para descobrir o que pesa na multimídia.

## Novidades da versão 67

- **Velocidade, rotação, bateria e tanque quase na hora.** Com o carro ligado e a tela do Jarvis ou a janelinha aparecendo, o Jarvis lê só esses números (e a marcha) a cada meio segundo, e a tela muda assim que eles mudam. Antes eram 2 s para a velocidade e 1 minuto para bateria e tanque. Uma leitura por vez: se o carro demorar, o ritmo cai sozinho. Com o carro desligado ou nada na tela, para. A cada 10 minutos de uso, o registro mostra quanto as leituras levaram, para conferir no carro que não pesa.
- **Número preso não parece mais atual.** Em 12/12 a velocidade ficou presa em 84 km/h até o app ser reaberto. Agora, se nenhuma leitura chegar por uns 5 s com o carro ligado, a velocidade fica apagada e o motor aparece "sem leitura". Com 6 s sem leitura, o Jarvis reabre sozinho o ajudante que lê o carro, e isso vai para o registro. Se o carro continuar sem responder, ele espera 30 s, depois 2 e depois 10 minutos entre uma tentativa e outra, para não pesar na central. Também foram corrigidos dois motivos de o ajudante não ser reaberto: a resposta do sinal de luz zerava a conta de falhas, e um ajudante travado impedia a reabertura.
- **Localização em viagem.** Até 50 km de casa, tudo como antes. De 50 a 200 km, a posição entra nas contas a cada 10 minutos; acima de 200 km, a cada hora. O nome da cidade também deixa de ser buscado a cada quilômetro. A hora só começa em 200 km para a chegada em casa nunca ser pulada. "Onde estou" e a previsão do tempo continuam pegando a posição atual na hora.
- **Motor desligado no modo EV.** No EV o motor a combustão fica parado, mas a janelinha mostrava o motor ligado (Wesley, 12/12). Agora o ajudante lê também o modo de energia e descobre qual número é o EV pelos nomes das constantes da própria central; no EV, o motor aparece desligado. Se a central não tiver essas constantes, nada muda, mas o registro passa a anotar o modo de energia e o motor sempre que eles mudam, e o diagnóstico do carro lista as constantes de energia e motor, para acertar na próxima versão.
- **Relógio do carro.** As idades das leituras passam a ser contadas pelo relógio da central desde que ela ligou. Assim, quando o horário do carro pula (em 12/12 ele voltou uma hora sozinho), nada fica parecendo novo ou velho por engano.

## Novidades da versão 66

- **Motor em 3D.** O motor a combustão virou um desenho em 3D, visto de cima e de lado: cárter, bloco com as nervuras dos cilindros, cabeçote, tampa de válvulas com a tampa de óleo, polia e alternador. É um desenho nosso, não o do painel do carro. Ligado, fica laranja com um brilho em volta; desligado, cinza; sem leitura, apagado. O motor elétrico fica de fora, como o Wesley pediu (12/12). O mesmo desenho aparece na janelinha e no painel da tela do Jarvis.
- **Janelinha menor.** A tela do King tem 12,8 polegadas e 1920 x 1080 pixels (240 dpi). A janelinha tinha 252 x 348 pixels: 4% da área, mas um terço da altura. Agora tem 186 x 276 pixels (uns 2,7 x 4 cm): 2,5% da área e um quarto da altura. Os números dos pneus continuam grandes. Se ela tinha sido arrastada, o canto de cima à esquerda fica onde estava.

## Novidades da versão 65

- **Motor com desenho e rotação.** Na janelinha do carro, o motor virou um desenho maior: bloco com três cilindros, correia, escape e cárter, laranja ligado e cinza desligado. Embaixo aparece a rotação, por exemplo "1.520 rpm", ou "desligado". O Wesley confirmou no carro em 12/12 que o "ligado" acompanha o motor de verdade, com 1 a 2 s de atraso.
- **O mesmo desenho na tela do Jarvis.** No painel de baixo, os quatro números soltos dos pneus deram lugar ao carrinho com as pressões em volta e ao motor com a rotação ao lado. O bloco ficou mais largo; velocidade, bateria e tanque se ajustaram.

- **App de radar abrindo sozinho.** Em Configurações > Carro, "Escolher o app" define um app que abre quando o carro começa a andar. Serve para o de radar, que só mostra o aviso flutuante depois de aberto. Ele fica 5 s na tela e o Jarvis volta para a tela de antes: o app que estava na frente (Waze, por exemplo), o próprio Jarvis ou a tela inicial. Abre uma vez por partida, só andando para a frente a 8 km/h ou mais, nunca na ré (a câmera não some) e nunca com a janelinha ou uma pergunta abertas. "Testar: abrir agora e voltar" faz o mesmo na hora. Para saber a tela de antes, o serviço do volante passa a anotar qual app está na frente.

## Novidades da versão 64

- **Janelinha do carro por cima de qualquer tela.** Funciona como os avisos de um app de radar: com o carro ligado, uma janelinha mostra a pressão dos quatro pneus em volta de um carrinho visto de cima, em psi. Pneu com alerta aparece em âmbar. Embaixo fica o motor a combustão, laranja quando está ligado e cinza quando está desligado, como no painel do King. Dá para arrastar a janelinha, e o lugar fica guardado. Ela some na tela do próprio Jarvis, onde os pneus já aparecem. A opção fica em Configurações > Carro, já ligada.
- **Leitura do motor.** O ajudante passa a ler a rotação do motor a combustão a cada leitura rápida: 0 é desligado. Com a janelinha aberta, a leitura rápida acontece a cada 2 s. O Jarvis também responde se o motor está ligado. O diagnóstico do carro traz ainda, cru, o estado e a potência do motor, se está gerando energia e o modo de energia, para conferir o que a central informa.

## Novidades da versão 63

- **Dois sinais de luz alta chamam o Jarvis.** Com o carro ligado, dois sinais seguidos de luz alta abrem a janelinha ouvindo, igual aos dois toques no botão de mudo do volante. Cada sinal pode durar até 1,2 s, e o segundo tem que vir até 1,5 s depois do primeiro. Ligar a luz alta para dirigir não conta. Quem lê a luz alta, a cada 120 ms, é o ajudante do carro; o app só espera o aviso, sem ficar perguntando. Um sinal que acabou de responder "sim" a uma pergunta não chama a janelinha. A opção fica em Configurações > Voz, já ligada.
- **Quando o sensor não confirma o fechamento, a tela diz.** Em 12/12 às 05:11, o Jarvis fechou o portão e o sensor de fechado não avisou nada em 60 s, por isso a tela ficou "Aberto". Agora, nesse caso, aparece "Fechei às 05:11, mas o sensor não confirmou. Se fechou, toque aqui." O toque marca fechado à mão. O app não supõe sozinho que fechou porque o comando é um pulso: o mesmo botão abre e fecha.

## Novidades da versão 62

- **Litros no tanque.** Ao lado da porcentagem do tanque, em cima da autonomia, aparecem entre parênteses os litros que sobram, por exemplo "62% (30 L)". A conta usa o tanque de 48 litros do BYD King vendido no Brasil (ficha técnica da BYD). Também aparece na janela do carro, e o Jarvis sabe responder quantos litros tem.

## Novidades da versão 61

- **Portão basculante é o desenho padrão.** Quem não escolheu nada em Configurações > Portão > Tipo do portão já vê o portão subindo. O de correr continua lá para quem quiser.
- **Corrigir o estado do portão com um toque.** Tocar em "Aberto"/"Fechado" ou no desenho do portão troca o que a tela mostra, sem acionar o portão. O módulo nem sempre avisa o fim de curso: em 12/12 de manhã, a tela ficou "Aberto" com o portão já fechado. A marcação aparece como "marcado à mão" e vale até o próximo comando do Jarvis ou até o sensor de fechado mudar. As perguntas e recusas do portão também seguem a marcação ("O portão já está fechado. Se não estiver, peça de novo que eu fecho.").

## Novidades da versão 60

- **A janelinha começa a ouvir logo depois da pergunta.** A voz embutida esperava sempre 4 s a mais no fim de cada fala, porque media o fim do som depois de parar a faixa, e a parada zera a medida. No registro de 11/12, "Quer que eu abra o portão?" ocupava o som por 6 a 7 s. Agora o fim é medido antes, e toda fala do Jarvis termina uns 4 s mais cedo, não só as perguntas.
- **Perguntas do portão gravadas no aparelho.** As perguntas e respostas fixas do portão ("Quer que eu abra o portão?", "Abrindo o portão." e outras) são geradas uma vez e tocam na hora, sem esperar a voz carregar ao ligar o carro (uns 3 s) nem gerar a frase (1 a 2 s). A gravação acontece sozinha, 1 minuto depois de a voz carregar pela primeira vez.
- O registro passa a anotar quanto tempo cada fala levou ("falou 1,6 s em 1,9 s"), para conferir.

## Novidades da versão 59

- **Sinal de luz alta responde "sim".** Quando o Jarvis pergunta algo (ré em casa, D depois da ré, chegando ou saindo de casa), um sinal de luz alta, ou ligar a luz alta, vale como "sim" por 1 minuto. Só conta a luz que acende depois da pergunta: andar com ela já acesa não responde nada. Na ré, com o portão perto do carro, o sensor de estacionamento apita alto e o reconhecimento de voz não entendia (registro de 11/12, 21:31). Os diagnósticos de 11/12 confirmaram a leitura: luz alta acesa vem 1, apagada vem 0. A opção fica em Configurações > Portão (já ligada).
- **A janelinha insiste na resposta.** Numa pergunta do app, se não entender, ela mostra "Diga sim ou não, ou dê um sinal de luz alta" e continua ouvindo por até 30 s, em vez de fechar na primeira falha.
- **D logo depois de abrir agora pergunta se fecha.** Até a 58, nos 30 s depois de o Jarvis acionar o portão, o D não perguntava nada (registro de 11/12, 21:33: D 18 s depois de abrir). Agora pergunta e, com sim, fecha quando o portão terminar de abrir.
- **Ré logo depois de ligar o carro:** a pergunta sai sem precisar desengatar e engatar de novo. O vigia do carro começa em 1 s com uma leitura curta, a ré vista antes da posição do GPS não se perde, e a pergunta de abrir não espera mais a leitura do portão na internet (uns 3 s).
- **Volante ao ligar o carro, sem atrapalhar o portão:** quando a central abre o Jarvis ao ligar o carro, o volante agora vai direto ao "fechar e reabrir", que destrava em uns 10 s. Em 11/12, às 21:33, ele foi pelo caminho lento e só voltou 1min40 depois. Esse destravar fecha e reabre o app, então espera a janelinha, uma pergunta, a ré e o fechamento marcado do portão terminarem, e confere de novo a cada 10 s.

## Novidades da versão 58

- **Portão basculante na tela.** Em Configurações > Portão, "Tipo do portão": escolha **Basculante (sobe inclinando)** e o desenho da tela principal passa a ser o de uma folha que sobe inclinando, sempre dentro do vão (o mesmo do GIF aprovado). "De correr" continua sendo o padrão.

## Novidades da versão 57

- **Portão na ré agora só pergunta.** O registro de 11/12 mostrou que o módulo do portão não avisa quando o portão é mexido pelo controle: o Jarvis abriu às 19h19, você fechou pelo controle e o sensor seguiu "fora do fechado" até as 20h19. Como o botão é o mesmo para abrir e fechar, um comando automático podia fazer o contrário: fechar o portão com o carro saindo de ré, ou abrir um portão já fechado. Então:
  - **Ré em casa:** a janelinha pergunta "Quer que eu abra o portão?". Não precisa do volante, ela já ouve a resposta.
  - **D depois da ré:** pergunta "Quer que eu feche o portão?". Com sim, fecha (esperando ele terminar de abrir).
  - Nada mais é acionado sozinho, nem pela velocidade. As duas perguntas estão em Configurações > Portão (opções novas, já ligadas).
- **Pergunta da chegada a 70 m e ajustável:** em Configurações > Portão, "A quantos metros de casa a pergunta da chegada aparece" (padrão 70, separado do limite do portão). Ela aparece mesmo quando o sensor diz "aberto", porque essa leitura pode estar errada depois do controle. A pergunta da saída agora diz "O portão pode ter ficado aberto".
- **"Abre o portão" não é mais recusado** por "já está aberto" só porque o sensor de fechado está desligado. Só recusa se o próprio Jarvis abriu há menos de 10 minutos.
- **Volante destravado mais rápido ao ligar o carro:** o registro mostrou que, ao ligar, o "religar" nunca funcionava e só o "fechar e reabrir" destravava (uns 30 s no total). Agora ele vai direto ao "fechar e reabrir" em 1,5 s (uns 10 s no total). O vigia do carro também começa a ler a marcha 3 s depois, e não 20.
- **Registro pelo WhatsApp sem arquivo duplicado:** com o WhatsApp demorando, um segundo toque mandava outro arquivo, e o primeiro só saía depois. Agora um segundo toque não monta outro arquivo: ele avisa que o anterior ainda está a caminho. O envio automático espera até 2 minutos pelo botão.
- **Segurança do registro:** a resposta da Tuya ia para o registro com a chave local do módulo, o IP de casa e a posição. Agora esses campos saem como ***.
- **Luz alta (em teste):** o diagnóstico do carro passa a ler os faróis (alto e baixo), para ver se esta central informa a luz alta antes de fazer os dois sinais abrirem o Jarvis.

## Novidades da versão 56

- **Portão automático na ré** (Configurações > Portão, as duas opções já vêm ligadas):
  - **Ré em casa:** ao engatar a ré perto de casa (até 100 m), o Jarvis lê o portão na hora e, se ele estiver fechado, abre sozinho e avisa "Abrindo o portão". Não precisa do volante nem da voz. Se o portão já estiver aberto, não faz nada.
  - **D depois da ré:** ele pergunta "Quer que eu feche o portão?". Com sim, fecha. Com não, deixa aberto, para o caso de você estar voltando para dentro.
  - **Sem resposta:** fecha sozinho quando o carro passa de 15 km/h no D, já a uns 40 m de casa. Devagar perto do portão, nunca fecha.
  - Como o módulo usa o mesmo botão para abrir e fechar, o Jarvis sempre lê o portão antes de mandar o comando. Também espera o portão terminar de abrir (até 30 s depois do comando), para não pará-lo no meio. Perto de casa, a marcha é lida a cada segundo.
- **Portão na tela:** perto de casa, com o portão fora do fechado, a tela relê o portão a cada 5 s (antes, a cada 30 s). Assim, um fechamento pelo controle aparece logo.
- **Versão instalada em Configurações**, logo embaixo do título, com o dia e a hora em que foi instalada.

## Novidades da versão 55

- **Posição do carro quase em tempo real perto de casa.** Até 1,5 km de casa, o GPS entrega a posição ao Jarvis a cada segundo; mais longe, a cada 5 segundos (antes era a cada 20 s, e a tela só relia a cada 30 s, por isso a distância pulava de uns 400 em 400 m). A distância de casa na tela muda assim que chega posição nova. O GPS do carro já calcula a posição a cada segundo de qualquer jeito: o app só passa a recebê-la mais vezes, e o processamento quase não muda.
- **O portão confere a distância com posição de até 10 segundos** (antes aceitava de até 1 minuto, quando o carro podia já estar bem mais perto).
- **A pergunta da chegada respeita o limite do portão.** Se o limite em Configurações for menor que 300 m, o "Quer que eu abra o portão?" só aparece dentro dele, para o sim já abrir de primeira.

## Novidades da versão 54

- **A música abaixa enquanto a janelinha ouve.** Com "Baixar a música" (Configurações > Voz), a música abaixava quando o Jarvis falava, mas continuava alta enquanto ele ouvia. A BYD só abaixa a música enquanto um som de navegação está tocando de verdade (é assim com a voz do Jarvis e com o Waze); só pedir a vez no som não basta. Agora, enquanto a janelinha está aberta, o Jarvis toca um som de navegação mudo (silêncio) e a central segura a música baixa do mesmo jeito que faz quando ele fala: ouvindo, pensando e respondendo. Quando a janelinha fecha, a música volta sozinha; o volume do carro não é mexido. Vale para a janelinha do volante e para a tela principal (do "Ouvindo" até o fim da resposta), com a voz no canal "Navegação" (o padrão). "Pausar a música" continua igual.

## Novidades da versão 53

- **Configurações mais limpas.** Saiu o que não se usa mais:
  - a "Opção 1" do portão (usar o app do portão instalado na central, que apertava o botão do G.Smart). O portão agora é só pela Tuya, como já estava funcionando;
  - os botões "Liberar leitura das respostas" e "Liberar envio automático": tudo isso é liberado pelo **Liberar pelo ADB da central**;
  - o "Testar o portão agora" (os botões da tela principal já fazem isso);
  - o "Diagnóstico do carro (vidros, ar, bateria)" antigo, do começo. O que vale agora é o **Diagnóstico do carro (só lê, não aciona nada)**.
- **Arrumação:** no fim da tela ficou a parte **Acessos e registro**, com o Liberar pelo ADB, a situação do volante, o WhatsApp que recebe o registro, Enviar registro, Ver o registro e o Diagnóstico do carro. O resultado aparece logo embaixo. Os códigos da tecla do volante foram para baixo do "Dois toques no botão de mudo" e o "Testar a localização do carro" foi para perto do "Usar a posição atual do carro como casa".

## Novidades da versão 52

- **PIN para liberar o portão de longe.** Em Configurações, na parte do portão, cadastre um PIN de 4 a 8 números. O "Liberar de longe por 5 minutos" agora pede o PIN; sem PIN cadastrado, ele não libera. Três PINs errados seguidos bloqueiam o liberar de longe por 5 minutos. Pela voz não libera mais (o PIN é só na tela). O PIN não fica guardado como número no aparelho, só um resumo dele.
- **Painel do carro no meio da tela.** No espaço vazio embaixo da resposta agora ficam a velocidade, a bateria e o tanque (com a autonomia de cada um) e os quatro pneus em psi (motorista e passageiro em cima, traseiros embaixo; pneu com problema em âmbar). Em cima, a data com a hora e, no canto, a marcha (P R N D, com a atual acesa). O "Bom dia / Boa tarde" ficou menor para caber tudo. Bateria e tanque saíram da barra de cima (agora ficam só no meio); lá em cima o carro só aparece com um alerta, como pneu baixo ou porta-malas aberto. Com a tela do Jarvis aberta, a velocidade e a marcha atualizam a cada 2 segundos; o resto, a cada minuto. Tocando no painel, abrem os dados completos do carro.

## Novidades da versão 51

- **Portão de longe, quando precisar.** Longe de casa, o portão continua bloqueado, mas agora aparece embaixo dos botões o link **Liberar de longe por 5 minutos** (ou diga "libera o portão de longe"). Depois de confirmar, valem 2 comandos em 5 minutos, para abrir para alguém e fechar depois; os botões continuam pedindo dois toques. Acabou o prazo ou os 2 comandos, ele volta a funcionar só perto de casa.
- **Música pela voz.** "Próxima música", "pula a música", "volta a música", "pausa a música", "continua a música". Funciona com o que estiver tocando no carro (rádio, pen drive, Spotify), como as teclas do volante. Ele não escolhe música pelo nome.

## Novidades da versão 50

- **Barra de cima do lado do motorista.** Volante, portão, bateria e tanque, tempo e cidade agora ficam à esquerda, onde estava o nome Jarvis (que foi para a direita), para olhar sem virar para o outro lado da tela.
- **Janelas: manda e pronto.** Depois de o carro aceitar o comando, o Jarvis só diz o que mandou ("Abrindo a janela do motorista até 50%") e não fica mais lendo a janela no meio do caminho (antes ele dizia "agora 8%" enquanto ela ainda abria). O porta-malas também.
- **Registro e diagnóstico direto no seu WhatsApp.** Em Configurações, logo acima de "Enviar registro para o Claude", coloque o número que deve receber (com 55 e DDD) e o nome. Daí em diante, "Enviar registro" abre o WhatsApp da central já na sua conversa, com o arquivo, e aperta Enviar sozinho (como no recado ao Jarvis do trabalho). No "Diagnóstico do carro", o botão **Enviar** manda o registro com o diagnóstico do mesmo jeito. O número fica só no aparelho, não vai para o código. Sem número, continua abrindo o compartilhar.
- **A música abaixa também enquanto a janelinha ouve.** Até a 49, ao chamar a voz a música pausava, mesmo com "baixar" marcado em Configurações > Voz (só a fala do Jarvis abaixava a música). Agora, com "baixar", ela fica baixinha o tempo todo em que a janelinha está aberta, como na câmera de ré. Se o reconhecimento de voz piorar com a música tocando, dá para voltar para "pausar" ali mesmo.

## Novidades da versão 49

- **"Chegando em casa" sem precisar abrir o Jarvis.** Com o Jarvis atrás de outro app (o Waze, por exemplo), o Android podia deixar de mandar a posição do carro para ele, e a pergunta do portão só aparecia ao abrir o Jarvis de novo. Agora o serviço fixo do Jarvis fica em primeiro plano como serviço de localização (o mesmo jeito que os apps de navegação usam), então a posição continua chegando com ele em segundo plano. Além disso, a cada minuto ele confere se chegou posição nova; se não chegou, pede uma na hora e, se continuar sem, religa o GPS sozinho.
- O registro agora diz se o app pode ver a posição em segundo plano e quando chegou a última, para conferir se isso voltar a acontecer.

## Novidades da versão 48

- **Volante parado depois de algumas viagens: corrigido.** Toda vez que o carro liga, o Android deixa o serviço do volante "ligado mas parado", e o Jarvis destrava sozinho fechando e reabrindo o app (uns 20 segundos depois de ligar o carro). Para nunca virar um looping, ele fazia isso no máximo 3 vezes, mas contava por reinício da central, e a central da BYD não reinicia entre uma viagem e outra, só dorme. No registro de 11/12 dá para ver: ele destravou às 12:04, 13:47 e 14:03 e, na viagem das 15:02, não tentou mais, e você precisou tocar em "Liberar pelo ADB". Agora a conta recomeça a cada vez que o carro liga (e depois de 1 hora sem precisar), então ele destrava sozinho em todas as viagens.

## Novidades da versão 47

- **Janelas, ar e porta-malas pela voz.** Exemplos: "fecha todas as janelas", "abre a janela do motorista", "deixa uma fresta nas janelas de trás", "abre a janela do passageiro 30%", "liga o ar em 22", "ventilação no 3", "põe o ar no automático", "recircula o ar", "desliga o ar", "abre o porta-malas". Depois de cada comando o Jarvis lê o carro de novo e diz o que aconteceu de verdade (ex.: "a janela não se mexeu"), em vez de dizer que deu certo sem conferir. O porta-malas só abre com o carro parado no P. Teto solar, travas e portas ficam de fora, por segurança.
- **Dados do carro pela voz e na tela.** Pergunte "quanto tem de bateria?", "qual a autonomia?", "quanto está fazendo lá fora?" (pelo sensor do carro), "os pneus estão calibrados?", "tem alguma janela aberta?". Na barra de cima aparecem bateria e tanque (ou um alerta em âmbar, como pneu com pressão baixa ou porta-malas aberto); tocando ali abre a janela do carro, com autonomia, temperatura lá fora, ar, janelas, portas, pneus (em psi), hodômetro e consumo médio, e o botão "Fechar as janelas abertas" quando tiver alguma aberta.
- **Aviso ao desligar o carro.** Se você desligar o carro com janela aberta, a janelinha avisa qual ficou aberta e pergunta "quer que eu feche?"; é só dizer sim. Porta-malas ou capô aberto também são avisados. Nada é fechado sem você dizer sim.
- **Como funciona:** a central só deixa mexer no carro quem entra pelo ADB (os apps comuns são recusados, como o diagnóstico mostrou). Então o Jarvis abre pelo ADB da própria central um ajudante pequeno, que só escuta dentro da central, só atende o Jarvis (com uma senha gerada no seu aparelho) e só faz os pedidos acima. Ele fecha sozinho quando a central desliga e o Jarvis abre de novo quando precisa. Em Configurações, na parte "Carro", dá para desligar tudo isso ou só o aviso ao desligar.
- **Primeira vez:** os nomes das funções vêm da própria central, mas cada modelo da BYD tem detalhes diferentes. Se algum comando não fizer nada no seu King, toque em Configurações > "Diagnóstico do carro" (só lê) e depois em "Enviar registro para o Claude": agora ele também mostra o que o ajudante conseguiu ler e quais funções o carro tem, e com isso eu ajusto.

## Novidades da versão 46

- **Voz mais alta.** Em Configurações > Voz, a barra "Volume da voz" aumenta a voz do Jarvis acima do volume do carro (de 100% a 250%; começa em 160%), com um limitador para não estourar. O "Testar voz" já usa o que estiver marcado.
- **A música abaixa quando o Jarvis fala, como na ré.** A voz agora sai pelo canal de navegação, o mesmo do Waze, e pede para a música abaixar enquanto fala (antes ela pedia como mídia, e a central não abaixava a música). Em Configurações > Voz dá para trocar o canal (navegação, mídia ou assistente) e escolher se a música baixa ou pausa. Enquanto a janelinha ouve você, a música continua pausando, para o Jarvis entender melhor.
- O "Diagnóstico do carro" agora também lê como a central organiza o som (volumes, canais e quem está com a vez), para ajustarmos o abaixar da música se precisar.
- **Mensagem ao Jarvis do trabalho com o WhatsApp lento.** Quando não dá para responder pela notificação, o app abre a conversa e aperta Enviar sozinho. Até a 45 ele esperava só 12 segundos pelo botão de enviar e desistia; com o WhatsApp Business demorando para abrir, a mensagem ficava escrita sem ir. Agora ele confere a tela a cada meio segundo por até 45 segundos e aperta assim que o botão aparecer. Se passar de 25 segundos, o Jarvis avisa que o WhatsApp está demorando, continua tentando, e quando conseguir mostra "Mensagem enviada ao Jarvis" na tela.

## Novidades da versão 45

- **Tempo na tela e por voz.** A temperatura e o céu de agora aparecem na barra de cima (ex.: "27°, nublado"), para onde o carro está. Tocando nela, abre a previsão das próximas horas (de 2 em 2) e dos próximos dias, com a chance de chuva (40% ou mais aparece em azul). Por voz: "vai chover hoje?", "como está o tempo amanhã?", "e em Porto Velho no sábado?". Vem do Open-Meteo, grátis e sem chave; atualiza a cada 15 minutos com a tela aberta.
- **Portão na chegada e na saída** (com a casa salva). Chegando de longe, perto de casa (70 m por padrão, desde a v57), a janelinha pergunta "Quer que eu abra o portão?"; é só dizer sim ou não. Saindo de casa com o portão aberto, ela avisa e oferece fechar enquanto você ainda está perto (dentro dos 500 m). Nada é acionado sem você dizer sim. Dá para desligar cada um em Configurações, na parte do portão.
- **Diagnóstico do carro** (Configurações > "Diagnóstico do carro"). Só lê informações da central (versão, o assistente de voz da BYD, os serviços e as funções do carro que o sistema oferece) e guarda no registro, para planejarmos os comandos do carro por voz (vidros, ar) e os dados do carro na tela. Não aciona nada no carro.

## Novidades da versão 44

- **Tela principal nova** (o modelo B que você escolheu): toque no círculo para falar; a última fala e a resposta aparecem grandes; embaixo fica a última mensagem do Jarvis do trabalho, com o botão **Responder** (o que você falar vai direto para ele) ou **Mandar recado**; tocando na mensagem, ela aparece inteira e dá para ouvir de novo. Na lateral, o **portão de casa** como os sensores dizem que está (Aberto, Fechado, Abrindo, Fechando), desde que horas, com o desenho do portão e os botões **Abrir** e **Fechar** (o primeiro toque arma, o segundo aciona). As luzes saíram da tela por enquanto. Com a central em pé, as mesmas peças ficam empilhadas.
- **O portão só abre e fecha perto de casa.** Em Configurações, na parte do portão, toque em **Usar a posição atual do carro como casa** com o carro na garagem (ou cole a coordenada do Google Maps). Daí em diante, por voz ou pelos botões, o portão só é acionado com o carro a até 500 m de casa (dá para mudar a distância). Longe, o Jarvis diz a distância e não aciona; sem conseguir a localização do carro, também não aciona. Perguntar se o portão está aberto funciona de qualquer lugar. Sem a casa salva, funciona como antes.
- **Corrigida a leitura dos sensores do portão.** A versão 43 dizia "o portão já está aberto" com ele fechado. Pelo registro que você mandou: neste módulo, `gate1_fca` ligado = portão **fechado**, e o sensor de aberto (`gate1_fcf`) nunca liga (com o portão aberto ou andando, os dois ficam desligados). A 44 já vem lendo assim. Se um dia ele disser que o portão já está aberto e não estiver, **peça de novo** em até 3 minutos: ele acredita em você, corrige a leitura e aciona. Também dá para ensinar em Configurações > **O portão está fechado agora**. Pedir "abre" duas vezes seguidas com o portão ainda andando não faz mais ele parar no meio.
- Se você colou `portao_sensor=desligado` como quebra-galho, não precisa desfazer: a 44 volta a usar os sensores sozinha.

## Novidades da versão 43

- **Corrigido o "erro 400 ... each thinking block must contain thinking".** Às vezes o Claude "pensa" antes de usar uma ferramenta (por exemplo, mandar o recado ao Jarvis do trabalho). Na janelinha, que recebe a resposta ao vivo, o app perdia esse pensamento e a chamada seguinte era recusada: o recado saía, mas a resposta final dava erro. Agora o pensamento é remontado e devolvido como a API exige.

## Novidades da versão 42

- **Recado ao Jarvis do trabalho sem abrir o WhatsApp.** Quando tem uma notificação da conversa com o Jarvis do trabalho na central, o recado sai pelo "Responder" dessa notificação, do mesmo jeito que a leitura: nada abre na tela, o Waze continua na frente. Sem notificação (por exemplo, o primeiro recado do dia, ou depois de abrir a conversa no WhatsApp), ele abre o WhatsApp e aperta Enviar, como antes.

## Novidades da versão 41

- **Portão Garen com um comando só.** A v38 a v40 mandavam "liga" e, 1,5 s depois, "desliga" no `gate1`. No módulo da Garen cada mudança já é um pulso, então o portão começava a abrir e parava. Agora vai um comando só (o contrário do valor atual), igual a apertar o botão do controle uma vez.

## Novidades da versão 40

- **WhatsApp Business.** O Jarvis manda o recado pelo WhatsApp que está com a sua conta (o que mostrou notificação por último) e, se não souber ainda, tenta primeiro o Business e depois o normal. As respostas do Jarvis do trabalho são lidas dos dois. Para fixar um deles, cole `whatsapp=business` ou `whatsapp=normal` em Configurações → Importar texto colado.
- O registro não anota mais o nome de quem mandou outras mensagens no WhatsApp; só as do Jarvis do trabalho.

## Novidades da versão 39

- **Sensores do portão sem suposição.** Em alguns módulos o fim de curso fica "ligado" quando o portão NÃO está nele (polaridade invertida). O Jarvis agora aprende isso sozinho na primeira vez que vê o portão se mexer: enquanto não aprendeu, aciona como o controle e anota tudo no registro. Dá para fixar com `portao_sensor=normal` ou `portao_sensor=invertido`.

## Novidades da versão 38

- **Registro (log) do app.** O app anota o que você falou, o que o Jarvis respondeu, cada chamada à Tuya e ao Claude (com o resultado e o tempo), o botão do volante, a localização, os erros e os travamentos. Em **Configurações → Enviar registro para o Claude (arquivo)** ele gera um arquivo `.txt`: mande para você mesmo no WhatsApp e anexe na conversa com o Claude. **Ver o registro aqui** mostra as últimas linhas na própria tela. Chaves, senhas e tokens nunca entram no registro.
- **Portão Garen do jeito certo.** O módulo Wi-Fi da Garen aciona o portão com um pulso no comando `gate1`, igual ao botão do controle (o mesmo toque abre e fecha). Antes de acionar, o Jarvis olha os fins de curso (`gate1_fca` = abertura, `gate1_fcf` = fechamento): "abre" com o portão já aberto não faz nada, e "fecha" com ele já fechado também não. Como em alguns módulos o sensor é invertido, o Jarvis aprende sozinho a polaridade na primeira vez que vê o portão se mexer (veja `portao_sensor`). Depois do comando, o movimento do portão fica anotado no registro por 45 segundos.
- **"O portão está fechado?"** Agora dá para perguntar: o Jarvis responde pelos sensores, sem acionar nada.

## Novidades da versão 37

- **"Jarvis, ..." agora é com o carro.** Como o app passou a se chamar Jarvis, "Jarvis, abre o portão" abre o portão. Para o Jarvis do trabalho, diga "**manda** pro Jarvis...", "**pergunta** pro Jarvis..." ou "**avisa** o Jarvis que...". As mensagens dele chegam como "Mensagem do Jarvis do trabalho".
- **"Fecha o portão" na janelinha fecha o portão.** Antes, frases começando com "fecha", "cancela" ou "deixa" eram entendidas como despedida e a janelinha só se fechava. Agora só a despedida sozinha encerra ("tchau", "valeu", "fecha", "pode fechar").
- **Localização mais rápida e funcionando por cima do Waze.** O app acompanha o GPS em segundo plano e ganhou a permissão de localização em segundo plano (dada sozinha pelo ADB). Pedidos como "pizzaria aqui perto" não esperam mais até 18 segundos pelo GPS.
- **Portão pela Tuya mais rápido:** o app guarda por 10 minutos como falar com o módulo, sem refazer as consultas a cada comando. Dá para escolher o jeito de acionar sem atualizar o app (veja "Modo do portão").
- **Lâmpadas:** o app descobre sozinho o comando de liga/desliga de cada uma e também funciona com aparelhos de fabricante (como o módulo da Garen).
- **Erros falados em português:** "estou sem internet", "o serviço está sobrecarregado"... em vez de códigos. Falhas passageiras da internet são repetidas sozinhas antes de desistir.
- **Configurações se salvam sozinhas** ao sair da tela. Os botões de liberar notificações e acessibilidade voltaram a funcionar. Colar um modelo sem preencher não apaga mais as chaves já salvas.
- **Tela principal:** segure o botão do portão para **fechar**.
- **Resposta do Jarvis do trabalho com a janelinha aberta:** a janelinha para de ouvir, fala a mensagem e volta a ouvir, em vez de o microfone pegar a própria voz.
