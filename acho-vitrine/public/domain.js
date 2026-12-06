export const DEFAULT_AMAZON_TAG='achoupromo0f-20';
export const shareableStores=['Amazon','Samsung','Motorola','Acer','Electrolux','Polishop','Oster','Philco','KaBuM!','Americanas','Mercado Livre','Shopee','AliExpress','Magalu','Casas Bahia','Netshoes'];
export const shops=['Amazon','Shopee','Mercado Livre','Magalu'];
export const categories=['Eletrônicos','Informática','Casa','Games','Moda','Beleza'];
export const risks=['BAIXO','MODERADO','ALTO','INDETERMINADO'];
export const money=v=>new Intl.NumberFormat('pt-BR',{style:'currency',currency:'BRL'}).format(v);
export function discount(o){return o.originalPrice>o.price?Math.round((1-o.price/o.originalPrice)*100):0}
export function safeLink(s){try{const u=new URL(s);return u.protocol==='https:'&&!u.username&&!u.password?u.href:null}catch{return null}}
export function validOffer(o){return o&&typeof o.id==='string'&&typeof o.title==='string'&&typeof o.store==='string'&&typeof o.category==='string'&&typeof o.type==='string'&&Number.isFinite(o.price)&&o.price>0&&Number.isFinite(o.originalPrice)&&o.originalPrice>=o.price&&risks.includes(o.risk)&&typeof o.riskReason==='string'&&Number.isFinite(o.heat)&&typeof o.updatedAt==='string'&&Number.isFinite(Date.parse(o.updatedAt))&&(o.expiresAt==null||Number.isFinite(Date.parse(o.expiresAt)))}
export function filterOffers(items,f={},now=Date.now()){const norm=s=>String(s).normalize('NFD').replace(/\p{Diacritic}/gu,'').toLowerCase();let result=items.filter(o=>validOffer(o)&&(!o.expiresAt||Date.parse(o.expiresAt)>now)&&(!f.q||norm(o.title+' '+o.store+' '+o.category).includes(norm(f.q)))&&(!f.store||o.store===f.store)&&(!f.category||o.category===f.category)&&(!f.type||o.type===f.type)&&(!f.risk||o.risk===f.risk)&&discount(o)>=(Number(f.minDiscount)||0)&&(!f.hot||o.heat>=80)&&(!f.saved||f.saved.includes(o.id)));return result.sort((a,b)=>f.sort==='price'?a.price-b.price:f.sort==='discount'?discount(b)-discount(a):f.sort==='recent'?Date.parse(b.updatedAt)-Date.parse(a.updatedAt):b.heat-a.heat)}

export function safeImage(s){return typeof s==='string'&&/^\/images\/[a-z0-9-]+\.webp$/.test(s)?s:safeLink(s)}

/* ── Mensagens atrativas e tempos ──────────────────────────────────────────
   Tudo aqui é derivado apenas dos dados recebidos (preço, desconto, tipo,
   calor, risco). Nenhuma frase promete algo que a API não informou. */
export function savings(o){const v=o.originalPrice-o.price;return v>0?Math.round(v*100)/100:0}
const plain=s=>String(s).normalize('NFD').replace(/\p{Diacritic}/gu,'').toLowerCase().trim();
const seedOf=s=>{let h=7;for(const c of String(s))h=(Math.imul(h,31)+c.codePointAt(0))>>>0;return h};
const choose=(list,seed)=>list[seed%list.length];
const hooks={eletronicos:'Tecnologia com preço de achado',informatica:'Upgrade no setup sem pesar no bolso',casa:'Pra deixar a casa do seu jeito',games:'Mais jogo, menos gasto',moda:'Estilo novo com preço camarada',beleza:'Autocuidado que cabe no bolso'};
const cautions={MODERADO:'Vale conferir as avaliações do vendedor antes de fechar.',ALTO:'Atenção: indicadores negativos. Confira a reputação do vendedor antes de comprar.',INDETERMINADO:'Sem dados suficientes de reputação. Confirme as condições na loja.'};

const compact=n=>new Intl.NumberFormat('pt-BR',{notation:'compact',maximumFractionDigits:1}).format(n);

/* Campos extras opcionais usados quando a API os fornece (ver src/adapter.mjs):
   lowestPrice90d, realDiscount, discountVerified, couponCode, stock, freeShipping,
   officialStore, rating, reviews, sold, pixPrice, installment, international, importTax. */
export function pitch(o){
  const d=discount(o),save=savings(o),seed=seedOf(o.id),type=plain(o.type);
  let headline;
  if(o.lowestPrice90d>0&&o.price<=o.lowestPrice90d)headline='Menor preço dos últimos 90 dias!';
  else if(o.discountVerified&&o.realDiscount>=10)headline=`Desconto real de ${Math.round(o.realDiscount)}%, confirmado pelo histórico`;
  else if(d>=50)headline=choose([`Despencou ${d}%!`,`Pela metade ou menos: −${d}%`,`Preço lá embaixo: −${d}%`],seed);
  else if(d>=30)headline=choose([`Baixou ${d}%, vale a olhada`,`${d}% mais barato agora`,`Desconto de respeito: −${d}%`],seed);
  else if(d>=10)headline=choose([`Economia de ${d}% no preço`,`Preço ${d}% abaixo do original`,`Caiu ${d}%: bom momento`],seed);
  else if(d>0)headline=choose([`Um respiro no preço: −${d}%`,`Pequeno desconto, bom achado`],seed);
  else headline=choose(['Preço escolhido a dedo pela curadoria','Bom preço pra ficar de olho'],seed);
  let kicker=null;
  if(o.couponCode)kicker={icon:'ticket',text:`Use o cupom ${o.couponCode}`};
  else if(type.includes('relampago'))kicker={icon:'bolt',text:'Relâmpago: pode acabar logo'};
  else if(type.includes('cupom'))kicker={icon:'ticket',text:'Ative o cupom na loja para garantir esse preço'};
  else if(o.stock>0&&o.stock<=5)kicker={icon:'box',text:`Últimas ${o.stock} unidade${o.stock>1?'s':''}`};
  else if(o.heat>=90)kicker={icon:'flame',text:'Uma das mais quentes do dia'};
  else if(o.heat>=80)kicker={icon:'flame',text:'Em alta na curadoria'};
  const perks=[];
  if(o.international&&o.importTax>0)perks.push({icon:'globe',text:`+ ${money(o.importTax)} de imposto`,tone:'warn'});
  if(o.freeShipping)perks.push({icon:'truck',text:'Frete grátis'});
  if(o.officialStore)perks.push({icon:'seal',text:'Loja oficial'});
  if(o.rating>0)perks.push({icon:'star',text:o.rating.toFixed(1).replace('.',',')+(o.reviews?` (${compact(o.reviews)})`:'')});
  if(o.sold>=100)perks.push({icon:'bag',text:`+${compact(o.sold)} vendidos`});
  const priceNote=o.pixPrice>0&&o.pixPrice<o.price?`ou ${money(o.pixPrice)} no Pix`:(o.installment||'');
  return {headline,tagline:hooks[plain(o.category)]||'Achado selecionado pra você',savings:save>0?`Economize ${money(save)}`:'',kicker,perks,priceNote,caution:cautions[o.risk]||''};
}

export function isShareableStore(store){const s=String(store||'').trim().toLowerCase();return shareableStores.some(v=>v.toLowerCase()===s)}

function sanitizeAmazonTag(tag=DEFAULT_AMAZON_TAG){
  const t=String(tag||'').trim();
  return /^[a-zA-Z0-9_-]{3,40}$/.test(t)?t:DEFAULT_AMAZON_TAG;
}

export function extractAmazonAsin(input){
  const raw=String(input||'').trim();
  if(!raw)return null;
  if(/^[A-Za-z0-9]{10}$/.test(raw)&&/\d/.test(raw))return raw.toUpperCase();
  const m=raw.match(/(?:\/dp\/|\/gp\/product\/|\/gp\/aw\/d\/|\/product\/)([A-Za-z0-9]{10})/i);
  return m?m[1].toUpperCase():null;
}

export function isAmazonMobileShortLink(input){
  const raw=String(input||'').trim();
  if(!/^https?:\/\//i.test(raw))return false;
  const safe=safeLink(raw);
  if(!safe)return false;
  try{const host=new URL(safe).hostname.toLowerCase();return host==='a.co'}catch{return false}
}

export function classifyAmazonInput(input=''){
  const raw=String(input||'').trim();
  if(!raw)return {kind:'empty',asin:null};
  if(isAmazonMobileShortLink(raw))return {kind:'shortlink',asin:null};
  const asin=extractAmazonAsin(raw);
  if(asin)return {kind:'product',asin};
  if(/^https?:\/\//i.test(raw)){
    const safe=safeLink(raw);
    if(safe){
      const host=new URL(safe).hostname.toLowerCase();
      if(host==='amzn.to')return {kind:'shortlink',asin:null};
      if(host==='amazon.com.br'||host==='www.amazon.com.br')return {kind:'amazon_url',asin:null};
    }
    return {kind:'external_url',asin:null};
  }
  return {kind:'search',asin:null};
}

function siteStripeQuery(tag=DEFAULT_AMAZON_TAG){
  return `tag=${encodeURIComponent(sanitizeAmazonTag(tag))}&linkCode=ll1&language=pt_BR`;
}

export function buildAmazonSiteStripeUrl(input='',tag=DEFAULT_AMAZON_TAG){
  const safeTag=sanitizeAmazonTag(tag);
  const qs=siteStripeQuery(safeTag);
  const raw=String(input||'').trim();
  if(!raw)return `https://www.amazon.com.br/gp/goldbox?${qs}`;
  if(/^https?:\/\//i.test(raw)){
    const safe=safeLink(raw);
    if(safe){
      const u=new URL(safe);
      const host=u.hostname.toLowerCase();
      if(host==='amzn.to')return u.href;
      if(host==='amazon.com.br'||host==='www.amazon.com.br'){
        const asin=extractAmazonAsin(u.pathname);
        if(asin)return `https://www.amazon.com.br/dp/${asin}?${qs}`;
        u.searchParams.set('tag',safeTag);
        u.searchParams.set('linkCode','ll1');
        u.searchParams.set('language','pt_BR');
        return u.href;
      }
      if(host==='a.co')return u.href;
    }
  }
  const asin=extractAmazonAsin(raw);
  if(asin)return `https://www.amazon.com.br/dp/${asin}?${qs}`;
  return `https://www.amazon.com.br/s?k=${encodeURIComponent(raw)}&${qs}`;
}

export function amazonSiteStripeShortcuts(tag=DEFAULT_AMAZON_TAG){
  const t=sanitizeAmazonTag(tag);
  const qs=siteStripeQuery(t);
  return [
    {label:'Ofertas do Dia',url:`https://www.amazon.com.br/gp/goldbox?${qs}`},
    {label:'Mais Vendidos',url:`https://www.amazon.com.br/gp/bestsellers?${qs}`},
    {label:'Celulares',url:buildAmazonSiteStripeUrl('smartphone',t)},
    {label:'Informática',url:buildAmazonSiteStripeUrl('notebook ssd monitor',t)},
    {label:'Casa & Cozinha',url:buildAmazonSiteStripeUrl('air fryer cafeteira',t)},
    {label:'Games',url:buildAmazonSiteStripeUrl('playstation nintendo xbox',t)},
  ];
}

export function buildOfferShareData(offer,origin='https://acho-ofertas.vercel.app',amazonTag=DEFAULT_AMAZON_TAG){
  const cleanOrigin=String(origin||'https://acho-ofertas.vercel.app').replace(/\/+$/,'');
  const url=`${cleanOrigin}/?oferta=${encodeURIComponent(offer.id)}`;
  const d=discount(offer);
  const offLabel=d>0?` (−${d}%)`:'';
  const text=`Achô! ${offer.title} na ${offer.store} por ${money(offer.price)}${offLabel}`;
  const isAmz=String(offer.store||'').trim().toLowerCase()==='amazon'&&offer.url;
  const directAffiliateUrl=isAmz?buildAmazonSiteStripeUrl(offer.url,amazonTag):safeLink(offer.url);
  return {title:`${offer.title} · Achô`,text,url,directAffiliateUrl,whatsappUrl:`https://wa.me/?text=${encodeURIComponent(`${text}\n${url}`)}`};
}

export function buildAmazonSearchShareData(query='',tag=DEFAULT_AMAZON_TAG){
  const url=buildAmazonSiteStripeUrl(query,tag);
  const q=String(query||'').trim();
  const title=q?`Busca Amazon: ${q} · Achô`:'Ofertas do Dia na Amazon · Achô';
  const text=q?`Achô na Amazon: confira "${q}" com nosso link de associado`:'Achô na Amazon: confira as Ofertas do Dia na Amazon Brasil';
  return {title,text,url,whatsappUrl:`https://wa.me/?text=${encodeURIComponent(`${text}\n${url}`)}`};
}

export function buildAmazonSupportShareData(url,label=''){
  const clean=String(label||'').trim();
  const title='Link Amazon · Achô';
  const text=clean?`Confira "${clean}" na Amazon Brasil pelo link do Achô`:'Compre na Amazon Brasil apoiando o Achô (mesmo preço pra você!)';
  return {title,text,url,whatsappUrl:`https://wa.me/?text=${encodeURIComponent(`${text}\n${url}`)}`};
}

export function timeLeft(expiresAt,now=Date.now()){
  if(expiresAt==null)return '';
  const ms=Date.parse(expiresAt)-now;if(!Number.isFinite(ms)||ms<=0)return '';
  const m=Math.floor(ms/60000);if(m<1)return 'Termina em instantes';if(m<60)return `Termina em ${m} min`;
  const h=Math.floor(m/60);if(h<24)return `Termina em ${h}h`+(m%60?` ${String(m%60).padStart(2,'0')}min`:'');
  const d=Math.floor(h/24);return `Termina em ${d} dia${d>1?'s':''}`;
}

export function timeAgo(iso,now=Date.now()){
  const ms=now-Date.parse(iso);if(!Number.isFinite(ms))return '';
  const m=Math.floor(ms/60000);if(m<1)return 'agora mesmo';if(m<60)return `há ${m} min`;
  const h=Math.floor(m/60);if(h<24)return `há ${h}h`;
  const d=Math.floor(h/24);return `há ${d} dia${d>1?'s':''}`;
}
