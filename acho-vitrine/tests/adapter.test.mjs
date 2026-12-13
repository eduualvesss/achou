import test from 'node:test';
import assert from 'node:assert/strict';
import {normalizeOffers, parseMoney, normalizeRisk, extractList, storeName, computeFreshnessBadge, applyOfferQuery} from '../src/adapter.mjs';
import {pitch, timeLeft, timeAgo, savings, validOffer} from '../public/domain.js';
import {demo} from '../src/demo.mjs';

// ── Fixtures no formato real do repositório api-de-gestao-e-compartilhamento-de-promocoes ──
// API de Filtros (Serviço 2): GET /api/v1/filter/offers → Page<OfertaFiltradaResponse>
const filtrada = {
  id: '7b1f0c3e-1111-4c11-8d2e-112233445566', retailer: 'MERCADO_LIVRE', externalId: 'MLB123', connectorSource: 'MERCADO_LIVRE_API', dataSourceMode: 'REAL',
  title: 'Air Fryer Philco 4L', urlOriginal: 'https://produto.mercadolivre.com.br/MLB123', urlAffiliate: 'https://mercadolivre.com/sec/abc', imageUrl: 'https://http2.mlstatic.com/a.webp',
  canonicalCategory: 'ELETRODOMESTICOS', currency: 'BRL', currentPrice: 329.9, originalPrice: 599.9, pixOrCashPrice: 313.4, discountPercentage: 45.0, effectiveCostBrl: 329.9,
  realDiscountPercentage: 31.2, realDiscountVerified: true, historicalMedianPrice30d: 479.9, historicalLowestPrice90d: 349.9,
  isInternational: false, estimatedImportTax: 0, freeShipping: true, minShippingCost: 0, averageStars: 4.7, reviewsCount: 1234, soldCount: 5000,
  sellerName: 'Philco Oficial', isOfficialStore: true, availableQuantity: 12, inStock: true, qualityScore: 91.5, filterStatus: 'APPROVED', publicationStatus: 'PENDING', rejectionReasons: [],
  collectedAt: '2026-11-30T14:00:00Z', evaluatedAt: '2026-11-30T14:00:05Z', expiresAt: '2026-11-30T20:00:00Z', updatedAt: '2026-11-30T14:00:05Z',
};
const page = {content: [
  filtrada,
  {...filtrada, id: 'b2', externalId: 'MLB124', filterStatus: 'REJECTED', qualityScore: 20, rejectionReasons: ['FAKE_DISCOUNT']},
  {...filtrada, id: 'b3', externalId: 'MLB125', filterStatus: 'EXPIRED'},
  {...filtrada, id: 'b4', externalId: 'MLB126', realDiscountVerified: false, realDiscountPercentage: null, historicalLowestPrice90d: null},
], page: {size: 20, number: 0, totalElements: 4, totalPages: 1}};

// API de Busca (Serviço 1): GET /ofertas/busca → AggregatedSearchResponse {offers: UnifiedOffer[]}
const unified = {
  internalId: '0192d8f4-7a10-7b2c', retailer: 'SHOPEE', connectorSource: 'SHOPEE_OPEN_API', dataSourceMode: 'SANDBOX', externalId: '2481920391',
  title: '[SANDBOX] Smartphone Samsung Galaxy S24 256GB 5G Preto', urlOriginal: 'https://shopee.com.br/product/1001/2481920391', urlAffiliate: 'https://s.shopee.com.br/sandboxS24', imageUrl: 'https://cf.shopee.com.br/file/sandbox-s24.jpg',
  pricing: {currency: 'BRL', currentPrice: 3499.0, originalPrice: 4665.33, discountPercentage: 25, isInternational: false, estimatedImportTax: 0, installmentText: '12x de R$ 291,58'},
  coupon: {code: 'S24OFF', discountValue: 100, discountType: 'FIXED'},
  category: {externalCategoryId: '100013', canonicalCategory: 'Celulares'},
  rating: {averageStars: 4.9, soldCount: 1240}, seller: {externalSellerId: '1001', name: 'Samsung Loja Oficial', isOfficialStore: true},
  shipping: {freeShipping: true}, stock: {inStock: true, availableQuantity: 3},
  timestamps: {collectedAt: '2026-11-30T14:00:00Z', expiresAt: '2026-11-30T20:00:00Z'},
};
const busca = {correlationId: 'c1', executedAt: '2026-11-30T14:00:00Z', sandboxDataIncluded: true, totalReturned: 1, storeStatuses: [{retailer: 'SHOPEE', status: 'UP_SANDBOX'}], offers: [unified]};

test('API de Filtros: Page<OfertaFiltradaResponse> vira ofertas da vitrine', () => {
  const {offers, rejected, blocked} = normalizeOffers(page);
  assert.equal(rejected, 0);
  assert.equal(blocked, 2, 'REJECTED e EXPIRED nunca são exibidas');
  assert.equal(offers.length, 2);
  const [o] = offers;
  assert.ok(validOffer(o));
  assert.equal(o.store, 'Mercado Livre');
  assert.equal(o.category, 'Eletrodomésticos', 'categoria canônica acentuada');
  assert.equal(o.categorySlug, 'eletrodomesticos');
  assert.equal(o.price, 329.9);
  assert.equal(o.originalPrice, 599.9);
  assert.equal(o.heat, 91.5, 'qualityScore alimenta o calor');
  assert.equal(o.url, 'https://mercadolivre.com/sec/abc', 'link de afiliado tem prioridade');
  assert.equal(o.updatedAt, '2026-11-30T14:00:05.000Z');
  assert.equal(o.expiresAt, '2026-11-30T20:00:00.000Z');
  assert.equal(o.seller, 'Philco Oficial');
  assert.equal(o.officialStore, true);
  assert.equal(o.freeShipping, true);
  assert.equal(o.rating, 4.7);
  assert.equal(o.pixPrice, 313.4);
  assert.equal(o.lowestPrice90d, 349.9);
});

test('risco vem dos critérios do filtro antifraude e promove loja oficial verificada a risco baixo', () => {
  const [verificada, oficialSemHistorico] = normalizeOffers(page).offers;
  assert.equal(verificada.risk, 'BAIXO');
  assert.match(verificada.riskReason, /Aprovada pelo filtro antifraude \(nota de qualidade 92\/100\)/);
  assert.match(verificada.riskReason, /31,2%/);
  assert.equal(oficialSemHistorico.risk, 'BAIXO');
  assert.match(oficialSemHistorico.riskReason, /Loja oficial verificada pelo varejo e aprovada pelo filtro antifraude do Achô/);

  const sandboxOficial = normalizeOffers({
    content: [{...filtrada, id: 'sbx-1', externalId: 'SBX-1', dataSourceMode: 'SANDBOX', realDiscountVerified: false, isOfficialStore: true}],
  }).offers[0];
  assert.equal(sandboxOficial.risk, 'MODERADO', 'ofertas SANDBOX nunca recebem risco BAIXO automático');
});

test('API de Busca: UnifiedOffer aninhado e dados SANDBOX sinalizados', () => {
  const {offers, rejected} = normalizeOffers(busca);
  assert.equal(rejected, 0);
  const [o] = offers;
  assert.ok(validOffer(o));
  assert.equal(o.title, 'Smartphone Samsung Galaxy S24 256GB 5G Preto');
  assert.equal(o.sandbox, true);
  assert.equal(o.store, 'Shopee');
  assert.equal(o.category, 'Celulares e smartphones');
  assert.equal(o.categorySlug, 'celulares-e-smartphones');
  assert.equal(o.price, 3499);
  assert.equal(o.type, 'Cupom');
  assert.equal(o.couponCode, 'S24OFF');
  assert.equal(o.risk, 'INDETERMINADO', 'sem veredito do filtro não há como afirmar risco');
  assert.equal(o.heat, 0);
  assert.equal(o.stock, 3);
  assert.equal(o.installment, '12x de R$ 291,58');
  assert.equal(o.updatedAt, '2026-11-30T14:00:00.000Z');
});

test('simulador local da API de Filtros ({totalApproved, offers})', () => {
  const {offers} = normalizeOffers({totalApproved: 1, offers: [{...unified, dataSourceMode: 'REAL', title: 'Fone JBL Tune 520BT'}]});
  assert.equal(offers.length, 1);
  assert.equal(offers[0].sandbox, undefined);
  assert.equal(offers[0].title, 'Fone JBL Tune 520BT');
});

test('nomes em português e registros inválidos', () => {
  const row = {codigo: 42, titulo: 'Air Fryer 4L', loja: {nome: 'Magalu'}, categoria: 'Casa', tipoOferta: 'Cupom', precoOriginal: 'R$ 1.299,90', precoAtual: '899,90', risco: 'médio', justificativa: 'Vendedor novo', calor: 120, atualizadoEm: [2026, 11, 30, 15, 0, 0]};
  const {offers, rejected} = normalizeOffers({promocoes: [row, row, {titulo: 'Sem preço', loja: 'X'}, {...row, codigo: 43, precoAtual: 2000}]});
  assert.equal(offers.length, 1);
  assert.equal(rejected, 3, 'duplicado, sem preço e preço maior que o original');
  assert.equal(offers[0].risk, 'MODERADO');
  assert.equal(offers[0].heat, 100);
  assert.equal(offers[0].originalPrice, 1299.9);
});

test('resposta sem lista retorna null (502 no servidor)', () => {
  assert.equal(normalizeOffers({status: 'ok'}), null);
  assert.equal(extractList({data: {content: [1]}}).length, 1);
});

test('preços, lojas e riscos em formatos variados', () => {
  assert.equal(parseMoney('R$ 1.299,90'), 1299.9);
  assert.equal(parseMoney('1.299'), 1299);
  assert.equal(parseMoney('59.9'), 59.9);
  assert.ok(Number.isNaN(parseMoney('grátis')));
  assert.equal(storeName('CASAS_BAHIA'), 'Casas Bahia');
  assert.equal(storeName('Loja X'), 'Loja X');
  assert.equal(normalizeRisk('LOW'), 'BAIXO');
  assert.equal(normalizeRisk('Risco Alto'), 'ALTO');
  assert.equal(normalizeRisk(undefined), 'INDETERMINADO');
  assert.equal(normalizeRisk('???'), 'INDETERMINADO');
});

test('o formato nativo da vitrine (demo) passa intacto pelo adaptador', () => {
  const {offers, rejected} = normalizeOffers({offers: demo});
  assert.equal(rejected, 0);
  assert.equal(offers.length, demo.length);
  for (const [i, o] of offers.entries()) {
    const {icon, ...expected} = demo[i];
    for (const [k, v] of Object.entries(expected)) assert.deepEqual(o[k], v, `${demo[i].id}.${k}`);
  }
});

test('mensagem atrativa: desconto, histórico, cupom e benefícios reais', () => {
  for (const o of demo) {
    const p = pitch(o);
    assert.ok(p.headline.length > 0);
    assert.deepEqual(pitch(o), p, 'estável entre renderizações');
  }
  const big = pitch({...demo[0], originalPrice: 200, price: 80});
  assert.match(big.headline, /60%/);
  assert.equal(big.savings, `Economize ${new Intl.NumberFormat('pt-BR', {style: 'currency', currency: 'BRL'}).format(120)}`);
  assert.equal(pitch({...demo[0], type: 'Oferta relâmpago'}).kicker.icon, 'bolt');
  assert.equal(pitch({...demo[0], risk: 'BAIXO'}).caution, '');
  assert.ok(pitch({...demo[0], risk: 'ALTO'}).caution.length > 0);
  assert.equal(savings({originalPrice: 10, price: 10}), 0);

  const [filtro] = normalizeOffers(page).offers;
  assert.equal(pitch(filtro).headline, 'Menor preço dos últimos 90 dias!');
  assert.match(pitch(filtro).priceNote, /no Pix/);
  const [buscaOffer] = normalizeOffers(busca).offers;
  const p = pitch(buscaOffer);
  assert.equal(p.kicker.text, 'Use o cupom S24OFF');
  assert.deepEqual(p.perks.map(k => k.icon), ['truck', 'seal', 'star', 'bag']);
  assert.equal(p.priceNote, '12x de R$ 291,58');
  const intl = pitch({...demo[0], international: true, importTax: 27.5});
  assert.equal(intl.perks[0].tone, 'warn', 'imposto de importação aparece primeiro');
  assert.equal(pitch({...demo[0], discountVerified: true, realDiscount: 31.2}).headline, 'Desconto real de 31%, confirmado pelo histórico');
});

test('contagem regressiva e tempo relativo', () => {
  const now = Date.parse('2026-11-30T12:00:00Z');
  assert.equal(timeLeft('2026-11-30T12:30:00Z', now), 'Termina em 30 min');
  assert.equal(timeLeft('2026-11-30T14:05:00Z', now), 'Termina em 2h 05min');
  assert.equal(timeLeft('2026-12-02T12:00:00Z', now), 'Termina em 2 dias');
  assert.equal(timeLeft('2026-11-30T11:00:00Z', now), '');
  assert.equal(timeLeft(null, now), '');
  assert.equal(timeAgo('2026-11-30T11:55:00Z', now), 'há 5 min');
  assert.equal(timeAgo('2026-11-30T09:00:00Z', now), 'há 3h');
});

test('categorias genéricas dos conectores, originalPrice 0 e installmentText na API de Filtros', () => {
  const {offers} = normalizeOffers({
    content: [
      {...filtrada, id: 'c1', canonicalCategory: 'MLB_CATALOGO', title: 'Smartphone Xiaomi Redmi Note 13', installmentText: '10x de R$ 32,99 sem juros', originalPrice: 0, historicalMedianPrice30d: 450},
      {...filtrada, id: 'c2', canonicalCategory: 'AMAZON_BR', title: 'SSD NVMe Kingston 1TB'},
      {...filtrada, id: 'c3', canonicalCategory: 'VAREJO_NACIONAL', title: 'Console PlayStation 5 Slim'},
      {...filtrada, id: 'c4', canonicalCategory: 'HARDWARE', title: 'Placa de vídeo RTX 4060'},
    ],
  });
  assert.equal(offers.length, 4);
  assert.equal(offers[0].category, 'Celulares e smartphones');
  assert.equal(offers[0].originalPrice, 450);
  assert.equal(offers[0].installment, '10x de R$ 32,99 sem juros');
  assert.equal(offers[1].category, 'Informática');
  assert.equal(offers[2].category, 'Games');
  assert.equal(offers[3].category, 'Informática');
});

test('risco ALTO quando APPROVED sem histórico, vendedor não oficial e sinais fracos', () => {
  const {offers} = normalizeOffers({
    content: [
      {
        ...filtrada,
        id: 'hr1',
        externalId: 'HR-1',
        isOfficialStore: false,
        sellerName: 'Loja Terceira',
        realDiscountVerified: false,
        realDiscountPercentage: null,
        historicalLowestPrice90d: null,
        qualityScore: 50.4,
        reviewsCount: 12,
        averageStars: 4.2,
      },
      {
        ...filtrada,
        id: 'mod1',
        externalId: 'MOD-1',
        isOfficialStore: false,
        sellerName: 'Indicado Confiável',
        realDiscountVerified: false,
        realDiscountPercentage: null,
        historicalLowestPrice90d: null,
        qualityScore: 79,
        reviewsCount: 410,
        averageStars: 4.7,
      },
    ],
  });
  assert.equal(offers.length, 2);
  assert.equal(offers[0].risk, 'ALTO');
  assert.match(offers[0].riskReason, /pontuação de qualidade baixa/);
  assert.match(offers[0].riskReason, /poucas avaliações/);
  assert.match(offers[0].riskReason, /avaliação no limite mínimo/);
  assert.equal(offers[1].risk, 'MODERADO');
});

test('mapeia as 7 lojas oficiais publicas VTEX para nomes curtos da vitrine', () => {
  assert.equal(storeName('SAMSUNG'), 'Samsung');
  assert.equal(storeName('MOTOROLA'), 'Motorola');
  assert.equal(storeName('ACER'), 'Acer');
  assert.equal(storeName('ELECTROLUX'), 'Electrolux');
  assert.equal(storeName('POLISHOP'), 'Polishop');
  assert.equal(storeName('OSTER'), 'Oster');
  assert.equal(storeName('PHILCO'), 'Philco');
});

test('adapta boxes AMAZON_SITESTRIPE com tipo SiteStripe Amazon e risco BAIXO', () => {
  const {offers} = normalizeOffers({
    content: [
      {
        ...filtrada,
        id: 'amz-1',
        retailer: 'AMAZON',
        connectorSource: 'AMAZON_SITESTRIPE',
        title: 'Echo Dot (5ª Geração) Smart Speaker com Alexa',
        sellerName: 'Amazon.com.br',
        isOfficialStore: true,
        realDiscountVerified: false,
        urlAffiliate: 'https://www.amazon.com.br/dp/B09B8XVSDP?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR',
      },
    ],
  });
  assert.equal(offers.length, 1);
  assert.equal(offers[0].store, 'Amazon');
  assert.equal(offers[0].type, 'SiteStripe Amazon');
  assert.equal(offers[0].risk, 'BAIXO');
  assert.match(offers[0].riskReason, /SiteStripe/);
});

test('freshnessBadge server-side NOVO/ATUALIZADO e applyOfferQuery com ordenacao e filtros', () => {
  const nowMs = Date.parse('2026-12-08T12:00:00Z');
  assert.equal(computeFreshnessBadge({
    createdAt: '2026-12-08T08:00:00Z',
    updatedAt: '2026-12-08T08:00:00Z',
    nowMs,
    freshnessHours: 24,
  }), 'NOVO');
  assert.equal(computeFreshnessBadge({
    createdAt: '2026-12-05T08:00:00Z',
    updatedAt: '2026-12-08T10:00:00Z',
    nowMs,
    freshnessHours: 24,
  }), 'ATUALIZADO');
  assert.equal(computeFreshnessBadge({
    createdAt: '2026-12-05T08:00:00Z',
    updatedAt: '2026-12-08T10:00:00Z',
    nowMs,
    freshnessHours: 1,
  }), null);

  const list = [
    {...demo[0], id: 'a', price: 300, originalPrice: 500, heat: 80, category: 'Informática', categorySlug: 'informatica', freeShipping: true, couponCode: 'CP10', updatedAt: '2026-12-08T09:00:00Z'},
    {...demo[0], id: 'b', price: 300, originalPrice: 600, heat: 95, category: 'Games', categorySlug: 'games', freeShipping: false, couponCode: undefined, updatedAt: '2026-12-08T11:00:00Z'},
    {...demo[0], id: 'c', price: 150, originalPrice: 200, heat: 70, category: 'Informática', categorySlug: 'informatica', freeShipping: true, couponCode: undefined, updatedAt: '2026-12-08T07:00:00Z'},
  ];
  assert.deepEqual(applyOfferQuery(list, {sort: 'recent'}, nowMs).map(o => o.id), ['b', 'a', 'c']);
  assert.deepEqual(applyOfferQuery(list, {sort: 'price_asc'}, nowMs).map(o => o.id), ['c', 'b', 'a']);
  assert.deepEqual(applyOfferQuery(list, {sort: 'price_desc'}, nowMs).map(o => o.id), ['b', 'a', 'c']);
  assert.deepEqual(applyOfferQuery(list, {onlyWithCoupon: 'true'}, nowMs).map(o => o.id), ['a']);
  assert.deepEqual(applyOfferQuery(list, {onlyFreeShipping: 'true', category: 'informatica,games', minPrice: '200'}, nowMs).map(o => o.id), ['a']);
});

test('adapta registros legados de campanha 12.12 sem emitir selo 12.12 e normaliza URLs de imagem da Shopee', () => {
  const {offers} = normalizeOffers({
    content: [
      {
        ...filtrada,
        id: 'shp-1212-a',
        retailer: 'SHOPEE',
        connectorSource: 'SHOPEE_CURATED_12_12',
        title: 'Fone Bluetooth TWS',
        urlOriginal: 'https://shopee.com.br/product/1/100',
        urlAffiliate: 'https://s.shopee.com.br/100',
        imageUrl: 'br-11134207-820l8-ms0du9lcw8p1d3',
      },
      {
        ...filtrada,
        id: 'shp-1212-b',
        retailer: 'SHOPEE',
        connectorSource: 'SHOPEE_CURATED',
        title: 'Mouse Gamer RGB',
        urlOriginal: 'https://shopee.com.br/product/1/101',
        urlAffiliate: 'https://s.shopee.com.br/101',
        imageUrl: 'http://cf.shopee.com.br/file/sg-11134201-7rffm-m4f5wo6pi7mjaa_tn',
      },
      {
        ...filtrada,
        id: 'amz-1212-a',
        retailer: 'AMAZON',
        connectorSource: 'AMAZON_SITESTRIPE_12_12',
        title: 'Echo Dot 12.12',
        urlOriginal: 'https://www.amazon.com.br/dp/B09B8XVSDP',
        urlAffiliate: 'https://www.amazon.com.br/dp/B09B8XVSDP?tag=achoupromo0f-20',
        imageUrl: 'https://m.media-amazon.com/images/I/61aCuWauwBL._AC_SL1000_.jpg',
      },
      {
        ...filtrada,
        id: 'amz-1212-b',
        retailer: 'AMAZON',
        connectorSource: 'AMAZON_SITESTRIPE',
        title: 'Echo Show Sem Selo',
        urlOriginal: 'https://www.amazon.com.br/dp/B09B2TSNNN',
        urlAffiliate: 'https://www.amazon.com.br/dp/B09B2TSNNN?tag=achoupromo0f-20',
        imageUrl: 'https://m.media-amazon.com/images/I/81R7B3TwIBL._AC_SL1500_.jpg',
      },
    ],
  });
  assert.equal(offers.length, 4);
  assert.equal(offers[0].campaignBadge, undefined);
  assert.equal(offers[0].type, 'Curadoria Shopee');
  assert.equal(offers[0].imageUrl, 'https://down-br.img.susercontent.com/file/br-11134207-820l8-ms0du9lcw8p1d3');
  assert.equal(offers[1].campaignBadge, undefined);
  assert.equal(offers[1].imageUrl, 'https://down-br.img.susercontent.com/file/sg-11134201-7rffm-m4f5wo6pi7mjaa');
  assert.equal(offers[2].campaignBadge, undefined);
  assert.equal(offers[3].campaignBadge, undefined);
});

test('exibe nome real da marca para ofertas LOMADEE e Mercado Livre para MERCADO_LIVRE', () => {
  const {offers} = normalizeOffers({
    content: [
      {
        ...filtrada,
        id: 'lmd-1',
        retailer: 'LOMADEE',
        externalId: 'friopecas:1034307',
        connectorSource: 'LOMADEE_API_V3',
        title: 'Ar Condicionado Split Philco',
        sellerName: 'Friopeças',
        urlOriginal: 'https://www.friopecas.com.br/p/1',
        urlAffiliate: 'https://lmdee.link/deep/acho-ofertas?url=https%3A%2F%2Fwww.friopecas.com.br%2Fp%2F1&mdasc=acho_friopecas',
      },
      {
        ...filtrada,
        id: 'lmd-2',
        retailer: 'LOMADEE',
        externalId: 'promofarma:99',
        connectorSource: 'LOMADEE_API_V3',
        title: 'Protetor Solar FPS 70',
        sellerName: 'PromoFarma',
        urlOriginal: 'https://www.promofarma.com.br/p/99',
        urlAffiliate: 'https://lmdee.link/deep/acho-ofertas?url=https%3A%2F%2Fwww.promofarma.com.br%2Fp%2F99&mdasc=acho_promofarma',
      },
      {
        ...filtrada,
        id: 'ml-1',
        retailer: 'MERCADO_LIVRE',
        externalId: 'MLB1027172667',
        connectorSource: 'MERCADO_LIVRE_AFFILIATE',
        title: 'Apple iPhone 15 128 GB Azul',
        sellerName: 'Apple Oficial',
        urlOriginal: 'https://www.mercadolivre.com.br/apple-iphone-15/p/MLB1027172667',
        urlAffiliate: 'https://meli.la/23RXCoa',
      },
    ],
  });
  assert.equal(offers.length, 3);
  assert.equal(offers[0].store, 'Friopeças');
  assert.equal(offers[1].store, 'PromoFarma');
  assert.equal(offers[2].store, 'Mercado Livre');
});
