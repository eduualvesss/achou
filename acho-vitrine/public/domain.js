export const shareableStores=['Amazon','Samsung','Motorola','Acer','Electrolux','Polishop','Oster','Philco','KaBuM!','Americanas','Mercado Livre','Shopee','AliExpress','Magalu','Casas Bahia','Netshoes','Lomadee','PromoFarma','Friopeças','Soulier','Malwee','Renner','Riachuelo','Nike','Centauro','Carrefour','Growth Suplementos','Drogasil','O Boticário','Natura'];
export const shops=['Amazon','Shopee','Mercado Livre','Magalu'];
export const categories=['Tecnologia','Informática','Computadores','Celulares e smartphones','Games','Eletrodomésticos','Casa e decoração','Áudio e vídeo','Moda','Beleza','Esporte e lazer','Ferramentas','Outros'];
export const risks=['BAIXO','MODERADO','ALTO','INDETERMINADO'];
export const money=v=>new Intl.NumberFormat('pt-BR',{style:'currency',currency:'BRL'}).format(v);
export function discount(o){return o.originalPrice>o.price?Math.round((1-o.price/o.originalPrice)*100):0}
export function safeLink(s){try{const u=new URL(s);return u.protocol==='https:'&&!u.username&&!u.password?u.href:null}catch{return null}}
export function validOffer(o){return o&&typeof o.id==='string'&&typeof o.title==='string'&&typeof o.store==='string'&&typeof o.category==='string'&&typeof o.type==='string'&&Number.isFinite(o.price)&&o.price>0&&Number.isFinite(o.originalPrice)&&o.originalPrice>=o.price&&risks.includes(o.risk)&&typeof o.riskReason==='string'&&Number.isFinite(o.heat)&&typeof o.updatedAt==='string'&&Number.isFinite(Date.parse(o.updatedAt))&&(o.expiresAt==null||Number.isFinite(Date.parse(o.expiresAt)))}
const norm=s=>String(s??'').normalize('NFD').replace(/\p{Diacritic}/gu,'').toLowerCase().trim();
const hasCoupon=o=>Boolean(o.couponCode)||(Number.isFinite(o.couponValue)&&o.couponValue>0);
const SEARCH_STOPWORDS=new Set(['de','da','do','das','dos','para','pra','com','sem','e','a','o','em','no','na']);

function stemSearchToken(token){
  let candidate=token;
  if(token.endsWith('oes')||token.endsWith('aes'))candidate=token.slice(0,-3);
  else if(token.length>=4&&token.endsWith('s'))candidate=token.slice(0,-1);
  return candidate.length>=3?candidate:token;
}

export function searchTokens(q){
  const s=norm(q);
  if(!s)return [];
  const out=[];
  for(const raw of s.split(/\s+/)){
    const token=raw.replace(/[^a-z0-9]/g,'');
    if(token.length<2||SEARCH_STOPWORDS.has(token))continue;
    out.push(stemSearchToken(token));
    if(out.length>=6)break;
  }
  return out;
}

export function normalizeStoreSearchTerm(raw){
  let s=norm(raw).replace(/\s+/g,' ');
  if(!s)return '';
  s=s
    .replace(/\bair\s*f[ry]e[iy]?r?s?\b/g,'air fryer')
    .replace(/\bairfryers?\b/g,'air fryer')
    .replace(/\bmouse\s*pads?\b/g,'mousepad')
    .replace(/\btvs\b/g,'smart tv');
  return s.trim();
}

function matchSearchToken(haystack,token){
  if(!token)return true;
  if(token==='tv'||token==='tvs')return /\btv\b/.test(haystack)||haystack.includes('televisor')||haystack.includes('televisao')||haystack.includes('qled')||haystack.includes('oled');
  if(token==='mousepad'||token==='mousepads')return haystack.includes('mousepad')||haystack.includes('mouse pad');
  if(token==='airfryer'||token==='airfryers'||token==='airfyer'||token==='airfyers')return haystack.includes('air fryer')||haystack.includes('airfryer')||haystack.includes('fritadeira');
  if(haystack.includes(token))return true;
  if(token.length>=4&&token.endsWith('s'))return haystack.includes(token.slice(0,-1));
  return false;
}

export function matchesSearchQuery(o,rawQuery){
  const qNorm=norm(rawQuery).replace(/\s+/g,' ');
  if(!qNorm)return true;
  const haystack=norm(`${o.title} ${o.store} ${o.category} ${o.couponCode||''}`);
  if(haystack.includes(qNorm))return true;
  const canonical=normalizeStoreSearchTerm(qNorm);
  if(canonical&&canonical!==qNorm&&haystack.includes(canonical))return true;
  if(canonical==='air fryer'){
    if(haystack.includes('air fryer')||haystack.includes('airfryer')||haystack.includes('fritadeira'))return true;
  }
  if(canonical==='mousepad'){
    if(haystack.includes('mousepad')||haystack.includes('mouse pad'))return true;
  }
  const tokens=searchTokens(canonical);
  if(!tokens.length)return true;
  if(tokens.length>1&&canonical==='smart tv'){
    return (/\bsmart\b/.test(haystack)&&/\btv\b/.test(haystack))||haystack.includes('smart tv')||haystack.includes('televisor');
  }
  return tokens.some(t=>matchSearchToken(haystack,t));
}

export function searchRelevance(o,rawQuery){
  const qNorm=norm(rawQuery).replace(/\s+/g,' ');
  if(!qNorm)return 0;
  const titleNorm=norm(o.title);
  const metaNorm=norm(`${o.store} ${o.category} ${o.couponCode||''}`);
  const canonical=normalizeStoreSearchTerm(qNorm);
  const tokens=searchTokens(canonical);
  let score=0;
  if(canonical&&titleNorm.includes(canonical))score+=6;
  let matched=0;
  for(const t of tokens){
    const wordRx=new RegExp(`\\b${t}\\b`);
    if(wordRx.test(titleNorm)){score+=3;matched++;}
    else if(matchSearchToken(titleNorm,t)){score+=2;matched++;}
    else if(matchSearchToken(metaNorm,t)){score+=1;matched++;}
  }
  if(tokens.length>0&&matched===tokens.length)score+=5;
  if(score===0&&matchesSearchQuery(o,rawQuery))score=1;
  return score;
}

export function filterOffers(items,f={},now=Date.now()){
  const storeSet=Array.isArray(f.stores)&&f.stores.length?new Set(f.stores.map(norm)):null;
  const catSet=Array.isArray(f.categories)&&f.categories.length?new Set(f.categories.map(norm)):null;
  const minPrice=f.minPrice!==undefined&&f.minPrice!==null&&f.minPrice!==''?Number(f.minPrice):NaN;
  const maxPrice=f.maxPrice!==undefined&&f.maxPrice!==null&&f.maxPrice!==''?Number(f.maxPrice):NaN;
  const minScore=f.minScore!==undefined&&f.minScore!==null&&f.minScore!==''?Number(f.minScore):NaN;
  const result=items.filter(o=>{
    if(!validOffer(o))return false;
    if(f.onlyNotExpired!==false&&o.expiresAt&&Date.parse(o.expiresAt)<=now)return false;
    if(f.onlyInStock&&o.inStock===false)return false;
    if(f.q&&!matchesSearchQuery(o,f.q))return false;
    if(f.store&&norm(o.store)!==norm(f.store))return false;
    if(storeSet&&!storeSet.has(norm(o.store)))return false;
    if(f.category&&norm(o.category)!==norm(f.category)&&norm(o.categorySlug)!==norm(f.category))return false;
    if(catSet&&!catSet.has(norm(o.category))&&!catSet.has(norm(o.categorySlug)))return false;
    if(f.type&&o.type!==f.type)return false;
    if(f.risk&&o.risk!==f.risk)return false;
    if(Number.isFinite(minPrice)&&o.price<minPrice)return false;
    if(Number.isFinite(maxPrice)&&o.price>maxPrice)return false;
    if(Number.isFinite(minScore)&&o.heat<minScore)return false;
    if(discount(o)<(Number(f.minDiscount)||0))return false;
    if(f.hot&&o.heat<80)return false;
    if(f.onlyFreeShipping&&!o.freeShipping)return false;
    if(f.onlyWithCoupon&&!hasCoupon(o))return false;
    if(f.campaign&&o.campaignBadge!==f.campaign)return false;
    if(f.saved&&!f.saved.includes(o.id))return false;
    return true;
  });
  const sort=f.sort||'recent';
  return result.sort((a,b)=>{
    if(f.q&&(!f.sort||f.sort==='recent'||f.sort==='relevance'))return (searchRelevance(b,f.q)-searchRelevance(a,f.q))||(b.heat-a.heat)||(Date.parse(b.updatedAt)-Date.parse(a.updatedAt));
    if(sort==='price'||sort==='price_asc')return (a.price-b.price)||(b.heat-a.heat);
    if(sort==='price_desc')return (b.price-a.price)||(b.heat-a.heat);
    if(sort==='discount')return (discount(b)-discount(a))||(b.heat-a.heat);
    if(sort==='score'||sort==='heat'||sort==='destaque')return (b.heat-a.heat)||(Date.parse(b.updatedAt)-Date.parse(a.updatedAt));
    return (Date.parse(b.updatedAt)-Date.parse(a.updatedAt))||(b.heat-a.heat);
  });
}

export function safeImage(s){
  if(typeof s!=='string')return null;
  if(/^\/images\/[a-z0-9-]+\.webp$/.test(s))return s;
  if(/^\/api\/img-proxy\?url=[^#\s]+$/.test(s))return s;
  return safeLink(s);
}

/* ── Mensagens atrativas e tempos ──────────────────────────────────────────
   Tudo aqui é derivado apenas dos dados recebidos (preço, desconto, tipo,
   calor, risco). Nenhuma frase promete algo que a API não informou. */
export function savings(o){const v=o.originalPrice-o.price;return v>0?Math.round(v*100)/100:0}
const plain=s=>String(s).normalize('NFD').replace(/\p{Diacritic}/gu,'').toLowerCase().trim();
const seedOf=s=>{let h=7;for(const c of String(s))h=(Math.imul(h,31)+c.codePointAt(0))>>>0;return h};
const choose=(list,seed)=>list[seed%list.length];
const hooks={tecnologia:'Tecnologia com preço de achado',informatica:'Upgrade no setup sem pesar no bolso',computadores:'Desempenho de verdade com preço de oportunidade','celulares-e-smartphones':'Seu próximo smartphone com desconto real',games:'Mais jogo, menos gasto',eletrodomesticos:'Facilidade pra rotina com economia real','casa-e-decoracao':'Pra deixar a casa do seu jeito','audio-e-video':'Som e imagem com preço de achado',moda:'Estilo novo com preço camarada',beleza:'Autocuidado que cabe no bolso','esporte-e-lazer':'Movimento e lazer pagando menos',ferramentas:'Ferramenta certa pelo menor preço',outros:'Achado selecionado pra você'};
const cautions={MODERADO:'Vale conferir as avaliações do vendedor antes de fechar.',ALTO:'Atenção: indicadores negativos. Confira a reputação do vendedor antes de comprar.',INDETERMINADO:'Sem dados suficientes de reputação. Confirme as condições na loja.'};

const compact=n=>new Intl.NumberFormat('pt-BR',{notation:'compact',maximumFractionDigits:1}).format(n);

export function isRareLowestPrice(o){
  return Boolean(o&&o.discountVerified&&o.lowestPrice90d>0&&o.price<=o.lowestPrice90d&&o.medianPrice30d>0&&o.price<=o.medianPrice30d*0.9);
}

/* Campos extras opcionais usados quando a API os fornece (ver src/adapter.mjs):
   lowestPrice90d, realDiscount, discountVerified, couponCode, stock, freeShipping,
   officialStore, rating, reviews, sold, pixPrice, installment, international, importTax. */
export function pitch(o){
  const d=discount(o),save=savings(o),seed=seedOf(o.id),type=plain(o.type);
  let headline;
  if(isRareLowestPrice(o))headline='Menor preço dos últimos 90 dias!';
  else if(o.discountVerified&&o.realDiscount>=10)headline=`Desconto real de ${Math.round(o.realDiscount)}%, confirmado pelo histórico`;
  else if(d>=50)headline=choose([`Despencou ${d}%!`,`Pela metade ou menos: −${d}%`,`Preço lá embaixo: −${d}%`],seed);
  else if(d>=30)headline=choose([`Baixou ${d}%, vale a olhada`,`${d}% mais barato agora`,`Desconto de respeito: −${d}%`],seed);
  else if(d>=10)headline=choose([`Economia de ${d}% no preço`,`Preço ${d}% abaixo do original`,`Caiu ${d}%: bom momento`],seed);
  else if(d>0)headline=choose([`Um respiro no preço: −${d}%`,`Pequeno desconto, bom achado`],seed);
  else headline=choose(['Preço escolhido a dedo pela curadoria','Bom preço pra ficar de olho'],seed);
  let kicker=null;
  if(o.couponCode)kicker={icon:'ticket',text:`Use o cupom ${o.couponCode}`};
  else if(o.couponValue>0)kicker={icon:'ticket',text:'Cupom disponível na página da oferta'};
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
  const hookKey=o.categorySlug||plain(o.category);
  return {headline,tagline:hooks[hookKey]||hooks[plain(o.category)]||'Achado selecionado pra você',savings:save>0?`Economize ${money(save)}`:'',kicker,perks,priceNote,caution:cautions[o.risk]||''};
}

export function isShareableStore(store){const s=String(store||'').trim().toLowerCase();return shareableStores.some(v=>v.toLowerCase()===s)}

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

export function buildOfferShareData(offer,origin='https://acho-ofertas.vercel.app'){
  const cleanOrigin=String(origin||'https://acho-ofertas.vercel.app').replace(/\/+$/,'');
  const url=`${cleanOrigin}/?oferta=${encodeURIComponent(offer.id)}`;
  const d=discount(offer);
  const offLabel=d>0?` (−${d}%)`:'';
  const text=`Achô! ${offer.title} na ${offer.store} por ${money(offer.price)}${offLabel}`;
  const directAffiliateUrl=safeLink(offer.url);
  return {title:`${offer.title} · Achô`,text,url,directAffiliateUrl,whatsappUrl:`https://wa.me/?text=${encodeURIComponent(`${text}\n${url}`)}`};
}

export function buildAmazonSupportShareData(url,label=''){
  const clean=String(label||'').trim();
  const title='Link Amazon · Achô';
  const text=clean?`Confira "${clean}" na Amazon Brasil pelo link do Achô`:'Compre na Amazon Brasil apoiando o Achô (mesmo preço pra você!)';
  return {title,text,url,whatsappUrl:`https://wa.me/?text=${encodeURIComponent(`${text}\n${url}`)}`};
}

export function extractShopeeIds(input){
  const raw=String(input||'').trim();
  if(!raw)return {shopId:null,itemId:null};
  const m1=raw.match(/\/(?:product|opaanlp)\/(\d+)\/(\d+)/i);
  if(m1)return {shopId:m1[1],itemId:m1[2]};
  const m2=raw.match(/-i\.(\d+)\.(\d+)/i);
  if(m2)return {shopId:m2[1],itemId:m2[2]};
  return {shopId:null,itemId:null};
}

export function isShopeeShortLink(input){
  const raw=String(input||'').trim();
  if(!/^https?:\/\//i.test(raw))return false;
  const safe=safeLink(raw);
  if(!safe)return false;
  try{
    const u=new URL(safe);
    const host=u.hostname.toLowerCase();
    if(host==='shope.ee'||host==='shp.ee')return true;
    return host==='s.shopee.com.br'&&u.pathname!=='/an_redir'&&u.pathname!=='/an_redir/';
  }catch{return false}
}

export function classifyShopeeInput(input=''){
  const raw=String(input||'').trim();
  if(!raw)return {kind:'empty',shopId:null,itemId:null};
  if(isShopeeShortLink(raw))return {kind:'shortlink',shopId:null,itemId:null};
  if(/^https?:\/\//i.test(raw)){
    const safe=safeLink(raw);
    if(safe){
      const u=new URL(safe);
      const host=u.hostname.toLowerCase();
      if(host==='s.shopee.com.br'&&(u.pathname==='/an_redir'||u.pathname==='/an_redir/')){
        const origin=u.searchParams.get('origin_link')||'';
        const {shopId,itemId}=extractShopeeIds(origin);
        return {kind:itemId?'product':'shopee_url',shopId,itemId};
      }
      if(host==='shopee.com.br'||host==='www.shopee.com.br'){
        const {shopId,itemId}=extractShopeeIds(safe);
        return {kind:itemId?'product':'shopee_url',shopId,itemId};
      }
    }
    return {kind:'external_url',shopId:null,itemId:null};
  }
  const {shopId,itemId}=extractShopeeIds(raw);
  if(itemId)return {kind:'product',shopId,itemId};
  return {kind:'search',shopId:null,itemId:null};
}

export function buildShopeeSupportShareData(url,label=''){
  const clean=String(label||'').trim();
  const title='Link Shopee · Achô';
  const text=clean?`Confira "${clean}" na Shopee Brasil pelo link do Achô`:'Compre na Shopee Brasil apoiando o Achô (mesmo preço pra você!)';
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
