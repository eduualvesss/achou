import {money,discount,filterOffers,safeLink,safeImage,risks,pitch,timeAgo,isShareableStore,isRareLowestPrice,buildOfferShareData,buildAmazonSupportShareData,classifyAmazonInput,isAmazonMobileShortLink,buildShopeeSupportShareData,classifyShopeeInput,isShopeeShortLink,normalizeStoreSearchTerm} from './domain.js';

const $=id=>document.getElementById(id);
const NS='http://www.w3.org/2000/svg';
const PAGE_STEP=20;
const POLL_MS=5*60*1000;
const COLLECT_INTERVAL_MS=30*60*1000;
const motion=matchMedia('(prefers-reduced-motion: reduce)');
const calm=()=>motion.matches;

const DEFAULT_AMAZON_SHORTCUTS=[
  {id:'deals',label:'Ofertas do Dia',path:'/api/amazon/go?shortcut=deals'},
  {id:'bestsellers',label:'Mais Vendidos',path:'/api/amazon/go?shortcut=bestsellers'},
  {id:'celulares',label:'Celulares',path:'/api/amazon/go?q=smartphone'},
  {id:'informatica',label:'Informática',path:'/api/amazon/go?q=notebook+ssd+monitor'},
  {id:'casa',label:'Casa & Cozinha',path:'/api/amazon/go?q=air+fryer+cafeteira'},
  {id:'games',label:'Games',path:'/api/amazon/go?q=playstation+nintendo+xbox'},
];

const DEFAULT_SHOPEE_SHORTCUTS=[
  {id:'daily',label:'Ofertas do Dia',path:'/api/shopee/go?shortcut=daily'},
  {id:'deals',label:'Ofertas Relâmpago',path:'/api/shopee/go?shortcut=deals'},
  {id:'coupons',label:'Cupons do Dia',path:'/api/shopee/go?shortcut=coupons'},
  {id:'official',label:'Shopee Oficial',path:'/api/shopee/go?shortcut=official'},
  {id:'celulares',label:'Celulares',path:'/api/shopee/go?q=smartphone'},
  {id:'informatica',label:'Informática',path:'/api/shopee/go?q=notebook+ssd+monitor'},
  {id:'casa',label:'Casa & Cozinha',path:'/api/shopee/go?q=air+fryer+cafeteira'},
];

const state={
  items:[],
  categories:new Set(),
  stores:new Set(),
  hot:false,
  onlyWithCoupon:false,
  onlyFreeShipping:false,
  savedOnly:false,
  limit:PAGE_STEP,
  mode:'demo',
  loaded:false,
  fresh:new Set(),
  pending:null,
  snapshot:'',
  collecting:false,
  searching:false,
  searchTerm:'',
  searchPages:new Map(),
  collection:null,
  lastCollectAt:0,
  lastFetchedAt:null,
  amazon:{enabled:true,shareEnabled:true,shortcuts:DEFAULT_AMAZON_SHORTCUTS},
  amazonTouched:false,
  shopee:{enabled:true,shareEnabled:true,shortcuts:DEFAULT_SHOPEE_SHORTCUTS},
  shopeeTouched:false,
  deepLinkHandled:false,
  resolvedAmazonLinks:new Map(),
  resolvedShopeeLinks:new Map(),
  availableStores:['Amazon','Shopee'],
};

const OFFERS_CACHE_KEY='acho:offers_cache_v3';
const OFFERS_CACHE_MAX_AGE_MS=1800_000;
function readCachedOffers(){
  try{
    localStorage.removeItem('acho:offers_cache_v1');
    localStorage.removeItem('acho:offers_cache_v2');
    const raw=localStorage.getItem(OFFERS_CACHE_KEY);
    if(!raw)return null;
    const parsed=JSON.parse(raw);
    if(!parsed||!Array.isArray(parsed.offers)||!parsed.offers.length)return null;
    if(!Number.isFinite(parsed.cachedAt)||Date.now()-parsed.cachedAt>OFFERS_CACHE_MAX_AGE_MS)return null;
    return parsed;
  }catch{return null}
}
function saveCachedOffers(data){
  if(!data||data.mode!=='live'||!Array.isArray(data.offers)||!data.offers.length)return;
  try{
    localStorage.setItem(OFFERS_CACHE_KEY,JSON.stringify({
      cachedAt:Date.now(),
      fetchedAt:data.fetchedAt,
      mode:'live',
      amazon:data.amazon,
      shopee:data.shopee,
      offers:data.offers.slice(0,500),
    }));
  }catch{}
}

const cache=new Map();
const vtNames=new Map();
const SAVED_KEY='acho:saved';
const LEGACY_SAVED_KEY=['ach','ou:saved'].join('');
let saved=new Set();
try{
  let raw=localStorage.getItem(SAVED_KEY);
  if(!raw){
    const legacy=localStorage.getItem(LEGACY_SAVED_KEY);
    if(legacy){raw=legacy;localStorage.setItem(SAVED_KEY,legacy);localStorage.removeItem(LEGACY_SAVED_KEY)}
  }
  const value=JSON.parse(raw||'[]');
  if(Array.isArray(value))saved=new Set(value.filter(x=>typeof x==='string'));
}catch{}

const riskLabels={BAIXO:'Baixo risco',MODERADO:'Risco moderado',ALTO:'Alto risco',INDETERMINADO:'Risco indeterminado'};
const drawings={headphones:'<path d="M9 29v-5a15 15 0 0 1 30 0v5"/><rect x="7" y="25" width="9" height="15" rx="4"/><rect x="32" y="25" width="9" height="15" rx="4"/>',watch:'<rect x="15" y="13" width="18" height="22" rx="5"/><path d="M19 13V4h10v9M19 35v9h10v-9M24 18v7l4 3"/>',keyboard:'<rect x="3" y="13" width="42" height="23" rx="4"/><path d="M8 20h32M8 26h32M13 31h22"/>',coffee:'<path d="M11 9h26v33H11zM16 15h16M18 25h12v9H18zM24 19v5"/>',gamepad:'<path d="M12 14h24c7 0 12 18 7 22-4 4-9-6-13-6H18c-4 0-9 10-13 6-5-4 0-22 7-22zM10 23h12M16 17v12M33 20h1M39 25h1"/>',shoe:'<path d="M5 28l13-2 6-15 8 13 11 6v9H5zM5 34h38M22 22l7 4M19 26l7 4"/>',bottle:'<rect x="14" y="15" width="20" height="27" rx="5"/><path d="M19 15V6h10v9M18 25h12M18 30h12"/>',monitor:'<rect x="4" y="7" width="40" height="28" rx="3"/><path d="M24 35v7M14 42h20"/>',speaker:'<circle cx="24" cy="24" r="14"/><circle cx="24" cy="24" r="4"/><path d="M14 14a14 14 0 0 1 20 0M10 24a14 14 0 0 0 28 0"/>',ereader:'<rect x="10" y="6" width="28" height="36" rx="4"/><path d="M15 14h18M15 20h18M15 26h12M22 36h4"/>',tvstick:'<rect x="13" y="10" width="22" height="28" rx="4"/><path d="M19 10V5h10v5M24 22l5 3-5 3z"/>',ssd:'<rect x="8" y="12" width="32" height="24" rx="3"/><path d="M14 36v5M20 36v5M26 36v5M32 36v5M14 19h10M14 25h18"/>',gpu:'<rect x="5" y="13" width="38" height="22" rx="4"/><circle cx="17" cy="24" r="5"/><circle cx="31" cy="24" r="5"/><path d="M5 20H2M5 28H2"/>',tag:'<path d="M6 9h19l17 17-17 16L6 25z"/><circle cx="15" cy="18" r="3"/>'};
const categoryDrawing={'Tecnologia':'headphones','Informática':'keyboard','Computadores':'monitor','Celulares e smartphones':'headphones','Eletrodomésticos':'coffee','Casa e decoração':'coffee','Games':'gamepad','Moda':'shoe','Beleza':'bottle','Áudio e vídeo':'tvstick','Esporte e lazer':'bottle','Ferramentas':'tag'};

function inferDrawingKey(o){
  if(o.icon&&drawings[o.icon])return o.icon;
  const t=String(o.title||'').toLowerCase();
  if(/\b(echo\s?(dot|pop|show)|alexa|smart speaker)\b/.test(t))return 'speaker';
  if(/\bkindle\b/.test(t))return 'ereader';
  if(/\b(fire\s?tv|streaming|chromecast)\b/.test(t))return 'tvstick';
  if(/\b(ssd|nvme)\b/.test(t))return 'ssd';
  if(/\b(rtx|geforce|radeon|placa de v[ií]deo)\b/.test(t))return 'gpu';
  if(/\b(monitor|smart\s?tv|oled|qled)\b/.test(t))return 'monitor';
  return categoryDrawing[o.category]||'tag';
}

const icons={
  heart:'<path d="M12 20s-7-4.4-7-10a4 4 0 0 1 7-2.6A4 4 0 0 1 19 10c0 5.6-7 10-7 10z"/>',
  arrow:'<path d="M7 17 17 7M9 7h8v8"/>',
  ticket:'<path d="M3 9V6h18v3a3 3 0 0 0 0 6v3H3v-3a3 3 0 0 0 0-6z"/><path d="M14 6v2M14 11v2M14 16v2"/>',
  shield:'<path d="M12 3 5 6v6c0 4.4 3 7.7 7 9 4-1.3 7-4.6 7-9V6z"/>',
  alert:'<path d="M12 4 2.8 20h18.4z"/><path d="M12 10v4M12 17h.01"/>',
  refresh:'<path d="M20 11a8 8 0 1 0-2.3 5.7M20 5v6h-6"/>',
  sparkle:'<path d="M12 3c.6 4.6 3.4 7.4 8 8-4.6.6-7.4 3.4-8 8-.6-4.6-3.4-7.4-8-8 4.6-.6 7.4-3.4 8-8z"/>',
  close:'<path d="M6 6l12 12M18 6 6 18"/>',
  update:'<circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3 2"/>',
  store:'<path d="M4 9h16l-1.5-4h-13zM5 9v10h14V9M10 19v-5h4v5"/>',
  search:'<circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/>',
  truck:'<path d="M3 7h11v9H3zM14 10h4l3 3v3h-7"/><circle cx="7" cy="17.5" r="1.8"/><circle cx="17" cy="17.5" r="1.8"/>',
  star:'<path d="m12 3.5 2.6 5.3 5.9.9-4.3 4.1 1 5.8-5.2-2.7-5.2 2.7 1-5.8-4.3-4.1 5.9-.9z"/>',
  bag:'<path d="M5 8h14l-1 12H6zM9 8V6a3 3 0 0 1 6 0v2"/>',
  globe:'<circle cx="12" cy="12" r="8.5"/><path d="M3.5 12h17M12 3.5c2.5 2.6 3.5 5.4 3.5 8.5s-1 5.9-3.5 8.5c-2.5-2.6-3.5-5.4-3.5-8.5s1-5.9 3.5-8.5z"/>',
  box:'<path d="M4 8l8-4 8 4v8l-8 4-8-4zM4 8l8 4 8-4M12 12v8"/>',
  copy:'<rect x="9" y="9" width="11" height="11" rx="2"/><path d="M5 15V5a1 1 0 0 1 1-1h10"/>',
  check:'<path d="m5 12 5 5 9-10"/>',
  chart:'<path d="M4 19h16M6 15l4-4 3 3 5-6"/>',
  wallet:'<path d="M4 7h15v12H4zM4 7l11-3v3M15 13h4"/>',
  share:'<circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><path d="m8.6 13.5 6.8 4M15.4 6.5l-6.8 4"/>',
  external:'<path d="M15 3h6v6M10 14 21 3M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/>',
};

/* ── Utilidades de DOM e texto ───────────────────────────────────────────── */
function el(tag,cls,text){const e=document.createElement(tag);if(cls)e.className=cls;if(text!==undefined)e.textContent=text;return e}
function icon(name,cls='ico'){const s=document.createElementNS(NS,'svg');s.setAttribute('viewBox','0 0 24 24');s.setAttribute('class',cls);s.setAttribute('aria-hidden','true');s.innerHTML=icons[name];return s}
function drawing(o){const s=document.createElementNS(NS,'svg');s.setAttribute('viewBox','0 0 48 48');s.setAttribute('class','fallback');s.setAttribute('aria-hidden','true');s.innerHTML=drawings[inferDrawingKey(o)];return s}
function replay(node,cls){if(calm()||!node)return;node.classList.remove(cls);void node.offsetWidth;node.classList.add(cls)}
function vtName(id){if(!vtNames.has(id))vtNames.set(id,'offer-'+(vtNames.size+1));return vtNames.get(id)}
function plural(n,one,many){return n+' '+(n===1?one:many)}
function cleanUiText(raw){
  if(typeof raw!=='string')return '';
  return raw
    .replace(/\bcom link SiteStripe\b/gi,'com link de afiliado')
    .replace(/\bSiteStripe Amazon\b/gi,'Seleção Amazon')
    .replace(/\bSiteStripe\b/gi,'afiliado')
    .replace(/\s*\(loja oficial\)/gi,'')
    .replace(/\s{2,}/g,' ')
    .trim();
}
function displayOfferType(type){
  const t=String(type||'').trim();
  if(!t||/sitestripe/i.test(t))return 'Oferta selecionada';
  return t;
}

/* ── Tempo real da última coleta ─────────────────────────────────────────── */
function latestOfferTimestamp(items){
  let latest=0;
  for(const o of items||[]){
    const ms=Date.parse(o?.updatedAt);
    if(Number.isFinite(ms)&&ms>latest)latest=ms;
  }
  if(latest>0)return latest;
  const fetchedMs=Date.parse(state.lastFetchedAt);
  return Number.isFinite(fetchedMs)?fetchedMs:0;
}
function updateUpdatedAgo(){
  const node=$('updatedAgo');
  if(!node)return;
  if(!state.loaded){node.textContent='';return}
  if(state.mode==='demo'){node.textContent='Modo demonstração';return}
  const ts=latestOfferTimestamp(state.items);
  if(!ts){node.textContent='';return}
  const ago=timeAgo(new Date(ts).toISOString());
  node.textContent=ago?`Atualizado ${ago}`:'';
}

/* ── Blocos visuais de uma oferta ────────────────────────────────────────── */
function isShopeeImgUrl(raw){
  try{
    const h=new URL(raw).hostname.toLowerCase();
    return h==='susercontent.com'||h.endsWith('.susercontent.com')||h==='cf.shopee.com.br'||h==='cf.shopee.sg';
  }catch{return false}
}
function media(o,cls,priority=false){
  const box=el('div',cls);
  box.append(drawing(o),el('span','placeholder-label','Imagem indisponível · '+o.store));
  const src=safeImage(o.imageUrl);
  if(src){
    box.classList.add('is-loading');
    const img=el('img','');
    img.alt=o.title;
    img.loading=priority?'eager':'lazy';
    img.decoding='async';
    img.referrerPolicy='no-referrer';
    if(priority)img.fetchPriority='high';
    const markLoaded=()=>{box.classList.remove('is-loading','is-placeholder');box.classList.add('has-img')};
    const markPlaceholder=()=>{img.remove();box.classList.remove('is-loading','has-img');box.classList.add('is-placeholder')};
    img.addEventListener('load',markLoaded,{once:true});
    img.addEventListener('error',()=>{
      if(!img.dataset.proxied&&isShopeeImgUrl(src)){
        img.dataset.proxied='1';
        img.src='/api/img-proxy?url='+encodeURIComponent(src);
        return;
      }
      markPlaceholder();
    });
    img.src=src;box.append(img);
    if(img.complete){if(img.naturalWidth>0)markLoaded();else img.dispatchEvent(new Event('error'))}
  }else{
    box.classList.add('is-placeholder');
  }
  return box;
}
function heartButton(o,wide=false){
  const b=el('button','heart'+(wide?' heart-wide':''));b.type='button';b.dataset.id=o.id;b.dataset.title=o.title;
  b.append(icon('heart'));if(wide)b.append(el('span','heart-text'));
  paintHeart(b);
  b.addEventListener('click',e=>{e.stopPropagation();toggleSave(o)});
  return b;
}
function paintHeart(b){
  const on=saved.has(b.dataset.id);
  b.setAttribute('aria-pressed',String(on));
  b.setAttribute('aria-label',(on?'Remover dos salvos: ':'Salvar: ')+b.dataset.title);
  const t=b.querySelector('.heart-text');
  if(t)t.textContent=on?'Salvo':'Salvar';
}
function pricing(o,p){
  const box=el('div','pricing');
  if(discount(o)>0)box.append(el('span','old',money(o.originalPrice)));
  box.append(el('strong','price',money(o.price)));
  if(p.savings)box.append(el('span','save',p.savings));
  if(p.priceNote)box.append(el('span','price-note',p.priceNote));
  return box;
}
function cardCouponChip(o){
  const row=el('div','card-coupon');
  row.append(el('code','card-coupon-code',o.couponCode));
  const b=el('button','card-coupon-copy');b.type='button';
  b.setAttribute('aria-label','Copiar cupom '+o.couponCode);
  b.append(icon('copy'),el('span','','Copiar'));
  b.addEventListener('click',async e=>{
    e.stopPropagation();
    try{
      await navigator.clipboard.writeText(o.couponCode);
      b.replaceChildren(icon('check'),el('span','','Copiado'));
      toast('Cupom '+o.couponCode+' copiado','ticket');
    }catch{
      toast('Não foi possível copiar o cupom '+o.couponCode,'alert');
    }
  });
  row.append(b);
  return row;
}

function buildCard(o,index=99){
  const p=pitch(o);
  const card=el('article','offer');card.dataset.id=o.id;card.style.viewTransitionName=vtName(o.id);

  // Foto em fundo #FFFFFF, padding 14px, object-contain e no máximo 2 itens sobre a foto (desconto + salvar)
  const visual=media(o,'visual',index<4);
  const d=discount(o);
  if(d>0)visual.append(el('span','badge-off','−'+d+'%'));

  const body=el('div','offerbody');
  // Nível 1: loja (sem selo "Loja oficial verificada" sem comprovação)
  const storeRow=el('div','card-store');
  storeRow.append(el('span','store-name',o.store));
  // Nível 2: título (máximo 2 linhas)
  const title=el('h3','title',o.title);
  // Nível 3: preço com economia (+ selo raro de menor preço apenas quando o histórico sustentar queda real)
  const priceBlock=pricing(o,p);
  body.append(storeRow,title,priceBlock);
  if(isRareLowestPrice(o)){
    body.append(el('span','lowest-badge','Menor preço em 90 dias'));
  }
  if(o.couponCode){
    body.append(cardCouponChip(o));
  }

  // Nível 4: ação (botão "Ver oferta" sem seta, pois abre o modal interno de detalhes)
  const cardActions=el('div','card-actions');
  const cta=el('button','btn btn-plum');cta.type='button';cta.textContent='Ver oferta';
  cta.addEventListener('click',e=>{e.stopPropagation();openDetail(o)});
  const shareBtn=el('button','icon-btn share-card-btn');shareBtn.type='button';
  shareBtn.setAttribute('aria-label','Compartilhar oferta: '+o.title);
  shareBtn.title=isShareableStore(o.store)?`Compartilhar oferta (${o.store})`:'Compartilhar oferta';
  shareBtn.append(icon('share'));
  shareBtn.addEventListener('click',e=>{e.stopPropagation();shareOffer(o)});
  cardActions.append(cta,shareBtn);

  body.append(cardActions);
  card.append(visual,heartButton(o),body);
  card.addEventListener('click',e=>{if(!e.target.closest('button'))openDetail(o)});
  return card;
}
function cardFor(o,index=99){
  const sig=JSON.stringify(o);
  let c=cache.get(o.id);
  if(!c||c.sig!==sig){c={sig,el:buildCard(o,index)};cache.set(o.id,c)}
  const heart=c.el.querySelector('.heart');if(heart)paintHeart(heart);
  return c.el;
}

/* ── Detalhes (modal) ────────────────────────────────────────────────────── */
const dialog=$('detail');
const supportDialog=$('supportModal');
let lastFocus=null;
let lastSupportFocus=null;

function riskPill(o){
  const s=el('span','risk-pill risk-'+o.risk);
  s.append(icon('shield'),el('span','',riskLabels[o.risk]));
  return s;
}
function perks(list){
  const row=el('div','perks');
  for(const k of list){
    if(k.icon==='seal')continue; // não exibir "Loja oficial" sem comprovação
    const s=el('span','perk'+(k.tone?' '+k.tone:''));
    s.append(icon(k.icon),el('span','',k.text));
    row.append(s);
  }
  return row;
}
function openDetail(o){
  const p=pitch(o);
  const visual=media(o,'visual detail-visual');
  const d=discount(o);
  if(d>0)visual.append(el('span','badge-off','−'+d+'%'));

  const info=el('div','detail-info');
  const meta=el('div','detail-meta');
  meta.append(el('span','store-name',o.store),el('span','','·'),el('span','',displayOfferType(o.type)),el('span','','·'),el('span','',o.category));
  const h=el('h2','',o.title);h.id='detailTitle';
  info.append(meta,h,el('p','pitch-lg',p.headline),el('p','tagline',p.tagline));

  const priceBox=el('div','price-box');
  priceBox.append(pricing(o,p));
  if(isRareLowestPrice(o))priceBox.append(el('span','lowest-badge','Menor preço dos últimos 90 dias'));
  if(o.couponCode)priceBox.append(couponRow(o));
  const visiblePerks=p.perks.filter(k=>k.icon!=='seal');
  if(visiblePerks.length)priceBox.append(perks(visiblePerks));
  info.append(priceBox);

  const riskCard=el('div','risk-card risk-card-'+o.risk);
  const rh=el('div','risk-card-head');
  rh.append(riskPill(o));
  if(o.heat>0){
    const q=el('span','quality-label');
    q.append(document.createTextNode('Índice de qualidade da oferta: '),el('strong','',`${Math.round(o.heat)}/100`));
    rh.append(q);
  }
  riskCard.append(rh,el('p','risk-reason',cleanUiText(o.riskReason)));
  if(p.caution){
    const c=el('p','caution');c.append(icon('alert'),el('span','',p.caution));
    riskCard.append(c);
  }
  info.append(riskCard);

  const facts=el('ul','facts');
  const fact=(name,txt)=>{const li=el('li');li.append(icon(name),el('span','',txt));facts.append(li)};
  const num=n=>n.toLocaleString('pt-BR',{maximumFractionDigits:1});
  if(o.sandbox)fact('alert','Dado de homologação (sandbox): não é uma oferta real.');
  fact('update','Atualizada '+timeAgo(o.updatedAt)+' · '+new Date(o.updatedAt).toLocaleString('pt-BR',{dateStyle:'short',timeStyle:'short'}));
  fact('store',o.seller?`Vendedor: ${o.seller}`:`Compra feita direto na ${o.store}`);
  if(o.rating)fact('star',`Nota ${num(o.rating)} de 5`+(o.reviews?` · ${o.reviews.toLocaleString('pt-BR')} avaliações`:'')+(o.sold?` · ${o.sold.toLocaleString('pt-BR')} vendidos`:''));
  if(o.freeShipping)fact('truck','Frete grátis');else if(o.shippingCost>0)fact('truck','Frete a partir de '+money(o.shippingCost));
  if(o.stock>0)fact('box',`${o.stock} unidade${o.stock>1?'s':''} em estoque`);
  if(o.pixPrice>0&&o.installment)fact('wallet',o.installment);
  if(o.medianPrice30d||o.lowestPrice90d)fact('chart',[o.medianPrice30d&&'Mediana em 30 dias: '+money(o.medianPrice30d),o.lowestPrice90d&&'Menor preço em 90 dias: '+money(o.lowestPrice90d)].filter(Boolean).join(' · '));
  if(o.international)fact('globe','Compra internacional'+(o.importTax>0?`: + ${money(o.importTax)} de imposto estimado`:'')+(o.effectiveCost?` · custo estimado ${money(o.effectiveCost)}`:''));
  info.append(facts);

  const actions=el('div','detail-actions');
  const outboundLink=safeLink(o.url);
  if(state.mode==='live'&&outboundLink){
    const a=el('a','btn btn-plum btn-lg');
    a.href=outboundLink;a.target='_blank';a.rel='noopener noreferrer sponsored';
    a.append(el('span','','Ir para a '+o.store),icon('arrow'));
    actions.append(a);
  }else{
    actions.append(el('p','unavailable',state.mode==='demo'?'Modo demonstração: link de compra indisponível.':'Link de compra indisponível para esta oferta.'));
  }
  const shareData=buildOfferShareData(o,location.origin);
  const shareBtn=el('button','btn btn-outline share-wide');shareBtn.type='button';
  shareBtn.append(icon('share'),el('span','','Compartilhar'));
  shareBtn.addEventListener('click',()=>shareOffer(o));
  const waBtn=el('a','btn btn-outline wa-wide');waBtn.href=shareData.whatsappUrl;waBtn.target='_blank';waBtn.rel='noopener noreferrer';
  waBtn.append(icon('external'),el('span','','WhatsApp'));
  actions.append(shareBtn,waBtn,heartButton(o,true));
  info.append(actions);

  $('detailBody').replaceChildren(visual,info);
  lastFocus=document.activeElement;
  dialog.classList.remove('closing');
  dialog.showModal();
  dialog.scrollTop=0;
}
function couponRow(o){
  const row=el('div','coupon');
  const benefit=o.couponValue>0?((String(o.couponType||'').toUpperCase()==='PERCENTAGE'||String(o.couponType||'').toUpperCase()==='PERCENT')?` (−${Math.round(o.couponValue)}%)`:` (−${money(o.couponValue)})`):'';
  row.append(el('span','coupon-label','Cupom'+benefit),el('code','coupon-code',o.couponCode));
  if(o.couponDescription)row.title=o.couponDescription;
  const b=el('button','copy-btn');b.type='button';b.append(icon('copy'),el('span','','Copiar'));
  b.addEventListener('click',async()=>{
    try{await navigator.clipboard.writeText(o.couponCode);b.replaceChildren(icon('check'),el('span','','Copiado'));toast('Cupom '+o.couponCode+' copiado','ticket')}
    catch{toast('Não foi possível copiar. Selecione o código manualmente.','alert')}
  });
  row.append(b);return row;
}
function clearOfferQueryParam(){
  try{
    const u=new URL(location.href);
    if(u.searchParams.has('oferta')){u.searchParams.delete('oferta');history.replaceState(null,'',u.pathname+(u.search?u.search:'')+u.hash)}
  }catch{}
}
function closeDialog(dlg,onClosed){
  if(!dlg||!dlg.open||dlg.classList.contains('closing'))return;
  const done=()=>{dlg.classList.remove('closing');dlg.close();onClosed?.()};
  if(calm())return done();
  dlg.classList.add('closing');
  const timer=setTimeout(finish,300);
  function finish(e){if(e&&e.target!==dlg)return;clearTimeout(timer);dlg.removeEventListener('animationend',finish);done()}
  dlg.addEventListener('animationend',finish);
}
function closeDetail(){
  clearOfferQueryParam();
  closeDialog(dialog,()=>{if(lastFocus&&lastFocus.isConnected)lastFocus.focus({preventScroll:true})});
}
dialog.addEventListener('cancel',e=>{e.preventDefault();closeDetail()});
dialog.addEventListener('click',e=>{if(e.target===dialog)closeDetail()});
$('close').addEventListener('click',closeDetail);

/* ── Modal "Apoiar o Achô" ───────────────────────────────────────────────── */
function setSupportTab(store){
  const isAmz=store==='amazon';
  $('tabAmazon')?.setAttribute('aria-selected',String(isAmz));
  $('tabShopee')?.setAttribute('aria-selected',String(!isAmz));
  if($('panelAmazon'))$('panelAmazon').hidden=!isAmz;
  if($('panelShopee'))$('panelShopee').hidden=isAmz;
}
function openSupportModal(defaultTab='amazon'){
  if(!supportDialog)return;
  setSupportTab(defaultTab);
  lastSupportFocus=document.activeElement;
  supportDialog.classList.remove('closing');
  supportDialog.showModal();
  supportDialog.scrollTop=0;
}
function closeSupportModal(){
  closeDialog(supportDialog,()=>{if(lastSupportFocus&&lastSupportFocus.isConnected)lastSupportFocus.focus({preventScroll:true})});
}
$('supportBtn')?.addEventListener('click',()=>openSupportModal('amazon'));
$('footerSupportBtn')?.addEventListener('click',()=>openSupportModal('amazon'));
$('closeSupport')?.addEventListener('click',closeSupportModal);
supportDialog?.addEventListener('cancel',e=>{e.preventDefault();closeSupportModal()});
supportDialog?.addEventListener('click',e=>{if(e.target===supportDialog)closeSupportModal()});
$('tabAmazon')?.addEventListener('click',()=>setSupportTab('amazon'));
$('tabShopee')?.addEventListener('click',()=>setSupportTab('shopee'));

async function sharePayload({title,text,url,successMessage}){
  if(typeof navigator.share==='function'){
    try{await navigator.share({title,text,url});toast(successMessage,'share');return}
    catch(e){if(e&&e.name==='AbortError')return}
  }
  try{
    await navigator.clipboard.writeText(`${text}\n${url}`);
    toast(successMessage,'copy');
  }catch{
    toast('Copie o link: '+url,'alert');
  }
}
function shareOffer(o){
  const data=buildOfferShareData(o,location.origin);
  return sharePayload({...data,successMessage:'Link da oferta copiado para compartilhar!'});
}
function syncAmazonStrip(){
  const row=$('amazonShortcuts');
  const shortcuts=Array.isArray(state.amazon?.shortcuts)&&state.amazon.shortcuts.length
    ?state.amazon.shortcuts
    :DEFAULT_AMAZON_SHORTCUTS;
  if(row){
    row.replaceChildren(...shortcuts.map(item=>{
      const a=el('a','amazon-shortcut');a.href=item.path||'/api/amazon/go?shortcut=deals';a.target='_blank';a.rel='noopener noreferrer sponsored';
      a.append(el('span','',item.label),icon('arrow'));
      return a;
    }));
  }
}
function syncShopeeStrip(){
  const row=$('shopeeShortcuts');
  const rawShortcuts=Array.isArray(state.shopee?.shortcuts)&&state.shopee.shortcuts.length
    ?state.shopee.shortcuts
    :DEFAULT_SHOPEE_SHORTCUTS;
  const shortcuts=rawShortcuts.filter(item=>item?.id!=='1212'&&!/12[.\-\s]?12/i.test(String(item?.label||'')));
  if(row){
    row.replaceChildren(...shortcuts.map(item=>{
      const a=el('a','amazon-shortcut');a.href=item.path||'/api/shopee/go?shortcut=deals';a.target='_blank';a.rel='noopener noreferrer sponsored';
      a.append(el('span','',item.label),icon('arrow'));
      return a;
    }));
  }
}

/* ── Salvos e feedback ───────────────────────────────────────────────────── */
function persist(){
  try{localStorage.setItem(SAVED_KEY,JSON.stringify([...saved]))}catch{}
  $('count').textContent=saved.size;
  $('saved').classList.toggle('has-items',saved.size>0);
}
function toggleSave(o){
  const on=!saved.has(o.id);on?saved.add(o.id):saved.delete(o.id);
  persist();replay($('count'),'bump');
  for(const b of document.querySelectorAll('.heart'))if(b.dataset.id===o.id){paintHeart(b);if(on)replay(b,'pop')}
  toast(on?'Salvo nos seus achados':'Removido dos salvos',on?'heart':'close');
  if(state.savedOnly)render({transition:true});
}
let toastTimer;
function toast(message,name='sparkle'){
  const t=$('toast');t.replaceChildren(icon(name),el('span','',message));
  t.classList.remove('show');void t.offsetWidth;t.classList.add('show');
  clearTimeout(toastTimer);toastTimer=setTimeout(()=>t.classList.remove('show'),2400);
}

/* ── Filtros ─────────────────────────────────────────────────────────────── */
function currentFilters(){
  return {
    q:$('q').value.trim(),
    stores:[...state.stores],
    categories:[...state.categories],
    minPrice:$('minPrice')?.value?.trim()||'',
    maxPrice:$('maxPrice')?.value?.trim()||'',
    type:$('type').value,
    risk:$('risk').value,
    minDiscount:Number($('discount').value),
    sort:$('sort').value,
    hot:state.hot,
    onlyWithCoupon:state.onlyWithCoupon,
    onlyFreeShipping:state.onlyFreeShipping,
    saved:state.savedOnly?[...saved]:null,
  };
}
function options(id,values,all){
  const select=$(id),current=select.value;
  select.replaceChildren(new Option(all,''),...values.map(v=>new Option(riskLabels[v]||displayOfferType(v),v)));
  select.value=values.includes(current)?current:'';
}
function renderStoreChips(stores){
  state.availableStores=stores;
  const box=$('storeList');if(!box)return;
  const valid=new Set(stores);
  for(const s of [...state.stores])if(!valid.has(s))state.stores.delete(s);
  box.replaceChildren(...stores.map(store=>{
    const b=el('button','store-chip');b.type='button';
    b.setAttribute('aria-pressed',String(state.stores.has(store)));
    b.textContent=store;
    b.addEventListener('click',()=>{
      state.stores.has(store)?state.stores.delete(store):state.stores.add(store);
      renderStoreChips(state.availableStores);
      update({transition:true});
    });
    return b;
  }));
}
function setHot(v){state.hot=v;$('hot').setAttribute('aria-pressed',String(v))}
function setOnlyWithCoupon(v){state.onlyWithCoupon=v;$('onlyWithCoupon')?.setAttribute('aria-pressed',String(v))}
function setOnlyFreeShipping(v){state.onlyFreeShipping=v;$('onlyFreeShipping')?.setAttribute('aria-pressed',String(v))}
function setSavedOnly(v){state.savedOnly=v;$('saved').setAttribute('aria-pressed',String(v))}
function paintRange(){const r=$('discount');r.style.setProperty('--p',(r.value/r.max*100)+'%');$('discountValue').textContent=r.value+'%'}
function update(opts){state.limit=PAGE_STEP;render(opts)}
function reset(){
  state.categories.clear();state.stores.clear();
  setHot(false);setOnlyWithCoupon(false);setOnlyFreeShipping(false);setSavedOnly(false);
  for(const id of ['q','type','risk'])$(id).value='';
  if($('minPrice'))$('minPrice').value='';
  if($('maxPrice'))$('maxPrice').value='';
  $('discount').value=0;$('sort').value='recent';paintRange();
  renderStoreChips(state.availableStores);
  categories();update({transition:true});
}
function activeFilters(f){
  const pills=[];
  const add=(label,clear)=>pills.push([label,clear]);
  if(f.q)add(`“${f.q}”`,()=>{$('q').value=''});
  for(const c of f.categories)add(c,()=>{state.categories.delete(c);categories()});
  for(const s of f.stores)add(s,()=>{state.stores.delete(s);renderStoreChips(state.availableStores)});
  if(f.minPrice)add(`≥ R$ ${f.minPrice}`,()=>{if($('minPrice'))$('minPrice').value=''});
  if(f.maxPrice)add(`≤ R$ ${f.maxPrice}`,()=>{if($('maxPrice'))$('maxPrice').value=''});
  if(f.type)add(displayOfferType(f.type),()=>{$('type').value=''});
  if(f.risk)add(riskLabels[f.risk],()=>{$('risk').value=''});
  if(f.minDiscount>0)add(`≥ ${f.minDiscount}% off`,()=>{$('discount').value=0;paintRange()});
  if(state.onlyWithCoupon)add('Com cupom',()=>setOnlyWithCoupon(false));
  if(state.onlyFreeShipping)add('Frete grátis',()=>setOnlyFreeShipping(false));
  if(state.savedOnly)add('Salvos',()=>setSavedOnly(false));
  $('active').replaceChildren(...pills.map(([label,clear])=>{
    const b=el('button','pill');b.type='button';b.setAttribute('aria-label','Remover filtro '+label);
    b.append(el('span','',label),icon('close'));
    b.addEventListener('click',()=>{clear();update({transition:true})});
    return b;
  }));
  const n=pills.length+(state.hot?1:0);
  $('filtersToggle').querySelector('span').textContent=n?`Filtros (${n})`:'Mostrar';
}

/* ── Renderização da vitrine ─────────────────────────────────────────────── */
function render({transition=false}={}){
  if(!state.loaded)return;
  const f=currentFilters();
  const list=filterOffers(state.items,f);
  const visible=list.slice(0,state.limit);
  $('total').textContent=list.length
    ? `${plural(list.length,'oferta encontrada','ofertas encontradas')}${visible.length<list.length?` · exibindo ${visible.length}`:''}`
    : 'Nenhuma oferta encontrada';
  const catHeading=state.categories.size===1?[...state.categories][0]:(state.categories.size>1?`${state.categories.size} categorias`:'');
  $('heading').textContent=state.savedOnly?'Seus achados salvos':catHeading||(f.q?`Resultados para “${f.q}”`:'Ofertas selecionadas');
  updateUpdatedAgo();

  const rest=list.length-visible.length;
  $('more').hidden=rest<=0;
  $('more').textContent='Carregar mais ofertas';
  syncSearchButtons();
  activeFilters(f);

  const grid=$('cards');
  const before=new Set([...grid.children].map(n=>n.dataset.id).filter(Boolean));
  const nodes=visible.map((o,i)=>cardFor(o,i));
  const moreSearchNode=(f.q&&list.length>0)?searchMoreCard(f.q):null;
  const apply=()=>{
    grid.replaceChildren(...nodes,...(moreSearchNode?[moreSearchNode]:[]));
    if(!list.length)grid.append(emptyState());
    grid.setAttribute('aria-busy','false');
  };
  if(transition&&before.size&&!calm()&&document.startViewTransition){document.startViewTransition(apply);return}
  apply();
  let k=0;for(const n of nodes)if(!before.has(n.dataset.id))animateIn(n,k++);
}
function animateIn(node,i){
  if(calm())return;
  node.style.setProperty('--d',Math.min(i,8)*35+'ms');
  replay(node,'enter');
  node.addEventListener('animationend',function done(e){if(e.target!==node)return;node.classList.remove('enter');node.removeEventListener('animationend',done)});
}
function emptyState(){
  const box=el('div','empty');
  const mark=el('img','empty-mark');mark.src='/images/mark.svg';mark.alt='';
  const nothingSaved=state.savedOnly&&!saved.size;
  box.append(mark,el('h3','',nothingSaved?'Você ainda não salvou nenhum achado':'Nada por aqui… ainda'),el('p','',nothingSaved?'Toque no coração de uma oferta para guardá-la aqui.':'Tente remover alguns filtros ou buscar por outro termo.'));
  const actions=el('div','empty-actions');
  const qVal=$('q')?.value?.trim()||'';
  if(qVal){
    const searchBtn=el('button','btn btn-plum');searchBtn.type='button';
    searchBtn.disabled=state.searching;
    searchBtn.append(icon('search'),el('span','',state.searching?`Buscando “${qVal}”…`:`Buscar “${qVal}” nas lojas`));
    searchBtn.addEventListener('click',()=>triggerProductSearch(qVal));
    actions.append(searchBtn);
  }
  const b=el('button',qVal?'btn btn-outline':'btn btn-plum');b.type='button';b.textContent=nothingSaved?'Ver todas as ofertas':'Limpar filtros';b.addEventListener('click',reset);
  actions.append(b);
  if(state.stores.has('Amazon')||qVal){
    const amz=el('a','btn btn-outline');
    amz.href=qVal?`/api/amazon/go?q=${encodeURIComponent(qVal)}`:'/api/amazon/go?shortcut=deals';
    amz.target='_blank';amz.rel='noopener noreferrer sponsored';
    amz.append(el('span','',qVal?`Buscar "${qVal}" na Amazon`:'Ver Ofertas do Dia na Amazon'),icon('arrow'));
    actions.append(amz);
  }
  if(state.stores.has('Shopee')||qVal){
    const shp=el('a','btn btn-outline');
    shp.href=qVal?`/api/shopee/go?q=${encodeURIComponent(qVal)}`:'/api/shopee/go?shortcut=deals';
    shp.target='_blank';shp.rel='noopener noreferrer sponsored';
    shp.append(el('span','',qVal?`Buscar "${qVal}" na Shopee`:'Ver Ofertas Relâmpago na Shopee'),icon('arrow'));
    actions.append(shp);
  }
  box.append(actions);
  return box;
}
function searchMoreCard(query){
  const card=el('article','offer search-more-card');
  const normTerm=normalizeStoreSearchTerm(query);
  const currentPage=state.searchPages.get(normTerm)||0;
  const nextPage=Math.min(10,currentPage+1);
  const busy=state.searching&&normalizeStoreSearchTerm(state.searchTerm)===normTerm;
  if(busy)card.classList.add('is-busy');
  const icoWrap=el('span','search-more-ico');
  icoWrap.append(icon(busy?'refresh':'search'));
  const title=el('h3','search-more-title',busy?`Buscando mais “${query}”…`:'Buscar mais nas lojas');
  const desc=el('p','search-more-desc',busy
    ? `Consultando as lojas (página ${nextPage}) por ofertas de “${query}”…`
    : `Consultar mais promoções de “${query}” nas lojas parceiras.`);
  const btn=el('button','btn btn-plum');
  btn.type='button';
  btn.id='searchMoreCardBtn';
  btn.disabled=state.searching;
  btn.append(icon('refresh'),el('span','',busy?'Buscando…':'Buscar mais'));
  btn.addEventListener('click',e=>{e.stopPropagation();void triggerProductSearch(query,{more:true})});
  card.append(icoWrap,title,desc,btn);
  card.addEventListener('click',e=>{if(!e.target.closest('button')&&!state.searching)void triggerProductSearch(query,{more:true})});
  return card;
}
function errorState(){
  const box=el('div','empty error');
  const ic=el('span','error-ico');ic.append(icon('alert'));
  box.append(ic,el('h3','','Não foi possível carregar as ofertas'),el('p','','A fonte de promoções não respondeu. Verifique a conexão e tente de novo.'));
  const b=el('button','btn btn-plum');b.type='button';b.append(icon('refresh'),el('span','','Tentar novamente'));b.addEventListener('click',load);
  box.append(b);
  return box;
}
function skeletons(n=8){
  return Array.from({length:n},()=>{
    const c=el('div','offer sk-card');c.setAttribute('aria-hidden','true');
    const body=el('div','sk-body');
    for(const w of ['w-40','w-90','w-60','w-50 tall'])body.append(el('span','sk sk-line '+w));
    body.append(el('span','sk sk-btn'));c.append(el('div','sk sk-media'),body);return c;
  });
}

function categories(){
  const counts=new Map();
  for(const o of filterOffers(state.items,{}))counts.set(o.category,(counts.get(o.category)||0)+1);
  const total=[...counts.values()].reduce((a,b)=>a+b,0);
  const values=[['',total],...[...counts].sort((a,b)=>b[1]-a[1]||a[0].localeCompare(b[0]))];
  $('categories').replaceChildren(...values.map(([v,n])=>{
    const b=el('button','chip');b.type='button';
    const pressed=v===''?state.categories.size===0:state.categories.has(v);
    b.setAttribute('aria-pressed',String(pressed));
    b.append(el('span','',v||'Todas'),el('span','chip-count',String(n)));
    b.addEventListener('click',()=>{
      if(v===''){state.categories.clear();}
      else{state.categories.has(v)?state.categories.delete(v):state.categories.add(v);}
      categories();update({transition:true});
      b.scrollIntoView({behavior:calm()?'auto':'smooth',block:'nearest',inline:'center'});
    });
    return b;
  }));
}

function stats(){
  const live=filterOffers(state.items,{});
  const values=[
    ['statTotal',live.length,''],
    ['statMax',live.reduce((m,o)=>Math.max(m,discount(o)),0),'%'],
    ['statStores',new Set(live.map(o=>o.store)).size,''],
  ];
  for(const [id,v,s] of values){$(id).textContent=v+s}
}

/* ── Dados: carga inicial e coleta em segundo plano ──────────────────────── */
async function fetchOffers(){
  let lastErr;
  for(let attempt=0;attempt<3;attempt++){
    try{
      const res=await fetch('/api/offers?sort=recent',{headers:{Accept:'application/json'},cache:'no-store',signal:AbortSignal.timeout(12000)});
      if(!res.ok)throw Error('HTTP '+res.status);
      const data=await res.json();
      if(!Array.isArray(data.offers))throw Error('formato');
      saveCachedOffers(data);
      return data;
    }catch(err){
      lastErr=err;
      if(attempt<2)await new Promise(r=>setTimeout(r,attempt===0?600:1500));
    }
  }
  throw lastErr||Error('falha ao carregar ofertas');
}
async function requestCollect({force=false,termo='',pagina=1,limite=null}={}){
  const q=new URLSearchParams();
  if(force)q.set('force','1');
  if(termo)q.set('termo',termo);
  if(pagina>1)q.set('pagina',String(pagina));
  if(limite>0)q.set('limite',String(limite));
  const url='/api/collect'+(q.toString()?'?'+q.toString():'');
  const res=await fetch(url,{method:'POST',headers:{Accept:'application/json'},cache:'no-store',signal:AbortSignal.timeout(55000)});
  if(!res.ok)throw Error('HTTP '+res.status);
  const data=await res.json();
  if(!Array.isArray(data.offers))throw Error('formato');
  saveCachedOffers(data);
  return data;
}
function apply(data,{quiet=false}={}){
  state.items=data.offers;
  state.mode=data.mode;
  state.snapshot=JSON.stringify(data.offers);
  state.lastFetchedAt=data.fetchedAt||state.lastFetchedAt;
  state.loaded=true;
  if(data.amazon){state.amazon=data.amazon;syncAmazonStrip()}
  if(data.shopee){state.shopee=data.shopee;syncShopeeStrip()}
  if(data.collection)state.collection=data.collection;
  const stores=new Set(state.items.map(o=>o.store));
  if(state.amazon?.enabled)stores.add('Amazon');
  if(state.shopee?.enabled)stores.add('Shopee');
  renderStoreChips([...stores].sort());
  options('type',[...new Set(state.items.map(o=>o.type))].sort(),'Todos');
  categories();stats();updateUpdatedAgo();
  render({transition:quiet});
  if(!state.deepLinkHandled){
    const targetId=new URLSearchParams(location.search).get('oferta');
    if(targetId){
      const match=state.items.find(o=>o.id===targetId);
      if(match){state.deepLinkHandled=true;openDetail(match)}
    }else{
      state.deepLinkHandled=true;
    }
  }
}
function syncSearchButtons(){
  const submit=$('searchSubmit');
  if(submit){
    submit.disabled=state.searching;
    submit.textContent=state.searching?'Buscando…':'Buscar';
  }
  const liveBtn=$('searchLiveBtn');
  const qVal=$('q')?.value?.trim()||'';
  if(liveBtn){
    liveBtn.hidden=!qVal;
    liveBtn.disabled=state.searching;
    liveBtn.classList.toggle('is-busy',state.searching);
    const label=liveBtn.querySelector('span');
    if(label&&qVal)label.textContent=state.searching?`Buscando “${qVal}”…`:`Buscar “${qVal}” nas lojas`;
  }
  const moreBtn=$('searchMoreCardBtn');
  if(moreBtn){
    moreBtn.disabled=state.searching;
    moreBtn.closest('.search-more-card')?.classList.toggle('is-busy',state.searching);
    const label=moreBtn.querySelector('span');
    if(label)label.textContent=state.searching?'Buscando…':'Buscar mais';
  }
}
async function triggerProductSearch(rawTerm,{more=false}={}){
  const label=String(rawTerm||'').trim();
  if(!label){
    $('q').value='';
    update({transition:true});
    return null;
  }
  const normTerm=normalizeStoreSearchTerm(label);
  const prevPage=state.searchPages.get(normTerm)||0;
  const targetPage=more?Math.min(10,prevPage+1):1;
  $('q').value=label;
  if(!state.amazonTouched&&$('amazonQuery'))$('amazonQuery').value=label;
  if(!state.shopeeTouched&&$('shopeeQuery'))$('shopeeQuery').value=label;
  update({transition:false});
  if(state.searching&&normalizeStoreSearchTerm(state.searchTerm)===normTerm){
    return null;
  }
  const beforeCount=filterOffers(state.items,currentFilters()).length;
  state.searching=true;state.searchTerm=label;
  syncSearchButtons();
  try{
    const data=await requestCollect({
      force:true,
      termo:label,
      pagina:targetPage,
      limite:targetPage>1?80:null,
    });
    state.searchPages.set(normTerm,targetPage);
    state.searching=false;state.lastCollectAt=Date.now();
    syncSearchButtons();
    applyRealtimeResult(data,{manual:true,silentToast:true});
    const matchedCount=filterOffers(state.items,currentFilters()).length;
    if(more){
      const addedMatches=matchedCount-beforeCount;
      if(addedMatches>0){
        if(state.limit<matchedCount){state.limit=matchedCount;render({transition:true})}
        toast(`+${plural(addedMatches,'nova oferta','novas ofertas')} de “${label}” encontrada(s)!`,'sparkle');
      }else{
        toast(`Nenhuma oferta nova aprovada para “${label}” agora`,'check');
      }
    }else if(matchedCount>0){
      toast(`${plural(matchedCount,'oferta encontrada','ofertas encontradas')} para “${label}”`,'sparkle');
    }else{
      toast(`Nenhuma promoção encontrada para “${label}” agora`,'alert');
    }
    return data;
  }catch{
    state.searching=false;syncSearchButtons();
    toast(`Não foi possível buscar “${label}” nas lojas agora`,'alert');
    return null;
  }
}
function applyRealtimeResult(data,{manual=false,silentToast=false}={}){
  if(data.collection)state.collection=data.collection;
  if(!state.loaded){
    apply(data);
    if(manual&&!silentToast&&data.offers.length)toast(`Coleta concluída: ${plural(data.offers.length,'oferta ativa','ofertas ativas')}`,'sparkle');
    return;
  }
  const changed=JSON.stringify(data.offers)!==state.snapshot;
  const known=new Set(state.items.map(o=>o.id));
  const added=data.offers.filter(o=>!known.has(o.id)).map(o=>o.id);
  if(added.length&&!manual&&scrollY>320){
    state.pending={data,added};
    const f=$('fresh');f.replaceChildren(icon('sparkle'),el('span','',`${plural(added.length,'nova oferta','novas ofertas')} · ver agora`));f.hidden=false;
    return;
  }
  if(changed||!state.items.length){
    if(added.length)state.fresh=new Set(added);
    apply(data,{quiet:true});
    if(manual&&!silentToast)toast(added.length?`${plural(added.length,'nova oferta encontrada','novas ofertas encontradas')}!`:'Ofertas atualizadas','sparkle');
  }else{
    state.lastFetchedAt=data.fetchedAt||state.lastFetchedAt;
    updateUpdatedAgo();
    if(manual&&!silentToast)toast('Promoções já estão atualizadas','check');
  }
}
async function triggerRealtimeCollection({force=false,termo='',manual=false}={}){
  if(state.collecting)return null;
  state.collecting=true;
  try{
    const data=await requestCollect({force,termo});
    state.collecting=false;state.lastCollectAt=Date.now();
    applyRealtimeResult(data,{manual});
    return data;
  }catch{
    state.collecting=false;
    if(manual)toast('Não foi possível consultar as lojas agora','alert');
    return null;
  }
}
async function load(){
  $('cards').setAttribute('aria-busy','true');
  const cached=readCachedOffers();
  if(cached){
    apply(cached);
  }else if(!state.loaded){
    $('cards').replaceChildren(...skeletons());
    $('categories').replaceChildren(...[84,116,116,116,116].map(w=>{const s=el('span','sk sk-chip');s.style.width=w+'px';return s}));
  }

  let offersLoaded=false;
  try{
    const initial=await fetchOffers();
    offersLoaded=true;
    apply(initial,{quiet:Boolean(cached)});
  }catch{
    offersLoaded=Boolean(cached);
  }

  if(!offersLoaded&&!state.loaded){
    const collected=await triggerRealtimeCollection({force:true});
    if(!state.loaded&&!collected){
      $('cards').replaceChildren(errorState());$('cards').setAttribute('aria-busy','false');
      $('categories').replaceChildren();
      $('total').textContent='';
      $('updatedAgo').textContent='';
      for(const id of ['statTotal','statMax','statStores'])$(id).textContent='—';
    }
    return;
  }

  // Atualização silenciosa em segundo plano
  setTimeout(()=>{if(!document.hidden&&!state.collecting)void triggerRealtimeCollection({force:true})},400);
}
async function poll(){
  if(document.hidden||!state.loaded||state.pending)return;
  if(!state.lastCollectAt||Date.now()-state.lastCollectAt>=COLLECT_INTERVAL_MS){
    await triggerRealtimeCollection({force:true});
    return;
  }
  try{
    const data=await fetchOffers();
    if(JSON.stringify(data.offers)===state.snapshot)return;
    const known=new Set(state.items.map(o=>o.id));
    const added=data.offers.filter(o=>!known.has(o.id)).map(o=>o.id);
    if(added.length){
      state.pending={data,added};
      const f=$('fresh');
      f.replaceChildren(icon('sparkle'),el('span','',`${plural(added.length,'nova oferta','novas ofertas')} · ver agora`));
      f.hidden=false;
    }else{
      apply(data,{quiet:true});
    }
  }catch{}
}
$('fresh').addEventListener('click',()=>{
  if(!state.pending)return;
  const {data,added}=state.pending;state.pending=null;$('fresh').hidden=true;
  state.fresh=new Set(added);apply(data);
  $('vitrine').scrollIntoView({behavior:calm()?'auto':'smooth'});
  toast(plural(added.length,'oferta nova adicionada','ofertas novas adicionadas'),'sparkle');
});

/* ── Eventos de busca e gerador de link de apoio ─────────────────────────── */
let searchTimer,rangeTimer;
function hideAmazonPreview(){
  const box=$('amazonPreview');
  if(box)box.hidden=true;
}
function showAmazonPreview({badge,note,url,label=''}){
  const box=$('amazonPreview');
  if(!box||!url)return;
  $('amazonPreviewStatus').textContent=badge;
  $('amazonPreviewNote').textContent=note;
  $('amazonPreviewUrl').textContent=url;
  $('amazonPreviewOpen').href=url;
  const share=buildAmazonSupportShareData(url,label);
  $('amazonPreviewWa').href=share.whatsappUrl;
  box.hidden=false;
}
async function resolveAmazonInput(rawInput,{silent=false}={}){
  const input=String(rawInput||'').trim();
  const info=classifyAmazonInput(input);
  if(info.kind==='external_url'){
    if(!silent)toast('Cole um link oficial da Amazon Brasil (amazon.com.br ou a.co) ou digite o produto.','alert');
    return null;
  }
  if(state.resolvedAmazonLinks.has(input))return state.resolvedAmazonLinks.get(input);
  const res=await fetch('/api/amazon/sitestripe-link',{
    method:'POST',
    headers:{'Content-Type':'application/json',Accept:'application/json'},
    body:JSON.stringify({input}),
    signal:AbortSignal.timeout(7000),
  });
  const data=await res.json().catch(()=>({}));
  if(!res.ok||!data.ok||!data.url){
    if(!silent)toast(data.error||'Não foi possível gerar o link Amazon agora.','alert');
    return null;
  }
  const resolved={
    ok:true,
    kind:data.kind||info.kind,
    asin:data.asin||null,
    resolvedFromShortLink:Boolean(data.resolvedFromShortLink),
    url:data.url,
    shareText:data.shareText||'',
    whatsappUrl:data.whatsappUrl||'',
    label:info.kind==='search'?input:(data.asin?`Produto ${data.asin}`:''),
  };
  state.resolvedAmazonLinks.set(input,resolved);
  return resolved;
}
let amazonPreviewTimer;
function refreshAmazonPreviewFromInput({immediate=false}={}){
  clearTimeout(amazonPreviewTimer);
  const raw=$('amazonQuery')?.value?.trim()||'';
  if(!raw){hideAmazonPreview();return}
  const info=classifyAmazonInput(raw);
  if(info.kind==='external_url'){hideAmazonPreview();return}
  const run=async()=>{
    const resolved=await resolveAmazonInput(raw,{silent:!immediate});
    if($('amazonQuery')?.value?.trim()!==raw)return;
    if(resolved?.url){
      showAmazonPreview({
        badge:resolved.asin?`Produto ${resolved.asin} · Link de apoio pronto`:(resolved.resolvedFromShortLink?'Link a.co convertido · Link de apoio':'Link Amazon · Apoio pronto'),
        note:'Link oficial com seu apoio ao Achô ativado na Amazon Brasil.',
        url:resolved.url,
        label:resolved.label,
      });
    }
  };
  if(info.kind==='product'||info.kind==='amazon_url'||isAmazonMobileShortLink(raw)||immediate){
    if(immediate)void run();
    else amazonPreviewTimer=setTimeout(run,350);
  }else{
    hideAmazonPreview();
  }
}

$('searchForm')?.addEventListener('submit',e=>{
  e.preventDefault();
  void triggerProductSearch($('q').value);
});
$('searchLiveBtn')?.addEventListener('click',()=>{
  const raw=$('q')?.value?.trim()||'';
  if(raw)void triggerProductSearch(raw);
});
$('q').addEventListener('input',()=>{
  clearTimeout(searchTimer);
  if(!state.amazonTouched&&$('amazonQuery'))$('amazonQuery').value=$('q').value;
  if(!state.shopeeTouched&&$('shopeeQuery'))$('shopeeQuery').value=$('q').value;
  syncSearchButtons();
  searchTimer=setTimeout(()=>update(),160);
});
$('q').addEventListener('keydown',e=>{
  if(e.key==='Escape'&&$('q').value){
    $('q').value='';
    if(!state.amazonTouched&&$('amazonQuery')){$('amazonQuery').value='';hideAmazonPreview()}
    if(!state.shopeeTouched&&$('shopeeQuery')){$('shopeeQuery').value='';hideShopeePreview()}
    update();
  }
});
$('amazonQuery')?.addEventListener('input',()=>{state.amazonTouched=Boolean($('amazonQuery').value.trim());refreshAmazonPreviewFromInput()});
$('amazonQuery')?.addEventListener('paste',()=>setTimeout(()=>refreshAmazonPreviewFromInput({immediate:true}),10));
$('amazonConvert')?.addEventListener('click',async()=>{
  const raw=$('amazonQuery')?.value?.trim()||'';
  const resolved=await resolveAmazonInput(raw);
  if(resolved?.url){
    showAmazonPreview({
      badge:resolved.asin?`Produto ${resolved.asin} · Link de apoio pronto`:(!raw?'Ofertas do Dia · Link de apoio pronto':'Link de apoio pronto'),
      note:'Tudo certo! Abra o link abaixo para comprar apoiando o Achô (ou copie e compartilhe).',
      url:resolved.url,
      label:resolved.label,
    });
    toast('Link de apoio Amazon gerado!','sparkle');
  }
});
$('amazonForm')?.addEventListener('submit',async e=>{
  e.preventDefault();
  const raw=$('amazonQuery')?.value?.trim()||'';
  const info=classifyAmazonInput(raw);
  if(info.kind==='external_url'){
    toast('Cole um link oficial da Amazon Brasil (amazon.com.br ou a.co) ou digite o produto.','alert');
    return;
  }
  if(!isAmazonMobileShortLink(raw)){
    const target=raw?`/api/amazon/go?input=${encodeURIComponent(raw)}`:'/api/amazon/go?shortcut=deals';
    window.open(target,'_blank','noopener,noreferrer');
    return;
  }
  const resolved=await resolveAmazonInput(raw);
  if(resolved?.url){
    showAmazonPreview({
      badge:resolved.asin?`Produto ${resolved.asin} · Link de apoio pronto`:'Link de apoio pronto',
      note:'Link convertido! Clique em "Comprar apoiando o Achô" abaixo caso o navegador bloqueie nova aba.',
      url:resolved.url,
      label:resolved.label,
    });
    window.open(resolved.url,'_blank','noopener,noreferrer');
  }
});
async function copyAmazonLink(){
  const resolved=await resolveAmazonInput($('amazonQuery')?.value);
  if(!resolved?.url)return;
  try{await navigator.clipboard.writeText(resolved.url);toast('Link de apoio Amazon copiado!','copy')}
  catch{toast('Link gerado: '+resolved.url,'alert')}
}
$('amazonCopy')?.addEventListener('click',copyAmazonLink);
$('amazonPreviewCopy')?.addEventListener('click',copyAmazonLink);
$('amazonShare')?.addEventListener('click',async()=>{
  const raw=$('amazonQuery')?.value?.trim()||'';
  const resolved=await resolveAmazonInput(raw);
  if(!resolved?.url)return;
  const fallbackShare=buildAmazonSupportShareData(resolved.url,resolved.label);
  const data={title:'Link Amazon · Achô',text:resolved.shareText||fallbackShare.text,url:resolved.url};
  sharePayload({...data,successMessage:'Link Amazon copiado para compartilhar!'});
});

function hideShopeePreview(){
  const box=$('shopeePreview');
  if(box)box.hidden=true;
}
function showShopeePreview({badge,note,url,label=''}){
  const box=$('shopeePreview');
  if(!box||!url)return;
  $('shopeePreviewStatus').textContent=badge;
  $('shopeePreviewNote').textContent=note;
  $('shopeePreviewUrl').textContent=url;
  $('shopeePreviewOpen').href=url;
  const share=buildShopeeSupportShareData(url,label);
  $('shopeePreviewWa').href=share.whatsappUrl;
  box.hidden=false;
}
async function resolveShopeeInput(rawInput,{silent=false}={}){
  const input=String(rawInput||'').trim();
  const info=classifyShopeeInput(input);
  if(info.kind==='external_url'){
    if(!silent)toast('Cole um link oficial da Shopee Brasil (shopee.com.br ou s.shopee.com.br) ou digite o produto.','alert');
    return null;
  }
  if(state.resolvedShopeeLinks.has(input))return state.resolvedShopeeLinks.get(input);
  const res=await fetch('/api/shopee/sitestripe-link',{
    method:'POST',
    headers:{'Content-Type':'application/json',Accept:'application/json'},
    body:JSON.stringify({input}),
    signal:AbortSignal.timeout(7000),
  });
  const data=await res.json().catch(()=>({}));
  if(!res.ok||!data.ok||!data.url){
    if(!silent)toast(data.error||'Não foi possível gerar o link Shopee agora.','alert');
    return null;
  }
  const resolved={
    ok:true,
    kind:data.kind||info.kind,
    shopId:data.shopId||null,
    itemId:data.itemId||null,
    resolvedFromShortLink:Boolean(data.resolvedFromShortLink),
    url:data.url,
    shareText:data.shareText||'',
    whatsappUrl:data.whatsappUrl||'',
    label:info.kind==='search'?input:(data.itemId?`Produto ${data.itemId}`:''),
  };
  state.resolvedShopeeLinks.set(input,resolved);
  return resolved;
}
let shopeePreviewTimer;
function refreshShopeePreviewFromInput({immediate=false}={}){
  clearTimeout(shopeePreviewTimer);
  const raw=$('shopeeQuery')?.value?.trim()||'';
  if(!raw){hideShopeePreview();return}
  const info=classifyShopeeInput(raw);
  if(info.kind==='external_url'){hideShopeePreview();return}
  const run=async()=>{
    const resolved=await resolveShopeeInput(raw,{silent:!immediate});
    if($('shopeeQuery')?.value?.trim()!==raw)return;
    if(resolved?.url){
      showShopeePreview({
        badge:resolved.itemId?`Produto ${resolved.itemId} · Link de apoio pronto`:(resolved.resolvedFromShortLink?'Link curto convertido · Link de apoio':'Link Shopee · Apoio pronto'),
        note:'Link oficial com seu apoio ao Achô ativado na Shopee Brasil.',
        url:resolved.url,
        label:resolved.label,
      });
    }
  };
  if(info.kind==='product'||info.kind==='shopee_url'||isShopeeShortLink(raw)||immediate){
    if(immediate)void run();
    else shopeePreviewTimer=setTimeout(run,350);
  }else{
    hideShopeePreview();
  }
}
$('shopeeQuery')?.addEventListener('input',()=>{state.shopeeTouched=Boolean($('shopeeQuery').value.trim());refreshShopeePreviewFromInput()});
$('shopeeQuery')?.addEventListener('paste',()=>setTimeout(()=>refreshShopeePreviewFromInput({immediate:true}),10));
$('shopeeConvert')?.addEventListener('click',async()=>{
  const raw=$('shopeeQuery')?.value?.trim()||'';
  const resolved=await resolveShopeeInput(raw);
  if(resolved?.url){
    showShopeePreview({
      badge:resolved.itemId?`Produto ${resolved.itemId} · Link de apoio pronto`:(!raw?'Ofertas Relâmpago · Link de apoio pronto':'Link Shopee pronto'),
      note:'Tudo certo! Abra o link abaixo para comprar apoiando o Achô (ou copie e compartilhe).',
      url:resolved.url,
      label:resolved.label,
    });
    toast('Link Shopee de apoio gerado!','sparkle');
  }
});
$('shopeeForm')?.addEventListener('submit',async e=>{
  e.preventDefault();
  const raw=$('shopeeQuery')?.value?.trim()||'';
  const info=classifyShopeeInput(raw);
  if(info.kind==='external_url'){
    toast('Cole um link oficial da Shopee Brasil (shopee.com.br ou s.shopee.com.br) ou digite o produto.','alert');
    return;
  }
  if(!isShopeeShortLink(raw)){
    const target=raw?`/api/shopee/go?input=${encodeURIComponent(raw)}`:'/api/shopee/go?shortcut=deals';
    window.open(target,'_blank','noopener,noreferrer');
    return;
  }
  const resolved=await resolveShopeeInput(raw);
  if(resolved?.url){
    showShopeePreview({
      badge:resolved.itemId?`Produto ${resolved.itemId} · Link de apoio pronto`:'Link Shopee pronto',
      note:'Link convertido! Clique em "Comprar apoiando o Achô" abaixo caso o navegador bloqueie nova aba.',
      url:resolved.url,
      label:resolved.label,
    });
    window.open(resolved.url,'_blank','noopener,noreferrer');
  }
});
async function copyShopeeLink(){
  const resolved=await resolveShopeeInput($('shopeeQuery')?.value);
  if(!resolved?.url)return;
  try{await navigator.clipboard.writeText(resolved.url);toast('Link de apoio Shopee copiado!','copy')}
  catch{toast('Link gerado: '+resolved.url,'alert')}
}
$('shopeeCopy')?.addEventListener('click',copyShopeeLink);
$('shopeePreviewCopy')?.addEventListener('click',copyShopeeLink);
$('shopeeShare')?.addEventListener('click',async()=>{
  const raw=$('shopeeQuery')?.value?.trim()||'';
  const resolved=await resolveShopeeInput(raw);
  if(!resolved?.url)return;
  const fallbackShare=buildShopeeSupportShareData(resolved.url,resolved.label);
  const data={title:'Link Shopee · Achô',text:resolved.shareText||fallbackShare.text,url:resolved.url};
  sharePayload({...data,successMessage:'Link Shopee copiado para compartilhar!'});
});

for(const id of ['type','risk','sort'])$(id).addEventListener('change',()=>update({transition:true}));
for(const id of ['minPrice','maxPrice'])$(id)?.addEventListener('input',()=>{clearTimeout(rangeTimer);rangeTimer=setTimeout(()=>update(),220)});
$('discount').addEventListener('input',()=>{paintRange();clearTimeout(rangeTimer);rangeTimer=setTimeout(()=>update(),120)});
$('clear').addEventListener('click',reset);
$('hot').addEventListener('click',()=>{setHot(!state.hot);update({transition:true})});
$('onlyWithCoupon')?.addEventListener('click',()=>{setOnlyWithCoupon(!state.onlyWithCoupon);update({transition:true})});
$('onlyFreeShipping')?.addEventListener('click',()=>{setOnlyFreeShipping(!state.onlyFreeShipping);update({transition:true})});
$('saved').addEventListener('click',()=>{
  setSavedOnly(!state.savedOnly);
  update({transition:true});
  if($('vitrine').getBoundingClientRect().top>innerHeight*.6)$('vitrine').scrollIntoView({behavior:calm()?'auto':'smooth'});
});
$('more').addEventListener('click',()=>{state.limit+=PAGE_STEP;render()});
$('filtersToggle').addEventListener('click',()=>{
  const open=$('filters').classList.toggle('open');
  $('filtersToggle').setAttribute('aria-expanded',String(open));
});
$('backTop').addEventListener('click',()=>scrollTo({top:0,behavior:calm()?'auto':'smooth'}));

document.addEventListener('keydown',e=>{
  if(e.key!=='/'||e.ctrlKey||e.metaKey||e.altKey||dialog.open||supportDialog?.open)return;
  if(e.target.closest('input,select,textarea,[contenteditable]'))return;
  e.preventDefault();$('q').focus();
});

let ticking=false;
let lastScrollY=scrollY;
addEventListener('scroll',()=>{
  if(ticking)return;
  ticking=true;
  requestAnimationFrame(()=>{
    ticking=false;
    const y=scrollY;
    const header=$('siteHeader');
    header.classList.toggle('scrolled',y>8);
    // No mobile, recolhe a linha do logo ao rolar para baixo e mantém fixa só busca + salvos
    if(y>48)header.classList.add('is-compact');
    else if(y<12)header.classList.remove('is-compact');

    // Voltar ao topo aparece apenas quando o usuário rola para cima após descer a página
    const bt=$('backTop');
    if(y<=320){
      bt.classList.remove('show');
    }else if(y<lastScrollY-6){
      bt.classList.add('show');
    }else if(y>lastScrollY+6){
      bt.classList.remove('show');
    }
    lastScrollY=y;
  });
},{passive:true});

document.addEventListener('visibilitychange',()=>{if(!document.hidden){poll();updateUpdatedAgo()}});
setInterval(poll,POLL_MS);
setInterval(updateUpdatedAgo,30000);

syncAmazonStrip();syncShopeeStrip();syncSearchButtons();persist();paintRange();
options('risk',risks,'Todos');renderStoreChips(['Amazon','Shopee']);options('type',[],'Todos');
load();
