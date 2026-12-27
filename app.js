// O site das câmeras da casa. Lê o Firebase do Wesley (carros/<uid>/cameras), o mesmo login do Jarvis Celular.
// Quem escreve os eventos, as fotos e as respostas é o app "Casa" no Fire Stick; aqui só se lê, se pergunta e se ajusta.
// Nada de chave nem senha neste arquivo: o endereço do banco e a chave do Firebase chegam pelo link da página de
// configuração da TV (no "#", que não sai do celular) e ficam guardados só neste navegador.
import { initializeApp } from 'https://www.gstatic.com/firebasejs/10.12.2/firebase-app.js';
import { getAuth, onAuthStateChanged, signInWithEmailAndPassword, signOut } from 'https://www.gstatic.com/firebasejs/10.12.2/firebase-auth.js';
import {
  getDatabase, ref, onValue, query, orderByKey, limitToLast, limitToFirst, startAt, endAt, endBefore, get, set, update, push, serverTimestamp,
} from 'https://www.gstatic.com/firebasejs/10.12.2/firebase-database.js';

const CFG = 'casa_cfg';
const LOTE = 30;
/** O app da TV a partir desta versão entende os veículos da casa, o "não é útil" e a escolha do modelo. */
const TV_NOVA = 11;
/** E a partir desta, o portão pelo site: fechar, e os avisos de esquecido aberto e de madrugada. */
const TV_PORTAO = 15;
/** A foto que o Wesley mandou salvar para os veículos da casa: a do movimento das 22:14 de 21/12/2026. */
const FOTO_DOS_VEICULOS = 1797905690000;
const app = document.getElementById('app');

// ---------- utilidades ----------

const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const jpg = (b64) => (b64 ? 'data:image/jpeg;base64,' + b64 : '');
const dois = (n) => String(n).padStart(2, '0');
const hhmm = (t) => { const d = new Date(t); return dois(d.getHours()) + ':' + dois(d.getMinutes()); };
const hhmmss = (t) => { const d = new Date(t); return hhmm(t) + ':' + dois(d.getSeconds()); };
const SEMANA = ['dom', 'seg', 'ter', 'qua', 'qui', 'sex', 'sáb'];
function inicioDoDia(t) { const d = new Date(t); d.setHours(0, 0, 0, 0); return d.getTime(); }
function diaIso(t = Date.now()) { const d = new Date(t); return d.getFullYear() + '-' + dois(d.getMonth() + 1) + '-' + dois(d.getDate()); }
function quando(t) {
  const hoje = inicioDoDia(Date.now());
  if (t >= hoje) return 'Hoje, ' + hhmm(t);
  if (t >= hoje - 86400000) return 'Ontem, ' + hhmm(t);
  const d = new Date(t);
  return SEMANA[d.getDay()][0].toUpperCase() + SEMANA[d.getDay()].slice(1) + ', ' + dois(d.getDate()) + '/' + dois(d.getMonth() + 1) + ', ' + hhmm(t);
}
function rotuloDoDia(t) {
  const hoje = inicioDoDia(Date.now());
  if (t >= hoje) return 'HOJE';
  if (t >= hoje - 86400000) return 'ONTEM';
  const d = new Date(t);
  return SEMANA[d.getDay()].toUpperCase() + ', ' + dois(d.getDate()) + '/' + dois(d.getMonth() + 1);
}
function haQuanto(t) {
  const s = Math.max(0, Math.round((Date.now() - t) / 1000));
  if (s < 60) return 'há ' + s + ' s';
  if (s < 3600) return 'há ' + Math.round(s / 60) + ' min';
  if (s < 86400) return 'há ' + Math.round(s / 3600) + ' h';
  return 'há ' + Math.round(s / 86400) + ' dia(s)';
}
function bytesDe(b64url) {
  let s = b64url.replace(/-/g, '+').replace(/_/g, '/');
  while (s.length % 4) s += '=';
  const bin = atob(s);
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}
function dinheiro(v) { return 'US$ ' + (Number(v) || 0).toFixed(2).replace('.', ','); }
function mb(b) { const m = (Number(b) || 0) / 1048576; return (m < 10 ? m.toFixed(1).replace('.', ',') : Math.round(m)) + ' MB'; }

const ICONE = {
  brilho: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3l1.9 5.1L19 10l-5.1 1.9L12 17l-1.9-5.1L5 10l5.1-1.9z"/></svg>',
  relogio: '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>',
  balao: '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M21 12a8 8 0 0 1-11.6 7.1L4 20l1-4.6A8 8 0 1 1 21 12z"/></svg>',
  ajustes: '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 6h16M4 12h16M4 18h16"/><circle cx="9" cy="6" r="2"/><circle cx="15" cy="12" r="2"/><circle cx="8" cy="18" r="2"/></svg>',
  voltar: '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M15 18l-6-6 6-6"/></svg>',
  enviar: '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="#0D1117" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 12h14M13 6l6 6-6 6"/></svg>',
  camera: (cor, tam) => `<svg width="${tam}" height="${tam}" viewBox="0 0 24 24" fill="none" stroke="${cor}" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M15 10l5-3v10l-5-3"/><rect x="3" y="6" width="12" height="12" rx="2"/></svg>`,
};

const ROTULOS = { entrega: 'Entrega', pessoa: 'Pessoa', byd: 'BYD King', moto_casa: 'Moto da casa', carro: 'Carro', moto: 'Moto', bicicleta: 'Bicicleta', animal: 'Animal', movimento: 'Movimento' };
const PRIORIDADE = ['entrega', 'pessoa', 'byd', 'moto_casa', 'carro', 'moto', 'bicicleta', 'animal', 'movimento'];
function etiquetasDe(e) { const a = Array.isArray(e?.etiquetas) ? e.etiquetas : Object.values(e?.etiquetas || {}); return a.filter((x) => ROTULOS[x]); }
function principal(e) { const et = etiquetasDe(e); return PRIORIDADE.find((p) => et.includes(p)) || 'movimento'; }
function tag(et) { return `<span class="tag ${et === 'entrega' || et === 'pessoa' ? et : ''}">${esc(ROTULOS[et] || et)}</span>`; }
const FILTROS = [
  { id: 'tudo', nome: 'Tudo', ve: () => true },
  { id: 'pessoa', nome: 'Pessoas', ve: (et) => et.includes('pessoa') },
  { id: 'entrega', nome: 'Entregas', ve: (et) => et.includes('entrega') },
  { id: 'carro', nome: 'Carros', ve: (et) => ['carro', 'byd', 'moto', 'moto_casa'].some((x) => et.includes(x)) },
  { id: 'animal', nome: 'Animais', ve: (et) => et.includes('animal') },
];
// quem olha as fotos (v11): o Haiku em tudo, o Sonnet só na dúvida, ou o Sonnet em tudo
const MODOS = [
  { id: 'haiku', nome: 'Haiku 5.5', det: 'rápido e barato' },
  { id: 'duvida', nome: 'Haiku, e o Sonnet 5.6 na dúvida', det: 'quando a foto não deixa claro, ou com gente ou carro de fora de madrugada' },
  { id: 'sonnet', nome: 'Sonnet 5.6 em tudo', det: 'o mais cuidadoso' },
];
const NOME_MODELO = { haiku: 'Haiku 5.5', sonnet: 'Sonnet 5.6' };
const AVISOS = [
  { id: 'pessoa', nome: 'Pessoa no portão', padrao: true },
  { id: 'entrega', nome: 'Entrega', padrao: true },
  { id: 'carro', nome: 'Carro estranho no portão', padrao: true },
  { id: 'animal', nome: 'Animais', padrao: false },
  { id: 'madrugada', nome: 'Só de madrugada (22h–6h)', padrao: false },
];

// A proporção das fotos da câmera: a última foto que abriu diz (e fica guardada), para o lugar das próximas já vir certo.
const ASPECTO = 'casa_aspecto';
function usarAspecto(a) { if (/^\d+ \/ \d+$/.test(a || '')) document.documentElement.style.setProperty('--aspecto', a); }
try { usarAspecto(localStorage.getItem(ASPECTO)); } catch (e) { /* sem memória no navegador */ }
document.addEventListener('load', (e) => {
  const i = e.target;
  if (!(i instanceof HTMLImageElement) || !i.closest('.foto-agora, .foto-grande') || !i.naturalWidth) return;
  const a = i.naturalWidth + ' / ' + i.naturalHeight;
  usarAspecto(a);
  try { localStorage.setItem(ASPECTO, a); } catch (x) { /* tudo bem */ }
}, true);

// ---------- estado ----------

const S = {
  db: null, auth: null, uid: null, base: '',
  status: null, eventos: {}, antigos: {}, temMais: true, filtro: 'tudo',
  agora: null, resumo: null, resumoDia: '',
  perguntas: {}, pendentes: {}, avisos: {}, pushChave: null, push: 'verificando',
  extra: {}, fotos: {}, foto: 0, eventoAberto: null, sobre: null,
  claude: {}, ignorar: {}, veiculos: null, comparacoes: {}, comparando: null, naoUtil: false,
  ajPortao: {}, portao: { etapa: '' },
};
const desligar = { fixos: [], tela: [] };
let pulsoAgora = null;

function recado(texto) {
  document.querySelector('.recado')?.remove();
  const d = document.createElement('div');
  d.className = 'recado';
  d.setAttribute('role', 'status');
  d.textContent = texto;
  document.body.appendChild(d);
  setTimeout(() => d.remove(), 5000);
}

// ---------- configuração (vem do link da TV) ----------

function configDoLink() {
  const m = location.hash.match(/cfg=([A-Za-z0-9_-]+)/);
  if (!m) return;
  try {
    const j = JSON.parse(new TextDecoder().decode(bytesDe(m[1])));
    if (j.k && j.d) localStorage.setItem(CFG, JSON.stringify({ apiKey: j.k, databaseURL: j.d }));
  } catch (e) { /* link quebrado: fica a tela de configurar */ }
  history.replaceState(null, '', location.pathname + location.search);
}

function lerConfig() {
  try {
    const c = JSON.parse(localStorage.getItem(CFG) || 'null');
    return c && c.apiKey && c.databaseURL ? c : null;
  } catch (e) { return null; }
}

function normalizarBanco(u) {
  u = String(u || '').trim().replace(/\s+/g, '');
  if (!u) return '';
  if (!/^https?:\/\//i.test(u)) u = 'https://' + u;
  try {
    const x = new URL(u);
    if (!/\.(firebaseio\.com|firebasedatabase\.app)$/i.test(x.hostname)) return '';
    return 'https://' + x.hostname.toLowerCase();
  } catch (e) { return ''; }
}

function telaConfigurar(erro = '') {
  app.innerHTML = `
  <div class="entrar">
    <div class="meio">
      <div class="logo">${ICONE.camera('#0D1117', 36)}</div>
      <h1>Câmeras da casa</h1>
      <p>Abra este site pelo botão <strong>Abrir o site das câmeras neste celular</strong>, na página de configuração da TV (aperte ≡ no controle e aponte o celular para o código da tela Configurar).</p>
      ${erro ? `<div class="erro" style="margin-top:20px">${esc(erro)}</div>` : ''}
      <details>
        <summary>Ou preencher à mão</summary>
        <form class="form" id="form-cfg" autocomplete="off">
          <div><label for="cfg-banco">Endereço do banco</label><input id="cfg-banco" inputmode="url" placeholder="https://…firebaseio.com" autocapitalize="none"></div>
          <div><label for="cfg-chave">Chave de API do Firebase (Web API Key)</label><input id="cfg-chave" autocapitalize="none" spellcheck="false"></div>
          <button class="botao" type="submit">Continuar</button>
        </form>
      </details>
    </div>
    <p class="pe">As fotos ficam no seu Firebase. Ninguém mais vê.</p>
  </div>`;
  document.getElementById('form-cfg').addEventListener('submit', (e) => {
    e.preventDefault();
    const d = normalizarBanco(document.getElementById('cfg-banco').value);
    const k = document.getElementById('cfg-chave').value.trim();
    if (!d) return telaConfigurar('O endereço do banco precisa ser do Firebase (…firebaseio.com ou …firebasedatabase.app).');
    if (!k) return telaConfigurar('Falta a chave de API do Firebase.');
    localStorage.setItem(CFG, JSON.stringify({ apiKey: k, databaseURL: d }));
    location.reload();
  });
}

// ---------- entrar ----------

function motivoLogin(e) {
  const c = e?.code || '';
  if (/invalid-credential|wrong-password|user-not-found|invalid-email|invalid-login/.test(c)) return 'E-mail ou senha errados.';
  if (c.includes('too-many-requests')) return 'Muitas tentativas. Espere um pouco e tente de novo.';
  if (c.includes('network-request-failed')) return 'Sem internet agora.';
  if (c.includes('api-key')) return 'A chave do Firebase guardada neste celular está errada. Abra o site de novo pelo link da página de configuração da TV.';
  if (c.includes('operation-not-allowed')) return 'O login com e-mail e senha não está ativado no Firebase.';
  if (c.includes('user-disabled')) return 'Este usuário está desativado no Firebase.';
  return 'Não consegui entrar (' + (c || e?.message || 'erro') + ').';
}

function telaEntrar(erro = '', email = '') {
  pararTudo();
  app.innerHTML = `
  <div class="entrar">
    <div class="meio">
      <div class="logo">${ICONE.camera('#0D1117', 36)}</div>
      <h1>Câmeras da casa</h1>
      <p>Entre com o mesmo login do Jarvis Celular.</p>
      <form class="form" id="form-entrar">
        ${erro ? `<div class="erro" role="alert">${esc(erro)}</div>` : ''}
        <div><label for="email">E-mail</label><input id="email" type="email" autocomplete="username" placeholder="seu e-mail" required value="${esc(email)}"></div>
        <div><label for="senha">Senha</label><input id="senha" type="password" autocomplete="current-password" placeholder="sua senha" required></div>
        <button class="botao" type="submit" id="botao-entrar">Entrar</button>
      </form>
      <button class="link" type="button" id="trocar-banco" style="margin-top:14px;align-self:center">Trocar o banco</button>
    </div>
    <p class="pe">As fotos ficam no seu Firebase. Ninguém mais vê.</p>
  </div>`;
  document.getElementById('form-entrar').addEventListener('submit', async (e) => {
    e.preventDefault();
    const b = document.getElementById('botao-entrar');
    b.disabled = true;
    b.textContent = 'Entrando…';
    const email = document.getElementById('email').value.trim();
    try {
      await signInWithEmailAndPassword(S.auth, email, document.getElementById('senha').value);
    } catch (x) {
      telaEntrar(motivoLogin(x), email);
    }
  });
  document.getElementById('trocar-banco').addEventListener('click', () => {
    if (!confirm('Esquecer o banco guardado neste celular?')) return;
    localStorage.removeItem(CFG);
    location.reload();
  });
}

// ---------- os dados (ouvindo o banco) ----------

function r(caminho) { return ref(S.db, S.base + (caminho ? '/' + caminho : '')); }

function ouvir(lista, alvo, fn) {
  const des = onValue(alvo, fn, (e) => {
    if (String(e?.code || e?.message).toLowerCase().includes('permission')) recado('O banco recusou a leitura: confira as regras do banco (carros/<uid>).');
  });
  lista.push(des);
}

function pararTela() {
  desligar.tela.forEach((f) => { try { f(); } catch (e) { /* já parou */ } });
  desligar.tela = [];
  if (pulsoAgora) { clearInterval(pulsoAgora); pulsoAgora = null; }
}

function pararTudo() {
  pararTela();
  desligar.fixos.forEach((f) => { try { f(); } catch (e) { /* já parou */ } });
  desligar.fixos = [];
}

function entrou(user) {
  pararTudo();
  S.uid = user.uid;
  S.base = 'carros/' + user.uid + '/cameras';
  ouvir(desligar.fixos, r('status'), (s) => { S.status = s.val(); atualizarStatus(); });
  ouvir(desligar.fixos, query(r('eventos'), orderByKey(), limitToLast(LOTE)), (s) => {
    S.eventos = s.val() || {};
    if (rota().tela === 'linha') desenharLista();
  });
  ouvir(desligar.fixos, r('ajustes/avisos'), (s) => { S.avisos = s.val() || {}; if (rota().tela === 'ajustes') desenhar(); });
  ouvir(desligar.fixos, r('ajustes/claude'), (s) => { S.claude = s.val() || {}; if (rota().tela === 'ajustes') atualizarQuemOlha(); });
  ouvir(desligar.fixos, r('ajustes/portao'), (s) => { S.ajPortao = s.val() || {}; if (rota().tela === 'ajustes') desenharAjPortao(); });
  ouvir(desligar.fixos, r('ajustes/ignorar'), (s) => { S.ignorar = s.val() || {}; if (rota().tela === 'ajustes') atualizarIgnorar(); });
  salvarVeiculosDaPrimeiraVez();
  ouvir(desligar.fixos, r('push/chave'), (s) => { S.pushChave = s.val(); garantirAvisos(false); });
  ouvirResumo();
  desenhar();
}

/** Conta para a TV que algo mudou nos Ajustes: ela relê na hora (senão, em até 5 min). */
function avisarTv() { return set(r('pedidos/ajustes'), serverTimestamp()).catch(() => {}); }

function tvNova() { return Number(S.status?.versao) >= TV_NOVA; }

/** Guarda a foto dos veículos da casa; a TV recorta a lente da garagem e o Claude descreve cada um. */
async function salvarVeiculos(id, foto) {
  await set(r('ajustes/veiculos'), { t: serverTimestamp(), evento: String(id), foto });
  avisarTv();
}

async function salvarVeiculosDaPrimeiraVez() {
  const FEITO = 'casa_veiculos';
  try {
    if (localStorage.getItem(FEITO)) return;
    if (!(await get(r('ajustes/veiculos/t'))).exists()) {
      const s = await get(query(r('eventos'), orderByKey(), startAt(String(FOTO_DOS_VEICULOS - 20000)), endAt(String(FOTO_DOS_VEICULOS + 20000)), limitToFirst(1)));
      const id = Object.keys(s.val() || {})[0];
      const foto = id ? (await get(r('fotos/' + id + '/0'))).val() : null;
      if (foto) await salvarVeiculos(id, foto);
    }
    localStorage.setItem(FEITO, '1');
  } catch (e) { /* sem internet: tenta na próxima vez que abrir */ }
}

function ouvirResumo() {
  const dia = diaIso();
  if (dia === S.resumoDia) return;
  S.resumoDia = dia;
  S.resumo = null;
  ouvir(desligar.fixos, r('resumo/' + dia), (s) => { S.resumo = s.val(); atualizarResumo(); });
}

function todosEventos() {
  const tudo = { ...S.antigos, ...S.eventos };
  return Object.keys(tudo).sort().reverse().map((id) => ({ id, ...tudo[id] }));
}

function evento(id) {
  return S.eventos[id] || S.antigos[id] || S.extra[id] || null;
}

const faltam = new Set();
async function buscarEvento(id) {
  if (evento(id) || faltam.has(id)) return evento(id);
  try {
    const s = await get(r('eventos/' + id));
    if (s.exists()) S.extra[id] = s.val();
    else faltam.add(id);
  } catch (e) { /* sem internet */ }
  return evento(id);
}

// ---------- rotas ----------

function rota() {
  const h = location.hash.replace(/^#/, '');
  const [tela, id] = h.split('/');
  if (tela === 'evento' && id) return { tela: 'evento', id };
  if (tela === 'perguntar') return { tela: 'perguntar', id: id || null };
  if (tela === 'ajustes') return { tela: 'ajustes' };
  if (tela === 'portao') return { tela: 'portao' };
  return { tela: 'linha' };
}

let desenhando = false;
function desenhar() {
  if (!S.uid || desenhando) return;
  desenhando = true;
  try {
    pararTela();
    const rt = rota();
    if (rt.tela === 'evento') telaEvento(rt.id);
    else if (rt.tela === 'perguntar') telaPerguntar(rt.id);
    else if (rt.tela === 'ajustes') telaAjustes();
    else if (rt.tela === 'portao') telaPortao();
    else telaLinha();
  } finally {
    desenhando = false;
  }
}

window.addEventListener('hashchange', () => {
  // o link da TV aberto com o site já aberto: guarda a configuração nova e recomeça
  if (location.hash.includes('cfg=')) { configDoLink(); location.reload(); return; }
  window.scrollTo(0, 0);
  desenhar();
});

function menu(ativo) {
  const item = (id, href, icone, nome) => `<a href="${href}"${ativo === id ? ' aria-current="page"' : ''}>${icone}${nome}</a>`;
  return `<nav class="menu" aria-label="Menu"><div>${item('linha', '#linha', ICONE.relogio, 'Linha do tempo')}${item('perguntar', '#perguntar', ICONE.balao, 'Perguntar')}${item('ajustes', '#ajustes', ICONE.ajustes, 'Ajustes')}</div></nav>`;
}

// ---------- o estado do Fire Stick (portão, câmera) ----------

function vigiaOnline() { return S.status && Date.now() - (S.status.vigia || 0) < 3 * 60000; }

function chipPortao() {
  const p = S.status?.portao;
  if (!p) return '';
  const cls = p === 'fechado' ? '' : p === 'sem leitura' ? 'cinza' : 'laranja';
  const quando = S.status.portao_t ? ` title="Lido ${esc(haQuanto(S.status.portao_t))}"` : '';
  return `<a class="chip ${cls}" href="#portao"${quando}><i></i>Portão ${esc(p)}</a>`;
}

function textoSemFoto() {
  const st = S.status;
  if (!st) return 'Esperando o Fire Stick…';
  if (!vigiaOnline()) return 'O Fire Stick está desligado ou sem internet (último sinal ' + haQuanto(st.vigia || 0) + ').';
  if (st.ligado === false) return 'O vigia da câmera está desligado na configuração da TV.';
  if (!st.vendo) return 'A câmera não está mandando imagem para o Fire Stick: ' + (st.camera || 'sem detalhes') + '.';
  return 'Pedindo a foto ao Fire Stick…';
}

function atualizarStatus() {
  const c = document.getElementById('chip-portao');
  if (c) c.innerHTML = chipPortao();
  if (rota().tela === 'linha') { atualizarAgora(); atualizarResumo(); }
  if (rota().tela === 'portao') { atualizarAgora(); atualizarPortao(); }
  if (rota().tela === 'ajustes') {
    atualizarAjustesUso();
    if (document.activeElement?.id !== 'teto') atualizarQuemOlha();
    if (document.activeElement?.tagName !== 'SELECT') desenharAjPortao();
  }
}

// ---------- a foto de agora (Linha do tempo e Portão) ----------

function cartaoAgora() {
  return `<section class="cartao agora" aria-label="Agora">
        <div class="foto-agora" id="foto-agora">
          <span class="selo" id="agora-selo"><i></i><b>AGORA</b></span>
          <div class="sem-foto" id="agora-texto">${esc(textoSemFoto())}</div>
          <img id="agora-img" alt="Foto de agora da garagem" hidden>
        </div>
        <div class="legenda" id="agora-legenda">Atualiza a cada 5 s enquanto a tela está aberta</div>
      </section>`;
}

/** Só enquanto a tela está aberta: o Fire Stick manda a foto quando o site pede. */
function ouvirAgora(depois) {
  ouvir(desligar.tela, r('agora'), (s) => { S.agora = s.val(); atualizarAgora(); });
  const pedir = () => { if (document.visibilityState === 'visible') set(r('pedidos/agora'), serverTimestamp()).catch(() => {}); };
  pedir();
  pulsoAgora = setInterval(() => { pedir(); atualizarAgora(); depois?.(); }, 15000);
}

/** O vídeo do vigia ficou para trás na TV (a TV manda o atraso junto com a foto): a imagem não é de agora. */
const ATRASADA_MS = 10000;
function atrasoDaFoto(a) { return a && Number(a.atraso) >= ATRASADA_MS ? Number(a.atraso) : 0; }
function duracao(ms) {
  const s = Math.round(ms / 1000);
  return s < 90 ? s + ' s' : Math.round(s / 60) + ' min';
}

function fotoAtual() { return S.agora?.img && Date.now() - (S.agora.t || 0) <= 40000 && !atrasoDaFoto(S.agora); }

// ---------- Portão ----------

function tvPortao() { return Number(S.status?.versao) >= TV_PORTAO; }

function telaPortao() {
  app.innerHTML = `
  <div class="tela">
    <header class="topo">
      <div><div class="sub">Casa · Garagem</div><h1>Portão</h1></div>
      <span id="chip-portao">${chipPortao()}</span>
    </header>
    <main class="conteudo">
      ${cartaoAgora()}
      <section class="cartao portao" aria-label="Portão" aria-live="polite" id="portao"></section>
    </main>
    ${menu('')}
  </div>`;
  S.portao = { etapa: '' };
  atualizarPortao();
  ouvirAgora(atualizarPortao);
  ouvir(desligar.tela, r('portao_resposta'), (s) => {
    const v = s.val();
    if (!v || !S.portao.id || v.id !== S.portao.id) return;
    clearTimeout(S.portao.espera);
    S.portao = { ...S.portao, etapa: v.fim ? 'fim' : 'andando', ok: v.ok, texto: v.texto };
    atualizarPortao();
  });
}

function atualizarPortao() {
  const c = document.getElementById('portao');
  if (!c) return;
  const st = S.status || {};
  const p = st.portao;
  const aberto = p === 'aberto' || p === 'em movimento';
  const desde = Number(st.portao_desde) || 0;
  const online = vigiaOnline();
  const nome = !p ? 'Sem leitura' : p[0].toUpperCase() + p.slice(1);
  const lido = !online ? 'O Fire Stick está sem sinal ' + haQuanto(st.vigia || 0) + '.'
    : !p || p === 'sem leitura' ? 'O sensor do portão não respondeu ao Fire Stick.'
      : st.portao_via === 'casa' ? 'Direto do sensor, agora.'
        : st.portao_t ? 'Lido ' + haQuanto(st.portao_t) + '.' : '';
  const e = S.portao;
  let baixo = '';
  if (!tvPortao()) {
    baixo = '<p class="nota">Para fechar por aqui, atualize o app da TV: ≡ › Procurar atualização do app.</p>';
  } else if (e.etapa === 'mandando' || e.etapa === 'andando') {
    baixo = `<div class="portao-andamento"><i></i>${esc(e.texto || 'Mandando ao Fire Stick…')}</div>`;
  } else if (e.etapa === 'confirmar') {
    baixo = `<p class="portao-pergunta">${fotoAtual() ? 'Olhe a imagem: não tem ninguém nem nada embaixo do portão?' : 'Não tenho imagem de agora para mostrar se o caminho está livre. Fechar mesmo assim?'}</p>
      <button type="button" class="botao" id="portao-sim">Fechar agora</button>
      <button type="button" class="botao linha" id="portao-nao">Cancelar</button>`;
  } else {
    if (e.etapa === 'fim') baixo += `<p class="portao-resposta ${e.ok ? '' : 'aviso'}">${esc(e.texto)}</p>`;
    if (aberto) {
      baixo += `<button type="button" class="botao" id="portao-fechar"${online ? '' : ' disabled'}>Fechar portão</button>`;
      baixo += st.portao_quieto ? '<p class="nota">Sem avisos até ele fechar.</p>'
        : '<button type="button" class="botao texto" id="portao-calar">Vou deixar aberto, não me avise</button>';
    } else {
      baixo += '<p class="nota">Por aqui só dá para fechar. Para abrir, use o carro, a TV ou o controle.</p>';
    }
  }
  c.innerHTML = `
    <div class="portao-estado ${aberto ? 'aberto' : ''}">${esc(nome)}${aberto && desde ? ' <span>' + esc(haQuanto(desde)) + '</span>' : ''}</div>
    <div class="portao-lido">${aberto && desde ? 'Desde ' + esc(quando(desde).replace(/^Hoje, /, 'as ').replace(/^Ontem, /, 'ontem, ')) + '. ' : ''}${esc(lido)}</div>
    ${baixo}`;
  document.getElementById('portao-fechar')?.addEventListener('click', () => { S.portao = { etapa: 'confirmar' }; atualizarPortao(); });
  document.getElementById('portao-nao')?.addEventListener('click', () => { S.portao = { etapa: '' }; atualizarPortao(); });
  document.getElementById('portao-sim')?.addEventListener('click', () => pedirAoPortao('fechar'));
  document.getElementById('portao-calar')?.addEventListener('click', () => pedirAoPortao('calar'));
}

async function pedirAoPortao(acao) {
  const id = Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
  const falhou = (texto) => { S.portao = { etapa: 'fim', ok: false, texto }; atualizarPortao(); };
  S.portao = { id, etapa: 'mandando', texto: 'Mandando ao Fire Stick…' };
  S.portao.espera = setTimeout(() => {
    if (S.portao.id !== id || S.portao.etapa !== 'mandando') return;
    // o pedido sai do banco: o portão não se mexe depois, quando o Fire Stick voltar
    set(r('pedidos/portao'), null).catch(() => {});
    falhou('O Fire Stick não respondeu, e o pedido foi cancelado. Confira se ele está ligado e com internet.');
  }, 15000);
  atualizarPortao();
  try {
    await set(r('pedidos/portao'), { id, acao, t: serverTimestamp() });
  } catch (e) {
    clearTimeout(S.portao.espera);
    if (S.portao.id === id) falhou('Não consegui mandar agora: confira a internet do celular.');
  }
}

// ---------- Linha do tempo ----------

function telaLinha() {
  app.innerHTML = `
  <div class="tela">
    <header class="topo">
      <div><div class="sub">Casa · Garagem</div><h1>Câmeras</h1></div>
      <span id="chip-portao">${chipPortao()}</span>
    </header>
    <main class="conteudo">
      ${cartaoAgora()}
      <section class="cartao resumo" aria-label="Resumo de hoje">
        <div class="rotulo">${ICONE.brilho}RESUMO DE HOJE · PELO CLAUDE</div>
        <p id="resumo-texto"></p>
        <div class="nota" id="resumo-conta" style="margin:10px 0 0"></div>
      </section>
      <div class="filtros" role="group" aria-label="Filtrar" id="filtros"></div>
      <div class="lista" id="lista"></div>
    </main>
    ${menu('linha')}
  </div>`;
  desenharLista();
  atualizarResumo();
  ouvirAgora();
}

function atualizarAgora() {
  const img = document.getElementById('agora-img');
  if (!img) return;
  const txt = document.getElementById('agora-texto');
  const leg = document.getElementById('agora-legenda');
  const a = S.agora;
  if (a && a.img) {
    const src = jpg(a.img);
    if (img.getAttribute('src') !== src) img.setAttribute('src', src);
    img.hidden = false;
    txt.hidden = true;
    const velha = Date.now() - (a.t || 0) > 40000;
    const atraso = velha ? 0 : atrasoDaFoto(a);
    img.classList.toggle('velha', velha);
    const selo = document.getElementById('agora-selo');
    if (selo) {
      selo.classList.toggle('atrasada', !!atraso);
      selo.querySelector('b').textContent = atraso ? 'HÁ ' + duracao(atraso).toUpperCase() : 'AGORA';
    }
    leg.textContent = velha
      ? 'Foto de ' + quando(a.t).replace(/^Hoje/, 'hoje').replace(/^Ontem/, 'ontem') + ' · ' + textoSemFoto()
      : atraso
        ? 'Esta imagem é de ' + duracao(atraso) + ' atrás: o vídeo da câmera atrasou na TV, que já está se acertando.'
        : 'Atualiza a cada 5 s enquanto a tela está aberta · ' + hhmmss(a.t);
  } else {
    img.hidden = true;
    txt.hidden = false;
    txt.textContent = textoSemFoto();
    leg.textContent = 'Atualiza a cada 5 s enquanto a tela está aberta';
  }
}

function atualizarResumo() {
  ouvirResumo();
  const conta = document.getElementById('resumo-conta');
  if (conta) {
    const g = Number(S.status?.eventos_hoje) || 0;
    const d = Number(S.status?.descartados_hoje) || 0;
    conta.textContent = g + d ? `Hoje o vigia olhou ${g + d} movimento${g + d === 1 ? '' : 's'} e guardou ${g}.` : '';
  }
  const p = document.getElementById('resumo-texto');
  if (!p) return;
  if (S.resumo?.texto) p.textContent = S.resumo.texto;
  else if (S.status?.claude === 'falta a chave') p.textContent = 'Coloque a chave do Claude na página de configuração da TV para ter o resumo do dia.';
  else p.textContent = (S.status?.eventos_hoje ? 'O resumo sai alguns minutos depois do primeiro movimento.' : 'Nenhum movimento registrado hoje até agora.');
}

function desenharLista() {
  const caixa = document.getElementById('lista');
  const filtros = document.getElementById('filtros');
  if (!caixa || !filtros) return;
  const todos = todosEventos();
  filtros.innerHTML = FILTROS.map((f) => {
    const n = f.id === 'tudo' ? 0 : todos.filter((e) => f.ve(etiquetasDe(e))).length;
    return `<button type="button" class="filtro" data-filtro="${f.id}" aria-pressed="${S.filtro === f.id}">${f.nome}${n ? ' ' + n : ''}</button>`;
  }).join('');
  const filtro = FILTROS.find((f) => f.id === S.filtro) || FILTROS[0];
  const lista = todos.filter((e) => filtro.ve(etiquetasDe(e)));
  let html = '';
  let dia = '';
  for (const e of lista) {
    const t = Number(e.t || e.id);
    const rd = rotuloDoDia(t);
    if (rd !== dia) { dia = rd; html += `<h2 class="dia">${rd}</h2>`; }
    const p = principal(e);
    html += `<a class="item" href="#evento/${esc(e.id)}">
      ${e.mini ? `<img class="mini" src="${jpg(e.mini)}" alt="">` : '<div class="mini"></div>'}
      <div class="item-txt">
        <div class="item-topo"><span class="hora">${hhmm(t)}</span>${tag(p)}</div>
        <div class="item-titulo">${esc(e.titulo || 'Movimento')}</div>
        <div class="item-desc">${esc(e.descricao || '')}</div>
      </div></a>`;
  }
  if (!lista.length) {
    html = `<div class="vazio-lista">${todos.length ? 'Nada com esse filtro nos eventos carregados.' : 'Nenhum movimento guardado ainda. Quando a câmera vir alguém, aparece aqui com o que o Claude viu.'}</div>`;
  }
  if (todos.length >= LOTE && S.temMais) html += '<button type="button" class="botao-mais" id="mais">Carregar mais</button>';
  caixa.innerHTML = html;
  filtros.querySelectorAll('[data-filtro]').forEach((b) => b.addEventListener('click', () => { S.filtro = b.dataset.filtro; desenharLista(); }));
  document.getElementById('mais')?.addEventListener('click', carregarMais);
}

async function carregarMais() {
  const ids = Object.keys({ ...S.antigos, ...S.eventos }).sort();
  if (!ids.length) return;
  const b = document.getElementById('mais');
  if (b) { b.disabled = true; b.textContent = 'Carregando…'; }
  try {
    const s = await get(query(r('eventos'), orderByKey(), endBefore(ids[0]), limitToLast(LOTE)));
    const v = s.val() || {};
    Object.assign(S.antigos, v);
    if (Object.keys(v).length < LOTE) S.temMais = false;
  } catch (e) {
    recado('Não consegui carregar mais agora.');
  }
  desenharLista();
}

// ---------- Evento ----------

function telaEvento(id) {
  const e = evento(id);
  // abre na melhor foto (a de quem apareceu), não na primeira, que às vezes sai com a lente ainda girando
  if (e && S.eventoAberto !== id) {
    S.foto = Number(e.melhor) || 0;
    S.eventoAberto = id;
    S.naoUtil = false;
    S.comparando = null;
  }
  if (!e) {
    app.innerHTML = `<div class="tela"><div class="evento"><a class="voltar" href="#linha">${ICONE.voltar}Linha do tempo</a><p class="meta">Carregando o evento…</p></div></div>`;
    buscarEvento(id).then((x) => {
      if (rota().id !== id) return;
      if (x) desenhar();
      else app.querySelector('.meta').textContent = 'Este evento não existe mais (pode ter sido apagado ou passado dos 30 dias).';
    });
    return;
  }
  const t = Number(e.t || id);
  const dur = e.fim ? Math.max(1, Math.round((e.fim - t) / 1000)) : null;
  const ets = etiquetasDe(e).sort((a, b) => PRIORIDADE.indexOf(a) - PRIORIDADE.indexOf(b));
  const tempos = Array.isArray(e.fotos_t) ? e.fotos_t : Object.values(e.fotos_t || {});
  const n = Number(e.fotos) || 1;
  const fotos = S.fotos[id];
  S.foto = Math.min(S.foto, n - 1);
  const atual = fotos?.[S.foto] ? jpg(fotos[S.foto]) : jpg(e.mini);
  app.innerHTML = `
  <div class="tela">
    <div class="evento">
      <a class="voltar" href="#linha">${ICONE.voltar}Linha do tempo</a>
      <div class="foto-grande" id="foto-grande">
        ${atual ? `<img src="${atual}" alt="Foto ${S.foto + 1} de ${n} do evento"${fotos ? '' : ' class="borrada"'}>` : ''}
        <span class="conta">${S.foto + 1} / ${n}</span>
        <button class="lado esq" type="button" aria-label="Foto anterior" data-passo="-1"></button>
        <button class="lado dir" type="button" aria-label="Próxima foto" data-passo="1"></button>
      </div>
      <div>
        <h1>${esc(e.titulo || 'Movimento')}</h1>
        <div class="meta">${esc(quando(t))} · ${esc(e.camera || 'Garagem')}${dur ? ' · ' + dur + ' s de movimento' : ''}${e.portao ? ' · portão ' + esc(e.portao) : ''}</div>
        <div class="tags">${ets.map((x) => tag(x)).join('')}</div>
      </div>
      <section class="cartao viu" aria-label="O que o Claude viu">
        <div class="rotulo">${ICONE.brilho}${e.analise === 'claude' ? 'O QUE O CLAUDE VIU' : 'SEM ANÁLISE'}</div>
        <p>${esc(e.descricao || '')}</p>
        <div class="por">${e.analise === 'claude' ? 'Claude ' + (NOME_MODELO[e.modelo] || 'Haiku') + ' · análise de ' + n + (n === 1 ? ' foto' : ' fotos') : 'O Fire Stick guardou as fotos sem o Claude olhar.'}</div>
      </section>
      <div id="comparacao"></div>
      <div>
        <div class="titulo-secao">${n === 1 ? 'A FOTO' : 'AS ' + n + ' FOTOS'}</div>
        <div class="tres">${Array.from({ length: n }, (_, i) => `
          <button type="button" data-foto="${i}" aria-current="${i === S.foto}" aria-label="Ver a foto ${i + 1}">
            ${fotos?.[i] ? `<img src="${jpg(fotos[i])}" alt="">` : '<img alt="">'}${tempos[i] ? hhmmss(tempos[i]) : ''}
          </button>`).join('')}
        </div>
        ${fotos ? '<button class="link" type="button" id="usar-foto">Usar esta foto para reconhecer os veículos da casa</button>' : ''}
      </div>
      <div id="nao-util"></div>
      <div class="acoes">
        <a class="botao" href="#perguntar/${esc(id)}">Perguntar sobre esta foto</a>
        <a class="botao linha" href="#linha">Ver a câmera agora</a>
        <button class="botao texto" type="button" id="apagar">Apagar este evento</button>
      </div>
    </div>
  </div>`;
  const mudar = (i) => { S.foto = (i + n) % n; desenhar(); };
  app.querySelectorAll('[data-foto]').forEach((b) => b.addEventListener('click', () => mudar(Number(b.dataset.foto))));
  app.querySelectorAll('[data-passo]').forEach((b) => b.addEventListener('click', () => mudar(S.foto + Number(b.dataset.passo))));
  let x0 = null;
  const fg = document.getElementById('foto-grande');
  fg.addEventListener('touchstart', (ev) => { x0 = ev.touches[0].clientX; }, { passive: true });
  fg.addEventListener('touchend', (ev) => {
    if (x0 === null) return;
    const dx = ev.changedTouches[0].clientX - x0;
    x0 = null;
    if (Math.abs(dx) > 40) mudar(S.foto + (dx < 0 ? 1 : -1));
  });
  desenharNaoUtil(id, e, ets);
  desenharComparacao(id);
  ouvir(desligar.tela, r('eventos/' + id + '/comparacao'), (s) => { S.comparacoes[id] = s.val(); desenharComparacao(id); });
  document.getElementById('usar-foto')?.addEventListener('click', async () => {
    if (!confirm('Usar a foto ' + (S.foto + 1) + ' para o Claude reconhecer os veículos da casa? Os dois precisam aparecer bem na lente da garagem.')) return;
    try {
      await salvarVeiculos(id, S.fotos[id][S.foto]);
      recado('Salvo. Em Ajustes dá para ver como o Claude descreveu cada um.');
    } catch (x) {
      recado('Não consegui salvar agora.');
    }
  });
  document.getElementById('apagar').addEventListener('click', async () => {
    if (!confirm('Apagar este evento e as fotos dele? Não dá para desfazer.')) return;
    try {
      await update(r(''), { ['eventos/' + id]: null, ['fotos/' + id]: null });
      esquecer(id);
      recado('Evento apagado.');
      location.hash = '#linha';
    } catch (x) {
      recado('Não consegui apagar agora.');
    }
  });
  if (!fotos) {
    get(r('fotos/' + id)).then((s) => {
      const v = s.val();
      S.fotos[id] = Array.isArray(v) ? v : Object.values(v || {});
      if (rota().tela === 'evento' && rota().id === id) desenhar();
    }).catch(() => {});
  }
}

/** "Não é útil": apaga o evento e ensina o vigia a não guardar movimentos parecidos. */
function desenharNaoUtil(id, e, ets) {
  const c = document.getElementById('nao-util');
  if (!c) return;
  if (!S.naoUtil) {
    c.innerHTML = '<button class="botao linha" type="button" id="abrir-nao-util">Não é útil</button>';
    document.getElementById('abrir-nao-util').addEventListener('click', () => { S.naoUtil = true; desenharNaoUtil(id, e, ets); document.getElementById('porque').focus(); });
    return;
  }
  c.innerHTML = `
  <form class="cartao util" id="form-nao-util">
    <strong>Não guardar mais assim</strong>
    <p>O vigia apaga este evento e deixa de guardar movimentos parecidos.</p>
    <label for="porque">Por quê? Nas suas palavras ajuda a acertar</label>
    <input id="porque" maxlength="140" autocomplete="off" placeholder="Ex.: só passou na rua" enterkeyhint="done">
    <div class="sugestoes-curtas">${['Nada se mexeu', 'Só passou na rua'].map((t) => `<button type="button" data-porque="${t}">${t}</button>`).join('')}</div>
    ${ets.includes('pessoa') ? '<p class="nota aviso" style="margin:0">O Claude não sabe quem é cada pessoa: ele deixa de guardar cenas parecidas com qualquer um, menos de madrugada (22h–6h).</p>' : ''}
    <button class="botao" type="submit">Não guardar mais assim</button>
    <button class="botao texto" type="button" id="fechar-nao-util">Cancelar</button>
  </form>`;
  c.querySelectorAll('[data-porque]').forEach((b) => b.addEventListener('click', () => { document.getElementById('porque').value = b.dataset.porque; }));
  document.getElementById('fechar-nao-util').addEventListener('click', () => { S.naoUtil = false; desenharNaoUtil(id, e, ets); });
  document.getElementById('form-nao-util').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    const motivo = document.getElementById('porque').value.trim();
    try {
      await update(r(''), {
        ['ajustes/ignorar/' + id]: { titulo: e.titulo || 'Movimento', descricao: String(e.descricao || '').slice(0, 200), motivo, t: serverTimestamp() },
        ['eventos/' + id]: null,
        ['fotos/' + id]: null,
        'pedidos/ajustes': serverTimestamp(),
      });
      esquecer(id);
      recado('Pronto: não guardo mais assim. Para desfazer, vá em Ajustes.');
      location.hash = '#linha';
    } catch (x) {
      recado('Não consegui salvar agora.');
    }
  });
}

function esquecer(id) {
  for (const o of [S.antigos, S.extra, S.fotos, S.comparacoes]) delete o[id];
}

/** O Haiku e o Sonnet olhando as mesmas fotos, com o mesmo pedido. */
function desenharComparacao(id) {
  const c = document.getElementById('comparacao');
  if (!c) return;
  const x = S.comparacoes[id];
  const pedindo = S.comparando && S.comparando.id === id && !(x && x.t > S.comparando.t - 60000);
  if (pedindo) {
    const demora = Date.now() - S.comparando.t > 60000;
    c.innerHTML = `<div class="nota" role="status">${demora ? 'A TV ainda não respondeu. O Fire Stick está ligado?' : 'O Haiku e o Sonnet estão olhando as mesmas fotos… (uns 20 s)'}</div>`;
    return;
  }
  if (x) {
    const lado = (k) => {
      const a = x[k];
      if (!a) return '';
      const et = etiquetasDe(a);
      return `<div class="lado-modelo"><div class="rotulo">${NOME_MODELO[k].toUpperCase()}</div>
        ${a.erro ? `<p>Não respondeu: ${esc(a.erro)}.</p>` : `<strong>${esc(a.titulo)}</strong><p>${esc(a.descricao)}</p>
        <div class="tags">${et.map(tag).join('')}<span class="tag">${a.relevante ? 'guardaria' : 'descartaria'}</span></div>
        <div class="por">certeza ${esc(a.certeza === 'media' ? 'média' : a.certeza)} · US$ ${Number(a.custo || 0).toFixed(4).replace('.', ',')}</div>`}</div>`;
    };
    c.innerHTML = `<section class="cartao viu" aria-label="Comparação">${x.erro ? `<p>Não consegui comparar: ${esc(x.erro)}.</p>` : lado('haiku') + lado('sonnet')}</section>`;
    return;
  }
  if (!tvNova()) { c.innerHTML = ''; return; }
  c.innerHTML = '<button class="link" type="button" id="comparar">Comparar o Haiku com o Sonnet nestas fotos (≈ US$ 0,01)</button>';
  document.getElementById('comparar').addEventListener('click', async () => {
    S.comparando = { id, t: Date.now() };
    desenharComparacao(id);
    setTimeout(() => desenharComparacao(id), 61000);
    try {
      await set(r('pedidos/comparar/' + id), serverTimestamp());
    } catch (e) {
      S.comparando = null;
      desenharComparacao(id);
      recado('Não consegui pedir agora.');
    }
  });
}

// ---------- Perguntar ----------

const SUGESTOES = ['Alguém veio hoje?', 'Teve entrega esta semana?', 'Alguém mexeu no portão de madrugada?', 'Que horas o BYD saiu e chegou hoje?'];

function telaPerguntar(sobre) {
  S.sobre = sobre;
  app.innerHTML = `
  <div class="tela">
    <header class="topo" style="padding-bottom:6px">
      <div><h1>Perguntar</h1><p>O Claude responde olhando o histórico das câmeras.</p></div>
    </header>
    <main class="conversa" id="conversa"></main>
    <div class="perguntar">
      <form id="form-pergunta" autocomplete="off">
        <label for="pergunta" class="so-leitor">Pergunta</label>
        <input id="pergunta" type="text" placeholder="Pergunte sobre as câmeras…" maxlength="400" enterkeyhint="send">
        <button type="submit" aria-label="Enviar pergunta">${ICONE.enviar}</button>
      </form>
    </div>
    ${menu('perguntar')}
  </div>`;
  document.getElementById('form-pergunta').addEventListener('submit', (e) => {
    e.preventDefault();
    const i = document.getElementById('pergunta');
    perguntar(i.value);
    i.value = '';
  });
  ouvir(desligar.tela, query(r('perguntas'), orderByKey(), limitToLast(30)), (s) => { S.perguntas = s.val() || {}; desenharConversa(); });
  ouvir(desligar.tela, r('pedidos/perguntas'), (s) => { S.pendentes = s.val() || {}; desenharConversa(); });
  const relogio = setInterval(desenharConversa, 15000);
  desligar.tela.push(() => clearInterval(relogio));
  if (sobre) buscarEvento(sobre).then(desenharConversa);
  desenharConversa();
}

function cartaoRef(id) {
  const e = evento(id);
  if (!e && !faltam.has(id)) { buscarEvento(id).then((x) => { if (x && rota().tela === 'perguntar') desenharConversa(); }); }
  const t = Number(e?.t || id);
  return `<a class="ref" href="#evento/${esc(id)}">${e?.mini ? `<img src="${jpg(e.mini)}" alt="">` : '<div class="sem"></div>'}
    <div><strong>${esc(quando(t))}</strong><br><span>${esc(e?.titulo || 'Evento')}</span></div></a>`;
}

function desenharConversa() {
  const c = document.getElementById('conversa');
  if (!c) return;
  const perto = window.innerHeight + window.scrollY >= document.body.scrollHeight - 80;
  const itens = { ...S.perguntas };
  for (const [id, p] of Object.entries(S.pendentes)) if (!itens[id]) itens[id] = { ...p, pendente: true };
  const ids = Object.keys(itens).sort();
  let html = '';
  if (S.sobre) {
    const e = evento(S.sobre);
    html += `<div class="sobre">Sobre: ${esc(e ? quando(Number(e.t || S.sobre)) + ' · ' + (e.titulo || '') : 'o evento')}<button type="button" id="tirar-sobre" aria-label="Perguntar sem ser sobre este evento">×</button></div>`;
  }
  for (const id of ids) {
    const p = itens[id];
    html += `<div class="eu">${esc(p.texto)}</div>`;
    if (p.pendente) {
      const t = typeof p.t === 'number' ? p.t : Date.now();
      const demora = Date.now() - t > 45000;
      html += `<div class="claude esperando">${demora ? 'A TV ainda não respondeu. O Fire Stick está ligado e com o app Casa atualizado?' : 'O Claude está olhando…'}</div>`;
    } else {
      const refs = (Array.isArray(p.eventos) ? p.eventos : Object.values(p.eventos || {})).slice(0, 4);
      html += `<div class="claude">${esc(p.resposta || '')}${refs.length ? `<div class="refs">${refs.map(cartaoRef).join('')}</div>` : ''}</div>`;
    }
  }
  if (!ids.length) {
    html += '<div class="claude">Pergunte o que quiser sobre o que a câmera viu: quem veio, quando o BYD saiu, se teve entrega… Eu respondo pelo histórico dos últimos 7 dias.</div>';
  }
  html += `<div class="sugestoes"><div class="titulo-secao">SUGESTÕES</div><div>${(S.sobre ? ['O que está acontecendo nesta foto?', 'Essa pessoa já veio antes?'] : SUGESTOES).map((s) => `<button type="button" data-sugestao="${esc(s)}">${esc(s)}</button>`).join('')}</div></div>`;
  c.innerHTML = html;
  c.querySelectorAll('[data-sugestao]').forEach((b) => b.addEventListener('click', () => perguntar(b.dataset.sugestao)));
  document.getElementById('tirar-sobre')?.addEventListener('click', () => { location.hash = '#perguntar'; });
  if (perto) window.scrollTo(0, document.body.scrollHeight);
}

async function perguntar(texto) {
  texto = String(texto || '').trim();
  if (!texto) return;
  const p = { texto, t: serverTimestamp() };
  if (S.sobre) p.evento = S.sobre;
  try {
    await push(r('pedidos/perguntas'), p);
    setTimeout(() => window.scrollTo(0, document.body.scrollHeight), 50);
  } catch (e) {
    recado('Não consegui mandar a pergunta agora.');
  }
}

// ---------- Ajustes ----------

function aviso(id) {
  const a = AVISOS.find((x) => x.id === id);
  return typeof S.avisos[id] === 'boolean' ? S.avisos[id] : a.padrao;
}

function telaAjustes() {
  const st = S.status || {};
  app.innerHTML = `
  <div class="tela">
    <header class="topo"><div><h1>Ajustes</h1></div></header>
    <main class="conteudo" style="gap:20px">
      <section aria-labelledby="t-avisos">
        <h2 id="t-avisos" class="titulo-secao">AVISAR NO CELULAR QUANDO</h2>
        <div class="grupo">${AVISOS.map((a) => `
          <div class="chave"><span id="r-${a.id}">${esc(a.nome)}</span>
            <button type="button" class="interruptor" role="switch" aria-checked="${aviso(a.id)}" aria-labelledby="r-${a.id}" data-aviso="${a.id}"><span></span></button>
          </div>`).join('')}
        </div>
        <p class="nota" id="nota-push"></p>
        <button type="button" class="botao linha" id="ativar-push" style="margin-top:10px" hidden>Ativar os avisos neste celular</button>
      </section>
      <section aria-labelledby="t-portao">
        <h2 id="t-portao" class="titulo-secao">PORTÃO</h2>
        <div id="aj-portao"></div>
      </section>
      <section aria-labelledby="t-veiculos">
        <h2 id="t-veiculos" class="titulo-secao">VEÍCULOS DA CASA</h2>
        <div id="veiculos"></div>
      </section>
      <section aria-labelledby="t-ignorar">
        <h2 id="t-ignorar" class="titulo-secao">O QUE NÃO GUARDAR</h2>
        <div id="ignorar"></div>
      </section>
      <section aria-labelledby="t-quem">
        <h2 id="t-quem" class="titulo-secao">QUEM OLHA AS FOTOS</h2>
        <div id="quem"></div>
      </section>
      <section aria-labelledby="t-uso">
        <h2 id="t-uso" class="titulo-secao">ESPAÇO E CUSTO ESTE MÊS</h2>
        <div class="uso" id="uso"></div>
      </section>
      <section aria-labelledby="t-cam">
        <h2 id="t-cam" class="titulo-secao">CÂMERAS</h2>
        <div class="camera">
          <div class="icone">${ICONE.camera('#E8EDF4', 24)}</div>
          <div style="flex:1;min-width:0"><div class="nome">Garagem</div><div class="estado" id="cam-estado"></div></div>
          <span id="cam-chip"></span>
        </div>
      </section>
      <button type="button" class="sair" id="sair">Sair</button>
      <div class="rodape" id="rodape"></div>
    </main>
    ${menu('ajustes')}
  </div>`;
  app.querySelectorAll('[data-aviso]').forEach((b) => b.addEventListener('click', async () => {
    const id = b.dataset.aviso;
    const novo = !aviso(id);
    S.avisos = { ...S.avisos, [id]: novo };
    b.setAttribute('aria-checked', String(novo));
    try {
      await set(r('ajustes/avisos/' + id), novo);
    } catch (e) {
      recado('Não consegui salvar agora.');
    }
    if (novo && id !== 'madrugada' && S.push !== 'ligado') garantirAvisos(true);
  }));
  document.getElementById('ativar-push').addEventListener('click', () => garantirAvisos(true));
  document.getElementById('sair').addEventListener('click', async () => {
    if (!confirm('Sair deste celular? Os avisos param de chegar aqui.')) return;
    await apagarInscricao();
    await signOut(S.auth);
  });
  atualizarAjustesUso();
  atualizarNotaPush();
  desenharAjPortao();
  atualizarIgnorar();
  atualizarQuemOlha();
  desenharVeiculos();
  ouvir(desligar.tela, r('ajustes/veiculos'), (s) => { S.veiculos = s.val(); desenharVeiculos(); });
}

/** Os avisos do portão: esquecido aberto e aberto de madrugada (os mesmos padrões do app da TV). */
function desenharAjPortao() {
  const c = document.getElementById('aj-portao');
  if (!c) return;
  if (!tvPortao()) {
    c.innerHTML = '<div class="uso"><div class="nota" style="margin:0">Os avisos de portão esquecido aberto e de saída de madrugada precisam do app da TV novo: ≡ › Procurar atualização do app.</div></div>';
    return;
  }
  const st = S.status || {};
  const a = { esquecido: true, minutos: 10, madrugada: true, de: 23, ate: 5, ...S.ajPortao };
  const chave = (id, nome, det, ligado) => `<div class="chave"><span id="p-${id}">${nome}<small>${det}</small></span>
      <button type="button" class="interruptor" role="switch" aria-checked="${ligado}" aria-labelledby="p-${id}" data-portao="${id}"><span></span></button></div>`;
  const opcoes = (vs, v, f) => [...new Set([...vs, v])].sort((x, y) => x - y).map((x) => `<option value="${x}"${x === v ? ' selected' : ''}>${f(x)}</option>`).join('');
  const horas = (vs, v) => vs.map((x) => `<option value="${x}"${x === v ? ' selected' : ''}>${x}h</option>`).join('');
  c.innerHTML = `<div class="grupo">
      ${chave('esquecido', 'Esquecido aberto', 'Avisa com a foto de agora; pelo aviso dá para fechar', a.esquecido)}
      ${a.esquecido ? `<div class="chave"><label for="p-min">Avisar depois de</label><select id="p-min">${opcoes([5, 10, 15, 30, 60], a.minutos, (x) => (x === 60 ? '1 hora' : x + ' minutos'))}</select></div>` : ''}
      ${chave('madrugada', 'Saída de madrugada', 'Quando o portão abre, e quando a moto ou o BYD sai', a.madrugada)}
      ${a.madrugada ? `<div class="chave"><span>Entre</span><span class="horas"><select id="p-de" aria-label="Começa às">${horas([20, 21, 22, 23, 0, 1], a.de)}</select> e <select id="p-ate" aria-label="Termina às">${horas([3, 4, 5, 6, 7], a.ate)}</select></span></div>` : ''}
    </div>
    <p class="nota">Ligação com o portão: ${esc(st.portao_ligacao || 'pela nuvem da Tuya')}.${st.portao_via === 'casa' ? '' : ` ${Number(st.tuya_mes) || 0} consultas à nuvem neste mês, de 26 mil do plano grátis.`}</p>`;
  const gravar = async (o) => {
    S.ajPortao = { ...S.ajPortao, ...o };
    desenharAjPortao();
    try {
      await update(r('ajustes/portao'), o);
      avisarTv();
    } catch (e) {
      recado('Não consegui salvar agora.');
    }
  };
  c.querySelectorAll('[data-portao]').forEach((b) => b.addEventListener('click', () => {
    const novo = !a[b.dataset.portao];
    gravar({ [b.dataset.portao]: novo });
    if (novo && S.push !== 'ligado') garantirAvisos(true);
  }));
  const numero = (id, campo) => document.getElementById(id)?.addEventListener('change', (e) => gravar({ [campo]: Number(e.target.value) }));
  numero('p-min', 'minutos');
  numero('p-de', 'de');
  numero('p-ate', 'ate');
}

function desenharVeiculos() {
  const c = document.getElementById('veiculos');
  if (!c) return;
  const v = S.veiculos;
  if (!v?.foto) {
    c.innerHTML = '<div class="uso"><div class="nota" style="margin:0">Nenhuma foto salva ainda. Abra um evento em que o carro e a moto apareçam parados e toque em Usar esta foto para reconhecer os veículos da casa.</div></div>';
    return;
  }
  const l = v.lista || {};
  const linha = (id) => `<div class="veiculo"><strong>${esc(l[id]?.nome || ROTULOS[id])}</strong><span>${l[id] ? esc(l[id].aparece ? l[id].como || 'salvo' : 'não aparece nesta foto') : '…'}</span></div>`;
  c.innerHTML = `<div class="uso">
    <img class="foto-veiculos" src="${jpg(v.foto)}" alt="A garagem com os veículos da casa">
    ${linha('byd')}<div class="divisor"></div>${linha('moto_casa')}
  </div>
  <p class="nota">${v.pronta ? 'O Claude compara cada movimento com esta foto. Para trocar, abra um evento em que os dois apareçam.' : tvNova() ? 'O Claude está olhando a foto…' : 'Foto salva. O Claude passa a usar quando o app da TV for atualizado (≡ › Procurar atualização do app).'}</p>`;
}

function atualizarIgnorar() {
  const c = document.getElementById('ignorar');
  if (!c) return;
  const ids = Object.keys(S.ignorar).sort().reverse();
  if (!ids.length) {
    c.innerHTML = '<div class="uso"><div class="nota" style="margin:0">Nada ainda. Num evento sem importância, toque em Não é útil: o vigia aprende e deixa de guardar movimentos parecidos.</div></div>';
    return;
  }
  c.innerHTML = `<div class="grupo">${ids.map((id) => `<div class="chave"><span>${esc(S.ignorar[id].titulo)}${S.ignorar[id].motivo ? `<small>${esc(S.ignorar[id].motivo)}</small>` : ''}</span>
    <button type="button" class="tirar" data-tirar="${esc(id)}" aria-label="Voltar a guardar: ${esc(S.ignorar[id].titulo)}">×</button></div>`).join('')}</div>
    <p class="nota">Toque no × para voltar a guardar movimentos assim.${ids.length > 15 ? ' Valem os 15 mais novos.' : ''}</p>`;
  c.querySelectorAll('[data-tirar]').forEach((b) => b.addEventListener('click', async () => {
    try {
      await set(r('ajustes/ignorar/' + b.dataset.tirar), null);
      avisarTv();
    } catch (e) {
      recado('Não consegui salvar agora.');
    }
  }));
}

/** A conta de cada escolha, com o ritmo e o custo de verdade quando a TV já mediu. */
function custoDosModos() {
  const st = S.status || {};
  const h = Number(st.haiku_media) || 0.0007;
  const s = Number(st.sonnet_media) || 0.013;
  const parte = Number(st.haiku_n) >= 20 ? Math.min(1, (Number(st.duvidas_mes) || 0) / st.haiku_n) : 0.15;
  const por = { haiku: h, duvida: h + parte * s, sonnet: s };
  const ritmo = Number(st.ritmo) || 0;
  const texto = (id) => (ritmo ? `≈ ${dinheiro(ritmo * 30 * por[id])} por mês` : `≈ ${dinheiro(100 * por[id])} a cada 100 movimentos`);
  return { ritmo, texto };
}

function atualizarQuemOlha() {
  const c = document.getElementById('quem');
  if (!c) return;
  if (!tvNova()) {
    c.innerHTML = '<div class="uso"><div class="nota" style="margin:0">Hoje é o Haiku 5.5. Para escolher o Sonnet, atualize o app da TV: ≡ › Procurar atualização do app.</div></div>';
    return;
  }
  const st = S.status || {};
  const modo = MODOS.some((m) => m.id === S.claude.modo) ? S.claude.modo : 'haiku';
  const teto = Number(S.claude.teto) || 20;
  const conta = custoDosModos();
  c.innerHTML = `<div class="grupo" role="radiogroup" aria-labelledby="t-quem">${MODOS.map((m) => `
      <button type="button" class="escolha" role="radio" aria-checked="${m.id === modo}" data-modo="${m.id}"><i></i>
        <span><strong>${m.nome}</strong><small>${m.det} · ${conta.texto(m.id)}</small></span></button>`).join('')}
      ${modo === 'haiku' ? '' : `<div class="chave"><label for="teto">Teto do Sonnet por mês</label>
        <select id="teto">${[5, 10, 20, 30, 50].map((v) => `<option value="${v}"${v === teto ? ' selected' : ''}>US$ ${v}</option>`).join('')}</select></div>`}
    </div>
    <p class="nota">${conta.ritmo ? `Conta com o seu ritmo: ${Math.round(conta.ritmo)} movimentos por dia.` : 'A conta por mês aparece depois de um dia inteiro de uso.'}${modo === 'haiku' ? '' : ` O Sonnet já gastou ${dinheiro(st.sonnet_mes)} neste mês; no teto, tudo volta para o Haiku.`}</p>
    ${modo !== 'haiku' && st.sonnet_erro ? `<p class="nota aviso">O Sonnet não respondeu (${esc(st.sonnet_erro)}): ficou a análise do Haiku.</p>` : ''}`;
  const gravar = async (o) => {
    S.claude = { ...S.claude, ...o };
    atualizarQuemOlha();
    try {
      await update(r('ajustes/claude'), o);
      avisarTv();
    } catch (e) {
      recado('Não consegui salvar agora.');
    }
  };
  c.querySelectorAll('[data-modo]').forEach((b) => b.addEventListener('click', () => gravar({ modo: b.dataset.modo })));
  document.getElementById('teto')?.addEventListener('change', (e) => gravar({ teto: Number(e.target.value) }));
}

function atualizarAjustesUso() {
  const uso = document.getElementById('uso');
  if (!uso) return;
  const st = S.status || {};
  const usado = Number(st.armazenamento) || 0;
  const pct = Math.min(100, Math.max(usado > 0 ? 1 : 0, (usado / 1073741824) * 100));
  uso.innerHTML = `
    <div>
      <div class="linha-uso"><span>Fotos no Firebase</span><span>${mb(usado)} de 1 GB</span></div>
      <div class="barra"><div style="width:${pct.toFixed(1)}%"></div></div>
      <div class="nota" style="margin:6px 0 0">Grátis até 1 GB. As fotos mais antigas que 30 dias saem sozinhas.</div>
    </div>
    <div class="divisor"></div>
    <div class="linha-uso"><span>Análises do Claude</span><span>${Number(st.analises_mes) || 0} · ≈ ${dinheiro(st.custo_mes)}</span></div>
    ${st.claude && st.claude !== 'ok' ? `<div class="nota aviso" style="margin:0">Claude: ${esc(st.claude === 'falta a chave' ? 'falta a chave da API na página de configuração da TV' : st.claude)}</div>` : ''}`;
  const online = vigiaOnline() && st.vendo;
  const estado = document.getElementById('cam-estado');
  const chip = document.getElementById('cam-chip');
  if (estado) {
    let t;
    if (!S.status) t = 'Esperando o Fire Stick…';
    else if (!vigiaOnline()) t = 'Fire Stick sem sinal ' + haQuanto(st.vigia || 0);
    else if (st.vendo) t = 'Vigiada pelo Fire Stick · ' + (st.pausas_24h ? st.pausas_24h + ' pausa(s) em 24 h' : 'sem pausas');
    else t = st.camera || 'sem imagem';
    estado.textContent = t;
  }
  if (chip) chip.innerHTML = online ? '<span class="chip verde"><i></i>Online</span>' : '<span class="chip laranja"><i></i>Offline</span>';
  const rod = document.getElementById('rodape');
  if (rod && S.status) rod.textContent = `App da TV v${st.versao || '?'} · último sinal ${haQuanto(st.vigia || 0)}` + (st.qps ? ` · ${String(st.qps).replace('.', ',')} imagens/s` : '') +
    (st.vendo && st.motor ? ` · ${st.motor}` : '') + (st.vendo && Number(st.atraso) >= 2000 ? ` · vídeo ${duracao(Number(st.atraso))} atrasado` : '');
}

// ---------- avisos no celular (Web Push, pelo navegador) ----------

async function hashCurto(texto) {
  const d = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(texto));
  return Array.from(new Uint8Array(d)).slice(0, 12).map((b) => b.toString(16).padStart(2, '0')).join('');
}

function mesmaChave(sub, chave) {
  const k = sub?.options?.applicationServerKey;
  if (!k) return true;
  const a = new Uint8Array(k);
  return a.length === chave.length && a.every((v, i) => v === chave[i]);
}

function atualizarNotaPush() {
  const n = document.getElementById('nota-push');
  const b = document.getElementById('ativar-push');
  if (!n) return;
  const msgs = {
    ligado: 'Os avisos chegam neste celular pelo navegador, com a foto.',
    desligado: 'Os avisos ainda não estão ligados neste celular.',
    bloqueado: 'O navegador bloqueou os avisos deste site. Libere em ⋮ › Configurações › Configurações do site › Notificações.',
    'sem suporte': 'Este navegador não recebe avisos. No Android, use o Chrome.',
    'sem chave': 'O Fire Stick ainda não mandou a chave dos avisos: confira se o app Casa da TV está atualizado e ligado.',
    verificando: 'Os avisos chegam pelo navegador do celular, com a foto.',
  };
  n.textContent = msgs[S.push] || msgs.verificando;
  n.classList.toggle('aviso', S.push === 'bloqueado' || S.push === 'sem chave');
  if (b) b.hidden = !(S.push === 'desligado');
}

/** Liga (ou confere) a inscrição deste celular. [pedir] = pode mostrar a pergunta de permissão do navegador. */
async function garantirAvisos(pedir) {
  try {
    if (!('serviceWorker' in navigator) || !('PushManager' in window) || !('Notification' in window)) { S.push = 'sem suporte'; return; }
    if (Notification.permission === 'denied') { S.push = 'bloqueado'; return; }
    if (!S.pushChave) { S.push = 'sem chave'; return; }
    if (Notification.permission !== 'granted') {
      if (!pedir) { S.push = 'desligado'; return; }
      const p = await Notification.requestPermission();
      if (p !== 'granted') { S.push = p === 'denied' ? 'bloqueado' : 'desligado'; return; }
    }
    const reg = await navigator.serviceWorker.ready;
    const chave = bytesDe(S.pushChave);
    let sub = await reg.pushManager.getSubscription();
    if (sub && !mesmaChave(sub, chave)) { await sub.unsubscribe(); sub = null; }
    if (!sub) sub = await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: chave });
    const j = sub.toJSON();
    const id = await hashCurto(j.endpoint);
    await set(r('push/inscricoes/' + id), {
      endpoint: j.endpoint, p256dh: j.keys.p256dh, auth: j.keys.auth, t: serverTimestamp(),
      aparelho: (navigator.userAgentData?.platform || '') + ' ' + (navigator.userAgentData?.brands?.map((b) => b.brand).filter((b) => !/Not/.test(b)).join('/') || 'navegador'),
    });
    localStorage.setItem('casa_push_id', id);
    S.push = 'ligado';
    if (pedir) recado('Pronto: os avisos chegam neste celular.');
  } catch (e) {
    S.push = 'desligado';
    if (pedir) recado('Não consegui ligar os avisos: ' + (e?.message || e));
  } finally {
    atualizarNotaPush();
  }
}

async function apagarInscricao() {
  try {
    const id = localStorage.getItem('casa_push_id');
    if (id) await set(r('push/inscricoes/' + id), null);
    const reg = await navigator.serviceWorker?.getRegistration();
    const sub = await reg?.pushManager.getSubscription();
    if (sub) await sub.unsubscribe();
    localStorage.removeItem('casa_push_id');
  } catch (e) { /* tudo bem */ }
}

// ---------- começo ----------

document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible' && S.uid && ['linha', 'portao'].includes(rota().tela)) {
    set(r('pedidos/agora'), serverTimestamp()).catch(() => {});
    atualizarAgora();
    atualizarPortao();
  }
});

if ('serviceWorker' in navigator) {
  navigator.serviceWorker.register('sw.js').catch(() => {});
  navigator.serviceWorker.addEventListener('message', (e) => {
    // o que o aviso abre: "evento/<id>" ou "portao" (o service worker antigo mandava só o id)
    const x = String(e.data?.abrir || '');
    if (x) location.hash = '#' + (/^\d+$/.test(x) ? 'evento/' + x : x);
  });
}

configDoLink();
const cfg = lerConfig();
if (!cfg) {
  telaConfigurar();
} else {
  try {
    const fb = initializeApp({ apiKey: cfg.apiKey, databaseURL: cfg.databaseURL });
    S.auth = getAuth(fb);
    S.db = getDatabase(fb);
    onAuthStateChanged(S.auth, (u) => {
      if (u) entrou(u);
      else { S.uid = null; telaEntrar(); }
    });
  } catch (e) {
    telaConfigurar('A configuração guardada não funcionou (' + (e?.message || e) + '). Abra o site de novo pelo link da TV.');
  }
}
