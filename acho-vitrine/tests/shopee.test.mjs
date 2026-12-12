import test from 'node:test';
import assert from 'node:assert/strict';
import {
  isBlockedSsrfHost,
  isShopeeAffiliateShortUrl,
  isShopeeUniversalAffiliateUrl,
  canonicalizeShopeeOriginUrl,
  extractShopeeIds,
  expandShopeeShortUrl,
  buildShopeeSiteStripeUrl,
  shopeeSiteStripeShortcuts,
  resolveShopeeSiteStripeLink,
  validateShopeeLink,
} from '../src/shopee.mjs';

test('shopee.mjs valida links curtos oficiais HTTPS e rejeita URLs comuns, HTTP e SSRF', () => {
  assert.equal(isShopeeAffiliateShortUrl('https://s.shopee.com.br/3VmSFnOUcg'), true);
  assert.equal(isShopeeAffiliateShortUrl('https://shope.ee/AbCd1234'), true);
  assert.equal(isShopeeAffiliateShortUrl('https://shp.ee/XyZ9876'), true);

  assert.equal(isShopeeAffiliateShortUrl('http://s.shopee.com.br/3VmSFnOUcg'), false);
  assert.equal(isShopeeAffiliateShortUrl('https://shopee.com.br/product/1242044379/18699254225'), false);
  assert.equal(isShopeeAffiliateShortUrl('https://s.shopee.com.br/3VmSFnOUcg?utm_source=shopee_affiliate'), false);
  assert.equal(isShopeeAffiliateShortUrl('https://user:pass@s.shopee.com.br/3VmSFnOUcg'), false);
  assert.equal(isShopeeAffiliateShortUrl('https://evil.example.com/3VmSFnOUcg'), false);

  assert.equal(isBlockedSsrfHost('127.0.0.1'), true);
  assert.equal(isBlockedSsrfHost('169.254.169.254'), true);
  assert.equal(isBlockedSsrfHost('10.0.0.1'), true);
  assert.equal(isBlockedSsrfHost('localhost'), true);
  assert.equal(isBlockedSsrfHost('metadata.google.internal'), true);
  assert.equal(isBlockedSsrfHost('s.shopee.com.br'), false);

  assert.deepEqual(
    extractShopeeIds('https://shopee.com.br/product/1242044379/18699254225'),
    {shopId: '1242044379', itemId: '18699254225'},
  );
  assert.deepEqual(
    extractShopeeIds('https://shopee.com.br/Creatina-i.1242044379.18699254225'),
    {shopId: '1242044379', itemId: '18699254225'},
  );
});

test('shopee.mjs expande redirecionamento valido e bloqueia salto SSRF ou host proibido', async () => {
  const validFetch = async url => {
    if (url === 'https://s.shopee.com.br/3VmSFnOUcg') {
      return {
        status: 302,
        headers: new Headers({
          location: 'https://shopee.com.br/Creatina-i.1242044379.18699254225?sp_atk=abc',
        }),
      };
    }
    throw new Error('unexpected url ' + url);
  };

  const expanded = await expandShopeeShortUrl('https://s.shopee.com.br/3VmSFnOUcg', validFetch);
  assert.equal(expanded?.shopId, '1242044379');
  assert.equal(expanded?.itemId, '18699254225');
  assert.equal(expanded?.canonicalProductUrl, 'https://shopee.com.br/product/1242044379/18699254225');

  const okValidation = await validateShopeeLink('https://s.shopee.com.br/3VmSFnOUcg', {fetchImpl: validFetch});
  assert.equal(okValidation.status, 200);
  assert.equal(okValidation.body.ok, true);
  assert.equal(okValidation.body.isAffiliateLink, true);
  assert.equal(okValidation.body.itemId, '18699254225');

  // Redirecionamento malicioso para IP de metadata -> bloqueia e retorna 422
  const ssrfRedirectFetch = async () => ({
    status: 302,
    headers: new Headers({location: 'http://169.254.169.254/latest/meta-data'}),
  });
  assert.equal(await expandShopeeShortUrl('https://s.shopee.com.br/3VmSFnOUcg', ssrfRedirectFetch), null);
  const blockedRes = await validateShopeeLink('https://s.shopee.com.br/3VmSFnOUcg', {fetchImpl: ssrfRedirectFetch});
  assert.equal(blockedRes.status, 422);
  assert.equal(blockedRes.body.ok, false);

  // Redirecionamento para dominio externo -> bloqueia
  const externalRedirectFetch = async () => ({
    status: 302,
    headers: new Headers({location: 'https://evil.example.com/phish'}),
  });
  const externalBlocked = await validateShopeeLink('https://s.shopee.com.br/3VmSFnOUcg', {fetchImpl: externalRedirectFetch});
  assert.equal(externalBlocked.status, 422);
  assert.equal(externalBlocked.body.ok, false);

  // URL comum da Shopee nunca recebe parametros de afiliado simulados no validador estrito -> 422 com orientacao ao portal
  const plainProduct = await validateShopeeLink('https://shopee.com.br/product/1242044379/18699254225');
  assert.equal(plainProduct.status, 422);
  assert.equal(plainProduct.body.ok, false);
  assert.equal(plainProduct.body.isAffiliateLink, false);
  assert.equal(plainProduct.body.affiliatePortalUrl, 'https://affiliate.shopee.com.br/offer/custom_link');
});

test('shopee.mjs SiteStripe gera Universal Link an_redir, atalhos de cupons/ofertas e resolve shortlinks com seguranca', async () => {
  const fromTerm = buildShopeeSiteStripeUrl('air fryer', '18334641346', 'achovitrine');
  assert.equal(
    fromTerm,
    'https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fsearch%3Fkeyword%3Dair%2Bfryer&affiliate_id=18334641346&sub_id=achovitrine',
  );
  assert.equal(isShopeeUniversalAffiliateUrl(fromTerm), true);

  const fromSlug = buildShopeeSiteStripeUrl(
    'https://shopee.com.br/Creatina-i.1242044379.18699254225?sp_atk=noise&xptdk=123',
    '18334641346',
    'achovitrine',
  );
  assert.equal(
    fromSlug,
    'https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fproduct%2F1242044379%2F18699254225&affiliate_id=18334641346&sub_id=achovitrine',
  );
  assert.equal(canonicalizeShopeeOriginUrl('https://shopee.com.br/opaanlp/1242044379/18699254225?__mobile__=1'), 'https://shopee.com.br/product/1242044379/18699254225');

  const shortcuts = shopeeSiteStripeShortcuts('18334641346', 'achovitrine');
  assert.equal(shortcuts.length, 8);
  assert.ok(shortcuts.every(s => s.url.includes('affiliate_id=18334641346') && s.url.includes('sub_id=achovitrine')));
  assert.ok(shortcuts.some(s => s.id === '1212' && s.url.includes('12-12')));
  assert.ok(shortcuts.some(s => s.id === 'daily' && s.url.includes('ofertas-do-dia')));
  assert.ok(shortcuts.some(s => s.id === 'coupons' && s.url.includes('cupons-diarios')));
  assert.ok(shortcuts.some(s => s.id === 'deals' && s.url.includes('flash_sale')));

  // Shortlink an_redir não deve ser confundido com slug curto, e validateShopeeLink deve aceitar an_redir válido e rejeitar SSRF
  assert.equal(isShopeeAffiliateShortUrl(fromSlug), false);
  assert.equal(isShopeeUniversalAffiliateUrl('https://s.shopee.com.br/an_redir?origin_link=http%3A%2F%2F169.254.169.254&affiliate_id=18334641346'), false);
  const validUniversalRes = await validateShopeeLink(fromSlug);
  assert.equal(validUniversalRes.status, 200);
  assert.equal(validUniversalRes.body.ok, true);
  assert.equal(validUniversalRes.body.kind, 'affiliate_universal_link');
  assert.equal(validUniversalRes.body.isAffiliateLink, true);
  assert.equal(validUniversalRes.body.itemId, '18699254225');
  const ssrfUniversalRes = await validateShopeeLink('https://s.shopee.com.br/an_redir?origin_link=http%3A%2F%2F169.254.169.254%2Flatest&affiliate_id=18334641346');
  assert.equal(ssrfUniversalRes.status, 400);

  // resolveShopeeSiteStripeLink: termo de busca, produto, shortlink expandido e bloqueio SSRF
  const searchRes = await resolveShopeeSiteStripeLink('cupom', {affiliateId: '18334641346', subId: 'achovitrine'});
  assert.equal(searchRes.status, 200);
  assert.equal(searchRes.body.kind, 'search');
  assert.ok(searchRes.body.url.includes('affiliate_id=18334641346'));

  const validFetch = async () => ({
    status: 301,
    headers: new Headers({location: 'https://shopee.com.br/opaanlp/1242044379/18699254225?__mobile__=1&mmp_pid=an_999'}),
  });
  const shortRes = await resolveShopeeSiteStripeLink('https://s.shopee.com.br/outroLink1', {
    affiliateId: '18334641346',
    subId: 'achovitrine',
    fetchImpl: validFetch,
  });
  assert.equal(shortRes.status, 200);
  assert.equal(shortRes.body.resolvedFromShortLink, true);
  assert.equal(shortRes.body.itemId, '18699254225');
  assert.ok(shortRes.body.url.includes('affiliate_id=18334641346'));

  const evilRes = await resolveShopeeSiteStripeLink('https://evil.example.com/item');
  assert.equal(evilRes.status, 400);
  const httpRes = await resolveShopeeSiteStripeLink('http://shopee.com.br/product/1/2');
  assert.equal(httpRes.status, 400);
});
