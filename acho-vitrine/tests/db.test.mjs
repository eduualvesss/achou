import test from 'node:test';
import assert from 'node:assert/strict';
import {parsePgConfig, mapOfferRow} from '../src/db.mjs';
import {normalizeOffers} from '../src/adapter.mjs';

test('parsePgConfig converte DB_URL JDBC do Supabase e respeita override de API_URL', () => {
  assert.equal(parsePgConfig({API_URL: 'https://api.example.com', DB_URL: 'jdbc:postgresql://aws-1-sa-east-1.pooler.supabase.com:6543/postgres', DB_USERNAME: 'u', DB_PASSWORD: 'p'}), null);

  const cfg = parsePgConfig({
    DB_URL: 'jdbc:postgresql://aws-1-sa-east-1.pooler.supabase.com:6543/postgres?sslmode=require&prepareThreshold=0',
    DB_USERNAME: 'postgres.abc',
    DB_PASSWORD: 'secret',
  });
  assert.ok(cfg);
  assert.equal(cfg.host, 'aws-1-sa-east-1.pooler.supabase.com');
  assert.equal(cfg.port, 6543);
  assert.equal(cfg.database, 'postgres');
  assert.equal(cfg.user, 'postgres.abc');
  assert.deepEqual(cfg.ssl, {rejectUnauthorized: false});
});

test('mapOfferRow integra com normalizeOffers preservando loja oficial com risco BAIXO', () => {
  const row = {
    id: '0f75f515-a23d-4412-b4de-e3c4bc540901',
    id_loja: 'AMAZON',
    id_externo: 'B09B8VGCR8',
    fonte_conector: 'AMAZON_SITESTRIPE',
    modo_origem: 'REAL',
    titulo: 'Echo Dot 5ª geração Amazon',
    url_original: 'https://www.amazon.com.br/dp/B09B8VGCR8',
    url_afiliado: 'https://www.amazon.com.br/dp/B09B8VGCR8?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR',
    url_imagem: 'https://m.media-amazon.com/images/I/echo.jpg',
    categoria_canonica: 'ELETRONICOS',
    moeda: 'BRL',
    preco_atual: '349.00',
    preco_original: '429.00',
    percentual_desconto: '18.65',
    custo_efetivo_brl: '349.00',
    desconto_real_verificado: false,
    internacional: false,
    frete_gratis: true,
    loja_oficial: true,
    em_estoque: true,
    score_qualidade: '86.00',
    status_filtro: 'APPROVED',
    status_publicacao: 'PENDING',
    coletado_em: new Date('2026-12-06T16:00:00Z'),
    criado_em: new Date('2026-12-06T16:00:00Z'),
    atualizado_em: new Date('2026-12-06T16:00:00Z'),
    expira_em: new Date('2099-12-06T16:00:00Z'),
  };

  const mapped = mapOfferRow(row);
  assert.equal(mapped.createdAt, '2026-12-06T16:00:00.000Z');
  const res = normalizeOffers([mapped], '2026-12-06T16:05:00.000Z');
  assert.equal(res.offers.length, 1);
  assert.equal(res.offers[0].store, 'Amazon');
  assert.equal(res.offers[0].risk, 'BAIXO');
  assert.equal(res.offers[0].price, 349);
  assert.equal(res.offers[0].url, 'https://www.amazon.com.br/dp/B09B8VGCR8?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR');
});

test('mapOfferRow e normalizeOffers classificam cupons reais como tipo Cupom preservando beneficio', () => {
  const row = {
    id: '0f75f515-a23d-4412-b4de-e3c4bc540902',
    id_loja: 'KABUM',
    id_externo: '1051918',
    fonte_conector: 'KABUM_PUBLIC_CATALOG',
    modo_origem: 'REAL',
    titulo: 'Fonte MSI MAG BN65A 650W',
    url_original: 'https://www.kabum.com.br/produto/1051918',
    url_afiliado: 'https://www.kabum.com.br/produto/1051918?utm_source=acho',
    url_imagem: 'https://images.kabum.com.br/produtos/fotos/1051918/fonte.jpg',
    categoria_canonica: 'INFORMATICA',
    moeda: 'BRL',
    preco_atual: '299.99',
    preco_original: '377.77',
    percentual_desconto: '20.59',
    custo_efetivo_brl: '284.99',
    codigo_cupom: 'ESQUENTA',
    descricao_cupom: 'Use o cupom ESQUENTA e ganhe 5% OFF neste item',
    tipo_cupom: 'PERCENTAGE',
    valor_cupom: '5.00',
    desconto_real_verificado: false,
    internacional: false,
    frete_gratis: false,
    loja_oficial: true,
    em_estoque: true,
    score_qualidade: '78.00',
    status_filtro: 'APPROVED',
    status_publicacao: 'PENDING',
    coletado_em: new Date('2026-12-06T22:00:00Z'),
    expira_em: new Date('2099-12-06T22:00:00Z'),
  };

  const mapped = mapOfferRow(row);
  const res = normalizeOffers([mapped], '2026-12-06T22:05:00.000Z');
  assert.equal(res.offers.length, 1);
  assert.equal(res.offers[0].type, 'Cupom');
  assert.equal(res.offers[0].couponCode, 'ESQUENTA');
  assert.equal(res.offers[0].couponType, 'PERCENTAGE');
  assert.equal(res.offers[0].couponValue, 5);
});
