import test from 'node:test';
import assert from 'node:assert/strict';
import {demo} from '../src/demo.mjs';
import * as domain from '../public/domain.js';
import {
  discount,
  validOffer,
  filterOffers,
  safeLink,
  safeImage,
  isShareableStore,
  extractAmazonAsin,
  isAmazonMobileShortLink,
  classifyAmazonInput,
  normalizeStoreSearchTerm,
  buildOfferShareData,
  buildAmazonSupportShareData,
  extractShopeeIds,
  isShopeeShortLink,
  classifyShopeeInput,
  buildShopeeSupportShareData,
  isRareLowestPrice,
} from '../public/domain.js';
import {
  buildAmazonSiteStripeUrl,
  amazonSiteStripeShortcuts,
  buildAmazonSearchShareData,
} from '../src/amazon.mjs';
import {access} from 'node:fs/promises';

test('dados válidos', () => assert.ok(demo.every(validOffer)));
test('desconto', () => assert.equal(discount({price: 50, originalPrice: 100}), 50));
test('busca sem acento', () => assert.equal(filterOffers(demo, {q: 'informatica'}).length, 2));
test('filtros combinados', () => assert.equal(filterOffers(demo, {store: 'Shopee', risk: 'MODERADO'}).length, 1));
test('expiração', () => assert.equal(filterOffers([{...demo[0], expiresAt: '2000-01-01'}]).length, 0));
test('ordenação', () => {
  const r = filterOffers(demo, {sort: 'price_asc'});
  assert.ok(r.every((o, i) => !i || o.price >= r[i - 1].price));
  const desc = filterOffers(demo, {sort: 'price_desc'});
  assert.ok(desc.every((o, i) => !i || o.price <= desc[i - 1].price));
  const byScore = filterOffers(demo, {sort: 'score'});
  assert.ok(byScore.every((o, i) => !i || o.heat <= byScore[i - 1].heat));
});
test('links seguros', () => {
  assert.equal(safeLink('javascript:alert(1)'), null);
  assert.equal(safeLink('https://example.com'), 'https://example.com/');
});
test('risco inválido', () => assert.equal(validOffer({...demo[0], risk: 'UNKNOWN'}), false));
test('favoritos', () => assert.equal(filterOffers(demo, {saved: [demo[0].id]}).length, 1));
test('quentes', () => assert.ok(filterOffers(demo, {hot: true}).every(o => o.heat >= 80)));
test('cupom, frete grátis, faixa de preço e multi-select', () => {
  const withCoupon = filterOffers(demo, {onlyWithCoupon: true});
  assert.ok(withCoupon.length > 0 && withCoupon.every(o => Boolean(o.couponCode)));
  const freeShip = filterOffers(demo, {onlyFreeShipping: true});
  assert.ok(freeShip.length > 0 && freeShip.every(o => o.freeShipping === true));
  const range = filterOffers(demo, {minPrice: 150, maxPrice: 300});
  assert.ok(range.every(o => o.price >= 150 && o.price <= 300));
  const multi = filterOffers(demo, {stores: ['Amazon', 'Magalu'], categories: ['Informática', 'Eletrodomésticos']});
  assert.ok(multi.every(o => ['Amazon', 'Magalu'].includes(o.store) && ['Informática', 'Eletrodomésticos'].includes(o.category)));
});

test('imagens locais e externas seguras', () => {
  assert.equal(safeImage('/images/watch.webp'), '/images/watch.webp');
  assert.equal(safeImage('/images/../secret.webp'), null);
  assert.equal(safeImage('/api/img-proxy?url=https%3A%2F%2Fdown-br.img.susercontent.com%2Ffile%2Fabc'), '/api/img-proxy?url=https%3A%2F%2Fdown-br.img.susercontent.com%2Ffile%2Fabc');
  assert.equal(safeImage('javascript:alert(1)'), null);
  assert.equal(safeImage('https://example.com/a.webp'), 'https://example.com/a.webp');
});
test('oito imagens de demonstração existem', async () => {
  for (const o of demo) await access(new URL('../public' + o.imageUrl, import.meta.url));
});

test('public/domain.js não expõe tag Amazon e helpers SiteStripe ficam no servidor', () => {
  assert.equal('DEFAULT_AMAZON_TAG' in domain, false);
  assert.equal('buildAmazonSiteStripeUrl' in domain, false);

  assert.equal(isShareableStore('Amazon'), true);
  assert.equal(extractAmazonAsin('B09V3KXJPB'), 'B09V3KXJPB');
  assert.equal(extractAmazonAsin('https://www.amazon.com.br/dp/B0CS5XYZ99?ref=1'), 'B0CS5XYZ99');
  assert.equal(isAmazonMobileShortLink('https://a.co/d/abc123'), true);
  assert.equal(classifyAmazonInput('https://a.co/d/abc123').kind, 'shortlink');
  assert.equal(classifyAmazonInput('https://example.com/p/1').kind, 'external_url');
  assert.equal(buildAmazonSiteStripeUrl('', 'achoupromo0f-20'), 'https://www.amazon.com.br/gp/goldbox?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR');
  assert.equal(buildAmazonSiteStripeUrl('echo dot', 'achoupromo0f-20'), 'https://www.amazon.com.br/s?k=echo%20dot&tag=achoupromo0f-20&linkCode=ll1&language=pt_BR');
  assert.equal(buildAmazonSiteStripeUrl('B09V3KXJPB', 'achoupromo0f-20'), 'https://www.amazon.com.br/dp/B09V3KXJPB?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR');
  assert.equal(buildAmazonSiteStripeUrl('https://www.amazon.com.br/dp/B0CS5XYZ99/ref=sr_1_1?tag=antiga-20&qid=999', 'achoupromo0f-20'), 'https://www.amazon.com.br/dp/B0CS5XYZ99?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR');
  assert.equal(buildAmazonSiteStripeUrl('https://amzn.to/4abcdef', 'achoupromo0f-20'), 'https://amzn.to/4abcdef');
  assert.ok(amazonSiteStripeShortcuts('achoupromo0f-20').every(s => s.url.includes('tag=achoupromo0f-20') && s.url.includes('linkCode=ll1')));
  const share = buildOfferShareData(demo[0], 'https://acho-ofertas.vercel.app');
  assert.equal(share.url, `https://acho-ofertas.vercel.app/?oferta=${encodeURIComponent(demo[0].id)}`);
  assert.ok(share.whatsappUrl.startsWith('https://wa.me/?text='));
  const amzShare = buildAmazonSearchShareData('kindle', 'achoupromo0f-20');
  assert.ok(amzShare.url.includes('tag=achoupromo0f-20'));
  const support = buildAmazonSupportShareData('https://www.amazon.com.br/dp/B09V3KXJPB?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR', 'Echo');
  assert.ok(support.whatsappUrl.includes('achoupromo0f-20'));
});

test('busca inteligente por produtos: airfyers, mousepad, tv e multi-token', () => {
  assert.equal(normalizeStoreSearchTerm('airfyers'), 'air fryer');
  assert.equal(normalizeStoreSearchTerm('mouse pads'), 'mousepad');
  assert.equal(normalizeStoreSearchTerm('tvs'), 'smart tv');

  const nowIso = new Date().toISOString();
  const base = {
    store: 'Amazon',
    type: 'Desconto direto',
    price: 199,
    originalPrice: 399,
    risk: 'BAIXO',
    riskReason: 'Loja oficial',
    heat: 85,
    updatedAt: nowIso,
    expiresAt: null,
  };
  const catalog = [
    {...base, id: 'af-1', title: 'Air Fryer Philco 4L Redstone', category: 'Eletrodomésticos'},
    {...base, id: 'ms-1', title: 'Mouse Sem Fio Logitech G305 LIGHTSPEED', category: 'Informática'},
    {...base, id: 'mp-1', title: 'Mouse Pad Gamer Speed Extra Grande 80x30', category: 'Informática'},
    {...base, id: 'tv-1', title: 'Smart TV TCL 50 Polegadas QLED 4K', category: 'Áudio e vídeo'},
    {...base, id: 'fp-1', title: 'Controle Gamer Ativado Sem Fio', category: 'Games'},
  ];

  assert.deepEqual(filterOffers(catalog, {q: 'airfyers'}).map(o => o.id), ['af-1']);
  assert.deepEqual(filterOffers(catalog, {q: 'mousepad'}).map(o => o.id), ['mp-1']);
  assert.deepEqual(filterOffers(catalog, {q: 'mouse logitech'}).map(o => o.id), ['ms-1', 'mp-1']);
  assert.deepEqual(filterOffers(catalog, {q: 'tv'}).map(o => o.id), ['tv-1']);

  const searchCatalog = [
    {...base, id: 'tenis-1', title: 'Tenis Corrida Masculino Leve', category: 'Esporte e lazer', heat: 70},
    {...base, id: 'fone-only', title: 'Fone de Ouvido Com Fio P2', category: 'Áudio e vídeo', heat: 95},
    {...base, id: 'fone-bt', title: 'Fone Bluetooth JBL Tune 520BT', category: 'Áudio e vídeo', heat: 80},
  ];
  assert.deepEqual(filterOffers(searchCatalog, {q: 'Tênis'}).map(o => o.id), ['tenis-1']);
  assert.deepEqual(filterOffers(searchCatalog, {q: 'fones'}).map(o => o.id), ['fone-only', 'fone-bt']);
  assert.deepEqual(filterOffers(searchCatalog, {q: 'fone bluetooth'}).map(o => o.id), ['fone-bt', 'fone-only']);

  const campCatalog = [
    {...base, id: 'reg-1', title: 'Fone Bluetooth Comum', category: 'Áudio e vídeo', heat: 95, updatedAt: new Date(Date.now() + 60000).toISOString()},
    {...base, id: 'shp-12', store: 'Shopee', title: 'Fone Bluetooth', category: 'Áudio e vídeo', heat: 80, campaignBadge: '12.12'},
  ];
  assert.deepEqual(filterOffers(campCatalog, {sort: 'recent'}).map(o => o.id), ['reg-1', 'shp-12']);
  assert.deepEqual(filterOffers(campCatalog, {q: 'fone bluetooth'}).map(o => o.id), ['reg-1', 'shp-12']);

  assert.equal(isRareLowestPrice({...base, price: 180, lowestPrice90d: 180, medianPrice30d: 250, discountVerified: true}), true);
  assert.equal(isRareLowestPrice({...base, price: 250, lowestPrice90d: 250, medianPrice30d: 250, discountVerified: true}), false);
  assert.equal(isRareLowestPrice({...base, price: 180, lowestPrice90d: 180, medianPrice30d: 250, discountVerified: false}), false);
});

test('public/domain.js não expõe ID Shopee e helpers SiteStripe Shopee ficam no servidor', () => {
  assert.equal('DEFAULT_SHOPEE_AFFILIATE_ID' in domain, false);
  assert.equal('DEFAULT_SHOPEE_SUB_ID' in domain, false);
  assert.equal('buildShopeeSiteStripeUrl' in domain, false);

  assert.deepEqual(extractShopeeIds('https://shopee.com.br/product/1242044379/18699254225'), {
    shopId: '1242044379',
    itemId: '18699254225',
  });
  assert.equal(isShopeeShortLink('https://s.shopee.com.br/3VmSFnOUcg'), true);
  assert.equal(isShopeeShortLink('https://s.shopee.com.br/an_redir?origin_link=x&affiliate_id=1'), false);
  assert.equal(classifyShopeeInput('https://shopee.com.br/Creatina-i.1242044379.18699254225').kind, 'product');
  assert.equal(classifyShopeeInput('https://s.shopee.com.br/3VmSFnOUcg').kind, 'shortlink');
  assert.equal(classifyShopeeInput('https://evil.example.com/p').kind, 'external_url');
  assert.equal(classifyShopeeInput('air fryer').kind, 'search');

  const support = buildShopeeSupportShareData('https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fflash_sale&affiliate_id=99999', 'Air Fryer');
  assert.ok(support.whatsappUrl.startsWith('https://wa.me/?text='));
});
