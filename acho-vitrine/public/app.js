import {money,discount,filterOffers,safeLink,safeImage,risks,pitch,timeLeft,timeAgo,isShareableStore,buildOfferShareData,buildAmazonSupportShareData,classifyAmazonInput,isAmazonMobileShortLink,buildShopeeSupportShareData,classifyShopeeInput,isShopeeShortLink,normalizeStoreSearchTerm} from './domain.js';

const $=id=>document.getElementById(id);
const NS='http://www.w3.org/2000/svg';
const DEFAULT_PAGE_SIZE=20;
const PAGE_SIZE_KEY='acho:page_size';
const PAGE_SIZE_VALUES=new Set(['15','20','30','40','60','all']);
function readSavedPageSize(){
  try{
    const raw=localStorage.getItem(PAGE_SIZE_KEY);
    if(raw&&PAGE_SIZE_VALUES.has(raw))return raw;
  }catch{}
  return String(DEFAULT_PAGE_SIZE);
}
function pageStep(size=state.pageSize){
  if(size==='all')return Infinity;
  const n=Number(size);
  return Number.isFinite(n)&&n>0?n:DEFAULT_PAGE_SIZE;
}
const initialPageSize=readSavedPageSize();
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
  {id:'1212',label:'12.12 Shopee',path:'/api/shopee/go?shortcut=1212'},
  {id:'daily',label:'Ofertas do Dia',path:'/api/shopee/go?shortcut=daily'},
  {id:'deals',label:'Ofertas Relâmpago',path:'/api/shopee/go?shortcut=deals'},
  {id:'coupons',label:'Cupons do Dia',path:'/api/shopee/go?shortcut=coupons'},
  {id:'official',label:'Shopee Oficial',path:'/api/shopee/go?shortcut=official'},
  {id:'celulares',label:'Celulares',path:'/api/shopee/go?q=smartphone'},
  {id:'informatica',label:'Informática',path:'/api/shopee/go?q=notebook+ssd+monitor'},
  {id:'casa',label:'Casa & Cozinha',path:'/api/shopee/go?q=air+fryer+cafeteira'},
];

const QUICK_SEARCH_PRESETS=[
  {label:'Air Fryer',term:'Air Fryer'},
  {label:'Mouse',term:'Mouse'},
  {label:'Mousepad',term:'Mousepad'},
  {label:'Smart TV',term:'Smart TV'},
  {label:'Fone Bluetooth',term:'Fone Bluetooth'},
  {label:'Teclado',term:'Teclado'},
  {label:'Monitor',term:'Monitor'},
  {label:'Notebook',term:'Notebook'},
  {label:'SSD',term:'SSD'},
  {label:'Cafeteira',term:'Cafeteira'},
  {label:'Celular',term:'Celular'},
  {label:'Amazon',store:'Amazon'},
  {label:'Shopee',store:'Shopee'},
];

const state={items:[],categories:new Set(),stores:new Set(),campaign1212:false,hot:false,onlyWithCoupon:false,onlyFreeShipping:false,savedOnly:false,pageSize:initialPageSize,limit:pageStep(initialPageSize),mode:'demo',loaded:false,fresh:new Set(),pending:null,snapshot:'',collecting:false,searching:false,searchTerm:'',searchPages:new Map(),collection:null,lastCollectAt:0,amazon:{enabled:true,shareEnabled:true,shortcuts:DEFAULT_AMAZON_SHORTCUTS},amazonTouched:false,shopee:{enabled:true,shareEnabled:true,shortcuts:DEFAULT_SHOPEE_SHORTCUTS},shopeeTouched:false,deepLinkHandled:false,resolvedAmazonLinks:new Map(),resolvedShopeeLinks:new Map(),availableStores:['Amazon','Shopee']};
const OFFERS_CACHE_KEY='acho:offers_cache_v2';
const OFFERS_CACHE_MAX_AGE_MS=1800_000;
function readCachedOffers(){
  try{
    localStorage.removeItem('acho:offers_cache_v1');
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
      offers:data.offers.slice(0,150),
    }));
  }catch{}
}
const cache=new Map();      // id -> {sig, el}: reaproveita cards para não piscar nem recarregar imagens
const vtNames=new Map();    // id -> view-transition-name estável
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
  bolt:'<path d="M13 3 5 14h6l-1 7 8-11h-6z"/>',
  ticket:'<path d="M3 9V6h18v3a3 3 0 0 0 0 6v3H3v-3a3 3 0 0 0 0-6z"/><path d="M14 6v2M14 11v2M14 16v2"/>',
  flame:'<path d="M12 21c-4 0-7-2.7-7-6.5 0-3.4 2.5-5.3 3.5-8.5 1.6 1.4 2.4 3 2.5 4.5C12.5 9 13.5 6.5 13 3c3.5 2.3 6 6.3 6 11 0 4-3 7-7 7z"/>',
  shield:'<path d="M12 3 5 6v6c0 4.4 3 7.7 7 9 4-1.3 7-4.6 7-9V6z"/>',
  clock:'<circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3 2"/>',
  alert:'<path d="M12 4 2.8 20h18.4z"/><path d="M12 10v4M12 17h.01"/>',
  refresh:'<path d="M20 11a8 8 0 1 0-2.3 5.7M20 5v6h-6"/>',
  sparkle:'<path d="M12 3c.6 4.6 3.4 7.4 8 8-4.6.6-7.4 3.4-8 8-.6-4.6-3.4-7.4-8-8 4.6-.6 7.4-3.4 8-8z"/>',
  close:'<path d="M6 6l12 12M18 6 6 18"/>',
  update:'<circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3 2"/>',
  store:'<path d="M4 9h16l-1.5-4h-13zM5 9v10h14V9M10 19v-5h4v5"/>',
  search:'<circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/>',
  truck:'<path d="M3 7h11v9H3zM14 10h4l3 3v3h-7"/><circle cx="7" cy="17.5" r="1.8"/><circle cx="17" cy="17.5" r="1.8"/>',
  star:'<path d="m12 3.5 2.6 5.3 5.9.9-4.3 4.1 1 5.8-5.2-2.7-5.2 2.7 1-5.8-4.3-4.1 5.9-.9z"/>',
  seal:'<path d="M12 3l2.2 1.6 2.7-.1.8 2.6 2.2 1.6-.9 2.6.9 2.6-2.2 1.6-.8 2.6-2.7-.1L12 21l-2.2-1.6-2.7.1-.8-2.6-2.2-1.6.9-2.6-.9-2.6 2.2-1.6.8-2.6 2.7.1z"/><path d="m9 12 2 2 4-4"/>',
  bag:'<path d="M5 8h14l-1 12H6zM9 8V6a3 3 0 0 1 6 0v2"/>',
  globe:'<circle cx="12" cy="12" r="8.5"/><path d="M3.5 12h17M12 3.5c2.5 2.6 3.5 5.4 3.5 8.5s-1 5.9-3.5 8.5c-2.5-2.6-3.5-5.4-3.5-8.5s1-5.9 3.5-8.5z"/>',
  box:'<path d="M4 8l8-4 8 4v8l-8 4-8-4zM4 8l8 4 8-4M12 12v8"/>',
  copy:'<rect x="9" y="9" width="11" height="11" rx="2"/><path d="M5 15V5a1 1 0 0 1 1-1h10"/>',
  check:'<path d="m5 12 5 5 9-10"/>',
  chart:'<path d="M4 19h16M6 15l4-4 3 3 5-6"/>',
  wallet:'<path d="M4 7h15v12H4zM4 7l11-3v3M15 13h4"/>',
  share:'<circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><path d="m8.6 13.5 6.8 4M15.4 6.5l-6.8 4"/>',
  external:'<path d="M15 3h6v6M10 14 21 3M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/>'
};

/* ── Utilidades de DOM ───────────────────────────────────────────────────── */
function el(tag,cls,text){const e=document.createElement(tag);if(cls)e.className=cls;if(text!==undefined)e.textContent=text;return e}
function icon(name,cls='ico'){const s=document.createElementNS(NS,'svg');s.setAttribute('viewBox','0 0 24 24');s.setAttribute('class',cls);s.setAttribute('aria-hidden','true');s.innerHTML=icons[name];return s}
function drawing(o){const s=document.createElementNS(NS,'svg');s.setAttribute('viewBox','0 0 48 48');s.setAttribute('class','fallback');s.setAttribute('aria-hidden','true');s.innerHTML=drawings[inferDrawingKey(o)];return s}
function tint(s){let h=0;for(const c of String(s))h=(h*31+c.codePointAt(0))>>>0;return 'tint-'+(h%6)}
function replay(node,cls){if(calm()||!node)return;node.classList.remove(cls);void node.offsetWidth;node.classList.add(cls)}
function vtName(id){if(!vtNames.has(id))vtNames.set(id,'offer-'+(vtNames.size+1));return vtNames.get(id)}
function plural(n,one,many){return n+' '+(n===1?one:many)}

/* ── Blocos visuais de uma oferta ────────────────────────────────────────── */
function isShopeeImgUrl(raw){
  try{
    const h=new URL(raw).hostname.toLowerCase();
    return h==='susercontent.com'||h.endsWith('.susercontent.com')||h==='cf.shopee.com.br'||h==='cf.shopee.sg';
  }catch{return false}
}
function media(o,cls,priority=false){
  const box=el('div',cls+' '+tint(o.category));
  box.append(drawing(o),el('span','placeholder-label','Imagem indisponível · '+o.store));
  const src=safeImage(o.imageUrl);
  if(src){
    box.classList.add('is-loading');
    // Fotos locais já vêm enquadradas (quadradas, fundo creme): preenchem a área.
    // Imagens externas (geralmente fundo branco) ficam inteiras e se fundem ao fundo do card.
    const img=el('img',src.startsWith('/images/')?'cover':'');img.alt=o.title;img.loading=priority?'eager':'lazy';img.decoding='async';img.referrerPolicy='no-referrer';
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
function badges(o){
  const wrap=el('div','badges');const d=discount(o);
  if(o.campaignBadge==='12.12'){const b=el('span','badge badge-campaign');b.append(icon('bolt'),el('span','','12.12'));wrap.append(b)}
  if(d>0)wrap.append(el('span','badge badge-off','−'+d+'%'));
  const badgeKind=o.freshnessBadge||(state.fresh.has(o.id)?'NOVO':null);
  if(badgeKind==='NOVO'){const b=el('span','badge badge-new');b.append(icon('sparkle'),el('span','','NOVO'));wrap.append(b)}
  else if(badgeKind==='ATUALIZADO'){const b=el('span','badge badge-updated');b.append(icon('update'),el('span','','ATUALIZADO'));wrap.append(b)}
  if(o.sandbox){const b=el('span','badge badge-sandbox','Sandbox');b.title='Dado de homologação: não é uma oferta real';wrap.append(b)}
  return wrap;
}
function perks(list){const row=el('div','perks');for(const k of list){const s=el('span','perk perk-'+k.icon+(k.tone?' '+k.tone:''));s.append(icon(k.icon),el('span','',k.text));row.append(s)}return row}
function heartButton(o,wide=false){
  const b=el('button','heart'+(wide?' heart-wide':''));b.type='button';b.dataset.id=o.id;b.dataset.title=o.title;
  b.append(icon('heart'));if(wide)b.append(el('span','heart-text'));
  paintHeart(b);
  b.addEventListener('click',e=>{e.stopPropagation();toggleSave(o)});
  return b;
}
function paintHeart(b){const on=saved.has(b.dataset.id);b.setAttribute('aria-pressed',String(on));b.setAttribute('aria-label',(on?'Remover dos salvos: ':'Salvar: ')+b.dataset.title);const t=b.querySelector('.heart-text');if(t)t.textContent=on?'Salvo':'Salvar'}
function countdown(o){const left=timeLeft(o.expiresAt);if(!left)return null;const c=el('span','countdown');c.dataset.expires=o.expiresAt;c.append(icon('clock'),el('span','',left));return c}
function pricing(o,p){
  const box=el('div','pricing');
  if(discount(o)>0)box.append(el('span','old',money(o.originalPrice)));
  box.append(el('strong','price',money(o.price)));
  if(p.savings)box.append(el('span','save',p.savings));
  if(p.priceNote)box.append(el('span','price-note',p.priceNote));
  return box;
}
function kicker(k){const p=el('p','kicker kicker-'+k.icon);p.append(icon(k.icon),el('span','',k.text));return p}
function riskPill(o){const s=el('span','risk risk-'+o.risk);s.title=o.riskReason;s.append(icon('shield'),el('span','',riskLabels[o.risk]));return s}
function heatMeter(o){
  const h=Math.round(Math.max(0,Math.min(100,o.heat)));
  const box=el('div','heat'+(h>=80?' is-hot':''));box.setAttribute('role','img');box.setAttribute('aria-label',`Calor da oferta: ${h} de 100`);
  const track=el('span','heat-track');const fill=el('span','heat-fill');fill.style.setProperty('--v',h+'%');track.append(fill);
  box.append(icon('flame'),track,el('b','',String(h)));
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
      replay(b,'pop');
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
  const card=el('article','offer'+(o.campaignBadge==='12.12'?' offer-campaign':''));card.dataset.id=o.id;card.style.viewTransitionName=vtName(o.id);
  const visual=media(o,'visual',index<4);
  visual.append(badges(o),heartButton(o));
  if(o.heat>=80){const hot=el('span','hot');hot.append(icon('flame'),el('span','','Quente'));visual.append(hot)}
  const cd=countdown(o);if(cd)visual.append(cd);

  const body=el('div','offerbody');
  const meta=el('div','meta');meta.append(el('span','avatar',o.store.trim().charAt(0).toUpperCase()),el('span','store-name',o.store),el('span','sep','•'),el('span','type',o.type));
  const title=el('h3','title',o.title);
  body.append(meta,title,el('p','pitch',p.headline),pricing(o,p));
  if(o.couponCode)body.append(cardCouponChip(o));
  else if(p.kicker)body.append(kicker(p.kicker));
  if(p.perks.length)body.append(perks(p.perks.slice(0,3)));
  const signals=el('div','signals');signals.append(riskPill(o));if(o.heat>0)signals.append(heatMeter(o));
  const cardActions=el('div','card-actions');
  const cta=el('button','btn btn-lime');cta.type='button';cta.append(el('span','','Ver detalhes'),icon('arrow'));
  cta.addEventListener('click',e=>{e.stopPropagation();openDetail(o)});
  const shareBtn=el('button','icon-btn share-card-btn');shareBtn.type='button';
  shareBtn.setAttribute('aria-label','Compartilhar oferta: '+o.title);
  shareBtn.title=isShareableStore(o.store)?`Compartilhar oferta (${o.store} habilitada no Achô)`:'Compartilhar oferta';
  shareBtn.append(icon('share'));
  shareBtn.addEventListener('click',e=>{e.stopPropagation();shareOffer(o)});
  cardActions.append(cta,shareBtn);
  body.append(signals,cardActions);
  card.append(visual,body);
  card.addEventListener('click',e=>{if(!e.target.closest('button'))openDetail(o)});
  return card;
}
function cardFor(o,index=99){
  const sig=JSON.stringify(o)+(state.fresh.has(o.id)?'*':'');
  let c=cache.get(o.id);
  if(!c||c.sig!==sig){c={sig,el:buildCard(o,index)};cache.set(o.id,c)}
  const heart=c.el.querySelector('.heart');if(heart)paintHeart(heart);
  return c.el;
}

/* ── Detalhes (modal) ────────────────────────────────────────────────────── */
const dialog=$('detail');let lastFocus=null;
function openDetail(o){
  const p=pitch(o);
  const visual=media(o,'visual detail-visual');visual.append(badges(o));
  const cd=countdown(o);if(cd)visual.append(cd);

  const info=el('div','detail-info');
  const meta=el('div','meta');meta.append(el('span','avatar',o.store.trim().charAt(0).toUpperCase()),el('span','store-name',o.store),el('span','sep','•'),el('span','type',o.type),el('span','sep','•'),el('span','type',o.category));
  const h=el('h2','',o.title);h.id='detailTitle';
  info.append(meta,h,el('p','pitch pitch-lg',p.headline),el('p','tagline',p.tagline));
  const priceBox=el('div','price-box');priceBox.append(pricing(o,p));
  if(o.couponCode)priceBox.append(couponRow(o));
  else if(p.kicker)priceBox.append(kicker(p.kicker));
  if(p.perks.length)priceBox.append(perks(p.perks));
  info.append(priceBox);

  const riskCard=el('div','risk-card risk-card-'+o.risk);
  const rh=el('div','risk-card-head');rh.append(riskPill(o));if(o.heat>0)rh.append(heatMeter(o));
  riskCard.append(rh,el('p','risk-reason',o.riskReason));
  if(p.caution){const c=el('p','caution');c.append(icon('alert'),el('span','',p.caution));riskCard.append(c)}
  info.append(riskCard);

  const facts=el('ul','facts');
  const fact=(name,txt)=>{const li=el('li');li.append(icon(name),el('span','',txt));facts.append(li)};
  const num=n=>n.toLocaleString('pt-BR',{maximumFractionDigits:1});
  if(o.sandbox)fact('alert','Dado de homologação (sandbox): não é uma oferta real.');
  fact('update','Atualizada '+timeAgo(o.updatedAt)+' · '+new Date(o.updatedAt).toLocaleString('pt-BR',{dateStyle:'short',timeStyle:'short'}));
  if(o.expiresAt)fact('clock',timeLeft(o.expiresAt)||'Oferta encerrada');
  fact('store',o.seller?`Vendedor: ${o.seller}${o.officialStore?' (loja oficial)':''}`:`Compra feita direto na ${o.store}`);
  if(o.rating)fact('star',`Nota ${num(o.rating)} de 5`+(o.reviews?` · ${o.reviews.toLocaleString('pt-BR')} avaliações`:'')+(o.sold?` · ${o.sold.toLocaleString('pt-BR')} vendidos`:''));
  if(o.freeShipping)fact('truck','Frete grátis');else if(o.shippingCost>0)fact('truck','Frete a partir de '+money(o.shippingCost));
  if(o.stock>0)fact('box',`${o.stock} unidade${o.stock>1?'s':''} em estoque`);
  if(o.pixPrice>0&&o.installment)fact('wallet',o.installment);
  if(o.medianPrice30d||o.lowestPrice90d)fact('chart',[o.medianPrice30d&&'Mediana em 30 dias: '+money(o.medianPrice30d),o.lowestPrice90d&&'Menor preço em 90 dias: '+money(o.lowestPrice90d)].filter(Boolean).join(' · '));
  if(o.international)fact('globe','Compra internacional'+(o.importTax>0?`: + ${money(o.importTax)} de imposto estimado`:'')+(o.effectiveCost?` · custo estimado ${money(o.effectiveCost)}`:''));
  info.append(facts);

  const actions=el('div','detail-actions');
  const outboundLink=safeLink(o.url);
  if(state.mode==='live'&&outboundLink){const a=el('a','btn btn-lime btn-lg');a.href=outboundLink;a.target='_blank';a.rel='noopener noreferrer sponsored';a.append(el('span','','Ir para a '+o.store),icon('arrow'));actions.append(a)}
  else actions.append(el('p','unavailable',state.mode==='demo'?'Modo demonstração: link de compra indisponível.':'Link de compra indisponível para esta oferta.'));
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
    try{await navigator.clipboard.writeText(o.couponCode);b.replaceChildren(icon('check'),el('span','','Copiado'));replay(b,'pop');toast('Cupom '+o.couponCode+' copiado','ticket')}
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
function closeDetail(){
  if(!dialog.open||dialog.classList.contains('closing'))return;
  clearOfferQueryParam();
  const done=()=>{dialog.classList.remove('closing');dialog.close();if(lastFocus&&lastFocus.isConnected)lastFocus.focus({preventScroll:true})};
  if(calm())return done();
  dialog.classList.add('closing');
  const timer=setTimeout(finish,400);
  function finish(e){if(e&&e.target!==dialog)return;clearTimeout(timer);dialog.removeEventListener('animationend',finish);done()}
  dialog.addEventListener('animationend',finish);
}
dialog.addEventListener('cancel',e=>{e.preventDefault();closeDetail()});
dialog.addEventListener('click',e=>{if(e.target===dialog)closeDetail()});
$('close').addEventListener('click',closeDetail);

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
  const shortcuts=Array.isArray(state.shopee?.shortcuts)&&state.shopee.shortcuts.length
    ?state.shopee.shortcuts
    :DEFAULT_SHOPEE_SHORTCUTS;
  if(row){
    row.replaceChildren(...shortcuts.map(item=>{
      const a=el('a','amazon-shortcut');a.href=item.path||'/api/shopee/go?shortcut=deals';a.target='_blank';a.rel='noopener noreferrer sponsored';
      a.append(el('span','',item.label),icon('arrow'));
      return a;
    }));
  }
}

/* ── Salvos e feedback ───────────────────────────────────────────────────── */
function persist(){try{localStorage.setItem(SAVED_KEY,JSON.stringify([...saved]))}catch{}$('count').textContent=saved.size;$('saved').classList.toggle('has-items',saved.size>0)}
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
    campaign:state.campaign1212?'12.12':'',
    hot:state.hot,
    onlyWithCoupon:state.onlyWithCoupon,
    onlyFreeShipping:state.onlyFreeShipping,
    saved:state.savedOnly?[...saved]:null,
  };
}
function options(id,values,all){
  const select=$(id),current=select.value;
  select.replaceChildren(new Option(all,''),...values.map(v=>new Option(riskLabels[v]||v,v)));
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
function setCampaign1212(v){state.campaign1212=v;$('campaign1212')?.setAttribute('aria-pressed',String(v))}
function setHot(v){state.hot=v;$('hot').setAttribute('aria-pressed',String(v))}
function setOnlyWithCoupon(v){state.onlyWithCoupon=v;$('onlyWithCoupon')?.setAttribute('aria-pressed',String(v))}
function setOnlyFreeShipping(v){state.onlyFreeShipping=v;$('onlyFreeShipping')?.setAttribute('aria-pressed',String(v))}
function setSavedOnly(v){state.savedOnly=v;$('saved').setAttribute('aria-pressed',String(v))}
function paintRange(){const r=$('discount');r.style.setProperty('--p',(r.value/r.max*100)+'%');$('discountValue').textContent=r.value+'%'}
function update(opts){state.limit=pageStep();render(opts)}
function reset(){
  state.categories.clear();state.stores.clear();
  setCampaign1212(false);setHot(false);setOnlyWithCoupon(false);setOnlyFreeShipping(false);setSavedOnly(false);
  for(const id of ['q','type','risk'])$(id).value='';
  if($('minPrice'))$('minPrice').value='';
  if($('maxPrice'))$('maxPrice').value='';
  $('discount').value=0;$('sort').value='recent';paintRange();
  renderStoreChips(state.availableStores);
  syncQuickSearches();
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
  if(f.type)add(f.type,()=>{$('type').value=''});
  if(f.risk)add(riskLabels[f.risk],()=>{$('risk').value=''});
  if(f.minDiscount>0)add(`≥ ${f.minDiscount}% off`,()=>{$('discount').value=0;paintRange()});
  if(state.campaign1212)add('12.12 Shopee',()=>setCampaign1212(false));
  if(state.onlyWithCoupon)add('Com cupom',()=>setOnlyWithCoupon(false));
  if(state.onlyFreeShipping)add('Frete grátis',()=>setOnlyFreeShipping(false));
  if(state.savedOnly)add('Salvos',()=>setSavedOnly(false));
  $('active').replaceChildren(...pills.map(([label,clear])=>{
    const b=el('button','pill');b.type='button';b.setAttribute('aria-label','Remover filtro '+label);
    b.append(el('span','',label),icon('close'));
    b.addEventListener('click',()=>{clear();update({transition:true})});
    return b;
  }));
  const n=pills.length+(state.hot?1:0)+(state.campaign1212?1:0);
  $('filtersToggle').querySelector('span').textContent=n?`Filtros (${n})`:'Mostrar';
}

/* ── Renderização da vitrine ─────────────────────────────────────────────── */
function render({transition=false}={}){
  if(!state.loaded)return;
  const f=currentFilters();
  const list=filterOffers(state.items,f);
  const visible=state.limit===Infinity?list:list.slice(0,state.limit);
  $('total').textContent=list.length
    ? `${plural(list.length,'oferta encontrada','ofertas encontradas')}${visible.length<list.length?` · exibindo ${visible.length}`:''}`
    : 'Nenhuma oferta encontrada';
  const catHeading=state.categories.size===1?[...state.categories][0]:(state.categories.size>1?`${state.categories.size} categorias`:'');
  $('heading').textContent=state.savedOnly?'Seus achados salvos':catHeading||(f.q?`Resultados para “${f.q}”`:'Ofertas selecionadas');
  const rest=state.limit===Infinity?0:list.length-visible.length;
  $('more').hidden=rest<=0;$('more').textContent=`Mostrar mais (${rest} restante${rest===1?'':'s'})`;
  syncQuickSearches();syncSearchButtons();
  activeFilters(f);

  const grid=$('cards');
  const before=new Set([...grid.children].map(n=>n.dataset.id).filter(Boolean));
  const nodes=visible.map((o,i)=>cardFor(o,i));
  const moreSearchNode=(f.q&&list.length>0)?searchMoreCard(f.q):null;
  const apply=()=>{grid.replaceChildren(...nodes,...(moreSearchNode?[moreSearchNode]:[]));if(!list.length)grid.append(emptyState());grid.setAttribute('aria-busy','false');tick(true)};
  if(transition&&before.size&&!calm()&&document.startViewTransition){document.startViewTransition(apply);return}
  apply();
  let k=0;for(const n of nodes)if(!before.has(n.dataset.id))animateIn(n,k++);
  const empty=grid.querySelector('.empty');if(empty)animateIn(empty,0);
}
function animateIn(node,i){
  if(calm())return;
  node.style.setProperty('--d',Math.min(i,10)*55+'ms');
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
    const searchBtn=el('button','btn btn-lime');searchBtn.type='button';
    searchBtn.disabled=state.searching;
    searchBtn.append(icon('search'),el('span','',state.searching?`Buscando “${qVal}”…`:`Buscar “${qVal}” agora nas lojas`));
    searchBtn.addEventListener('click',()=>triggerProductSearch(qVal));
    actions.append(searchBtn);
  }
  const b=el('button',qVal?'btn btn-outline':'btn btn-lime');b.type='button';b.textContent=nothingSaved?'Ver todas as ofertas':'Limpar filtros';b.addEventListener('click',reset);
  actions.append(b);
  if(state.stores.has('Amazon')||qVal){
    const amz=el('a','btn btn-plum');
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
    ? `Consultando todas as lojas (página ${nextPage}) por ofertas de “${query}”…`
    : `Forçar a API a buscar mais promoções de “${query}” em todas as lojas parceiras.`);
  const btn=el('button','btn btn-lime');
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
  const b=el('button','btn btn-lime');b.type='button';b.append(icon('refresh'),el('span','','Tentar novamente'));b.addEventListener('click',load);
  box.append(b);
  return box;
}
function skeletons(n=10){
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
  $('categories').replaceChildren(...values.map(([v,n],i)=>{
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
    if(!chipsShown){b.classList.add('chip-in');b.style.setProperty('--d',i*45+'ms')}
    return b;
  }));
  chipsShown=true;
}
let chipsShown=false;

function countUp(node,to,suffix=''){
  if(calm()){node.textContent=to+suffix;return}
  const start=performance.now(),dur=1100;
  const step=t=>{const k=Math.min(1,(t-start)/dur),e=1-Math.pow(1-k,4);node.textContent=Math.round(to*e)+suffix;if(k<1)requestAnimationFrame(step)};
  requestAnimationFrame(step);
}
function stats(animate){
  const live=filterOffers(state.items,{});
  const values=[['statTotal',live.length,''],['statMax',live.reduce((m,o)=>Math.max(m,discount(o)),0),'%'],['statStores',new Set(live.map(o=>o.store)).size,'']];
  for(const [id,v,s] of values){const n=$(id);animate?countUp(n,v,s):n.textContent=v+s}
}
function setStatus(kind,text){const s=$('mode');s.className='status '+kind;s.replaceChildren(el('span','dot'),el('span','',text))}

/* ── Dados: carga inicial, coleta em tempo real e contagem regressiva ───── */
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
function paintStatus(data){
  const hour=new Date(data?.fetchedAt||Date.now()).toLocaleTimeString('pt-BR',{hour:'2-digit',minute:'2-digit'});
  if((data?.mode||state.mode)==='demo'){setStatus('demo','Modo demonstração · preços e riscos fictícios; imagens ilustrativas geradas por IA. Nenhuma compra disponível.');return}
  const offers=data?.offers||state.items;
  const sandbox=offers.filter(o=>o.sandbox).length;
  const col=data?.collection||state.collection;
  const storesInfo=col&&col.storesOk?` de ${plural(col.storesOk,'loja','lojas')}`:'';
  const busy=state.searching||state.collecting;
  const liveTag=state.searching
    ? `Ao vivo · buscando “${state.searchTerm}” nas lojas em tempo real…`
    : state.collecting
      ? `Ao vivo · ${plural(offers.length,'oferta','ofertas')} · atualizando promoções em tempo real nas lojas…`
      : `Ao vivo · ${plural(offers.length,'oferta coletada','ofertas coletadas')}${storesInfo} · atualizado às ${hour}`;
  setStatus(busy?'loading':(sandbox?'live sandbox':'live'),[liveTag,
    data?.collectError&&'atualização em tempo real indisponível no momento (exibindo ofertas salvas)',
    sandbox&&`${sandbox} de homologação (sandbox), não reais`,
    data?.blocked&&`${plural(data.blocked,'reprovada','reprovadas')} pelo filtro antifraude não ${data.blocked===1?'exibida':'exibidas'}`,
    data?.rejected&&`${plural(data.rejected,'registro ignorado','registros ignorados')} por dados incompletos`,
    'confirme preços e condições na loja.'].filter(Boolean).join(' · '));
}
function apply(data,{quiet=false}={}){
  const first=!state.loaded;
  state.items=data.offers;state.mode=data.mode;state.snapshot=JSON.stringify(data.offers);state.loaded=true;
  if(data.amazon){state.amazon=data.amazon;syncAmazonStrip()}
  if(data.shopee){state.shopee=data.shopee;syncShopeeStrip()}
  if(data.collection)state.collection=data.collection;
  paintStatus(data);
  const stores=new Set(state.items.map(o=>o.store));
  if(state.amazon?.enabled)stores.add('Amazon');
  if(state.shopee?.enabled)stores.add('Shopee');
  renderStoreChips([...stores].sort());
  options('type',[...new Set(state.items.map(o=>o.type))].sort(),'Todos');
  categories();stats(first);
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
function syncRefreshBtn(){
  const b=$('refreshNow');if(!b)return;
  b.disabled=state.collecting;
  b.classList.toggle('spinning',state.collecting);
  const label=b.querySelector('span');
  if(label)label.textContent=state.collecting?'Buscando nas lojas…':'Atualizar agora';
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
function syncQuickSearches(){
  const box=$('quickSearches');if(!box)return;
  const qNorm=normalizeStoreSearchTerm($('q')?.value?.trim()||'');
  box.replaceChildren(...QUICK_SEARCH_PRESETS.map(preset=>{
    const b=el('button','quick-chip');b.type='button';
    const isStore=Boolean(preset.store);
    const pressed=isStore
      ? state.stores.has(preset.store)
      : (qNorm!==''&&qNorm===normalizeStoreSearchTerm(preset.term));
    b.setAttribute('aria-pressed',String(pressed));
    b.textContent=preset.label;
    b.addEventListener('click',()=>{
      if(isStore){
        state.stores.has(preset.store)?state.stores.delete(preset.store):state.stores.add(preset.store);
        renderStoreChips(state.availableStores);
        syncQuickSearches();
        update({transition:true});
        $('vitrine')?.scrollIntoView({behavior:calm()?'auto':'smooth'});
        return;
      }
      void triggerProductSearch(preset.term);
    });
    return b;
  }));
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
  if(!more&&$('vitrine')?.getBoundingClientRect().top>innerHeight*.7){
    $('vitrine').scrollIntoView({behavior:calm()?'auto':'smooth'});
  }
  if(state.searching&&normalizeStoreSearchTerm(state.searchTerm)===normTerm){
    return null;
  }
  const beforeCount=filterOffers(state.items,currentFilters()).length;
  state.searching=true;state.searchTerm=label;
  syncSearchButtons();syncQuickSearches();
  if(state.loaded)paintStatus({offers:state.items,mode:state.mode});
  try{
    const data=await requestCollect({
      force:true,
      termo:label,
      pagina:targetPage,
      limite:targetPage>1?80:null,
    });
    state.searchPages.set(normTerm,targetPage);
    state.searching=false;state.lastCollectAt=Date.now();
    syncSearchButtons();syncQuickSearches();
    applyRealtimeResult(data,{manual:true,silentToast:true});
    const matchedCount=filterOffers(state.items,currentFilters()).length;
    if(more){
      const addedMatches=matchedCount-beforeCount;
      if(addedMatches>0){
        if(state.limit<matchedCount){state.limit=matchedCount;render({transition:true})}
        toast(`+${plural(addedMatches,'nova oferta','novas ofertas')} de “${label}” encontrada(s) nas lojas!`,'sparkle');
      }else{
        toast(`Todas as lojas consultadas (página ${targetPage}) — nenhuma oferta nova aprovada para “${label}” agora`,'check');
      }
    }else if(matchedCount>0){
      toast(`${plural(matchedCount,'oferta encontrada','ofertas encontradas')} para “${label}”`,'sparkle');
    }else{
      toast(`Nenhuma promoção com desconto verificado encontrada nas lojas para “${label}” agora`,'alert');
    }
    return data;
  }catch{
    state.searching=false;syncSearchButtons();syncQuickSearches();
    if(state.loaded)paintStatus({offers:state.items,mode:state.mode});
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
    paintStatus(data);
    return;
  }
  if(changed||!state.items.length){
    if(added.length)state.fresh=new Set(added);
    apply(data,{quiet:true});
    if(manual&&!silentToast)toast(added.length?`${plural(added.length,'nova oferta encontrada','novas ofertas encontradas')} em tempo real!`:'Promoções atualizadas em tempo real','sparkle');
  }else{
    paintStatus(data);
    if(manual&&!silentToast)toast('Promoções já estão atualizadas','check');
  }
}
async function triggerRealtimeCollection({force=false,termo='',manual=false}={}){
  if(state.collecting)return null;
  state.collecting=true;syncRefreshBtn();
  if(state.loaded)paintStatus({offers:state.items,mode:state.mode});
  try{
    const data=await requestCollect({force,termo});
    state.collecting=false;state.lastCollectAt=Date.now();syncRefreshBtn();
    applyRealtimeResult(data,{manual});
    return data;
  }catch{
    state.collecting=false;syncRefreshBtn();
    if(state.loaded)paintStatus({offers:state.items,mode:state.mode});
    if(manual)toast('Não foi possível consultar as lojas agora','alert');
    return null;
  }
}
async function load(){
  $('cards').setAttribute('aria-busy','true');
  const cached=readCachedOffers();
  if(cached){
    apply(cached);
    setStatus('live','Ao vivo · exibindo ofertas salvas enquanto atualiza em segundo plano…');
  }else if(!state.loaded){
    $('cards').replaceChildren(...skeletons());
    $('categories').replaceChildren(...[90,120,120,120,120].map(w=>{const s=el('span','sk sk-chip');s.style.width=w+'px';return s}));
    setStatus('loading','Carregando ofertas em tempo real…');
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
    setStatus('loading','Acordando coleta ao vivo nas lojas…');
    const collected=await triggerRealtimeCollection({force:true});
    if(!state.loaded&&!collected){
      setStatus('error','Não foi possível carregar as ofertas.');
      $('cards').replaceChildren(errorState());$('cards').setAttribute('aria-busy','false');
      $('categories').replaceChildren();
      $('total').textContent='';
      for(const id of ['statTotal','statMax','statStores'])$(id).textContent='—';
    }
    return;
  }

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
    if(added.length){state.pending={data,added};const f=$('fresh');f.replaceChildren(icon('sparkle'),el('span','',`${plural(added.length,'nova oferta','novas ofertas')} · ver agora`));f.hidden=false}
    else apply(data,{quiet:true});
  }catch{}
}
$('fresh').addEventListener('click',()=>{
  if(!state.pending)return;
  const {data,added}=state.pending;state.pending=null;$('fresh').hidden=true;
  state.fresh=new Set(added);apply(data);
  $('vitrine').scrollIntoView({behavior:calm()?'auto':'smooth'});
  toast(plural(added.length,'oferta nova adicionada','ofertas novas adicionadas'),'sparkle');
});
function tick(fromRender=false){
  let expired=false;
  for(const c of document.querySelectorAll('[data-expires]')){
    const left=timeLeft(c.dataset.expires);
    if(!left){c.lastElementChild.textContent='Oferta encerrada';c.removeAttribute('data-expires');c.classList.add('ended');expired=true;continue}
    c.lastElementChild.textContent=left;
    c.classList.toggle('urgent',Date.parse(c.dataset.expires)-Date.now()<3600000);
  }
  if(expired&&!fromRender){categories();stats(false);render({transition:true})}
}

/* ── Eventos ─────────────────────────────────────────────────────────────── */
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
        badge:resolved.asin?`Produto ${resolved.asin} · SiteStripe pronto`:(resolved.resolvedFromShortLink?'Link a.co convertido · SiteStripe':'Link Amazon · SiteStripe pronto'),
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
  syncQuickSearches();syncSearchButtons();
  searchTimer=setTimeout(()=>update(),160);
});
$('q').addEventListener('keydown',e=>{if(e.key==='Escape'&&$('q').value){$('q').value='';if(!state.amazonTouched&&$('amazonQuery')){$('amazonQuery').value='';hideAmazonPreview()}if(!state.shopeeTouched&&$('shopeeQuery')){$('shopeeQuery').value='';hideShopeePreview()}update()}});
$('amazonQuery')?.addEventListener('input',()=>{state.amazonTouched=Boolean($('amazonQuery').value.trim());refreshAmazonPreviewFromInput()});
$('amazonQuery')?.addEventListener('paste',()=>setTimeout(()=>refreshAmazonPreviewFromInput({immediate:true}),10));
$('amazonConvert')?.addEventListener('click',async()=>{
  const raw=$('amazonQuery')?.value?.trim()||'';
  const resolved=await resolveAmazonInput(raw);
  if(resolved?.url){
    showAmazonPreview({
      badge:resolved.asin?`Produto ${resolved.asin} · SiteStripe pronto`:(!raw?'Ofertas do Dia · SiteStripe pronto':'Link SiteStripe pronto'),
      note:'Tudo certo! Abra o link abaixo para comprar apoiando o Achô (ou copie e compartilhe).',
      url:resolved.url,
      label:resolved.label,
    });
    toast('Link SiteStripe de apoio gerado!','sparkle');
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
      badge:resolved.asin?`Produto ${resolved.asin} · SiteStripe pronto`:'Link SiteStripe pronto',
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
  try{await navigator.clipboard.writeText(resolved.url);toast('Link Amazon SiteStripe copiado!','copy')}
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
        badge:resolved.itemId?`Produto ${resolved.itemId} · SiteStripe pronto`:(resolved.resolvedFromShortLink?'Link curto convertido · SiteStripe':'Link Shopee · SiteStripe pronto'),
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
      badge:resolved.itemId?`Produto ${resolved.itemId} · SiteStripe pronto`:(!raw?'Ofertas Relâmpago · SiteStripe pronto':'Link Shopee pronto'),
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
      badge:resolved.itemId?`Produto ${resolved.itemId} · SiteStripe pronto`:'Link Shopee pronto',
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
  try{await navigator.clipboard.writeText(resolved.url);toast('Link Shopee SiteStripe copiado!','copy')}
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
$('refreshNow')?.addEventListener('click',()=>triggerRealtimeCollection({force:true,manual:true}));
$('campaign1212')?.addEventListener('click',()=>{setCampaign1212(!state.campaign1212);update({transition:true})});
$('hot').addEventListener('click',()=>{setHot(!state.hot);update({transition:true})});
$('onlyWithCoupon')?.addEventListener('click',()=>{setOnlyWithCoupon(!state.onlyWithCoupon);update({transition:true})});
$('onlyFreeShipping')?.addEventListener('click',()=>{setOnlyFreeShipping(!state.onlyFreeShipping);update({transition:true})});
$('heroHot').addEventListener('click',()=>{setHot(true);update({transition:false});$('vitrine').scrollIntoView({behavior:calm()?'auto':'smooth'})});
$('saved').addEventListener('click',()=>{setSavedOnly(!state.savedOnly);update({transition:true});if($('vitrine').getBoundingClientRect().top>innerHeight*.6)$('vitrine').scrollIntoView({behavior:calm()?'auto':'smooth'})});
$('more').addEventListener('click',()=>{state.limit+=pageStep();render()});
$('pageSize')?.addEventListener('change',e=>{
  const next=PAGE_SIZE_VALUES.has(e.target.value)?e.target.value:String(DEFAULT_PAGE_SIZE);
  state.pageSize=next;
  state.limit=pageStep(next);
  try{localStorage.setItem(PAGE_SIZE_KEY,next)}catch{}
  render({transition:true});
});
$('filtersToggle').addEventListener('click',()=>{const open=$('filters').classList.toggle('open');$('filtersToggle').setAttribute('aria-expanded',String(open))});
$('backTop').addEventListener('click',()=>scrollTo({top:0,behavior:calm()?'auto':'smooth'}));
document.addEventListener('keydown',e=>{
  if(e.key!=='/'||e.ctrlKey||e.metaKey||e.altKey||dialog.open)return;
  if(e.target.closest('input,select,textarea,[contenteditable]'))return;
  e.preventDefault();$('q').focus();
});
let ticking=false;
addEventListener('scroll',()=>{
  if(ticking)return;ticking=true;
  requestAnimationFrame(()=>{ticking=false;$('siteHeader').classList.toggle('scrolled',scrollY>8);$('backTop').classList.toggle('show',scrollY>900)});
},{passive:true});
document.addEventListener('visibilitychange',()=>{if(!document.hidden)poll()});
setInterval(poll,POLL_MS);
setInterval(()=>tick(),30000);

if($('pageSize'))$('pageSize').value=state.pageSize;
syncAmazonStrip();syncShopeeStrip();syncQuickSearches();syncSearchButtons();persist();paintRange();
options('risk',risks,'Todos');renderStoreChips(['Amazon','Shopee']);options('type',[],'Todos');
load();
