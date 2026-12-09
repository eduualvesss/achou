import test from 'node:test';
import assert from 'node:assert/strict';
import {
  isBlockedSsrfHost,
  isShopeeAffiliateShortUrl,
  extractShopeeIds,
  expandShopeeShortUrl,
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

  // URL comum da Shopee nunca recebe parametros de afiliado simulados -> 422 com orientacao ao portal
  const plainProduct = await validateShopeeLink('https://shopee.com.br/product/1242044379/18699254225');
  assert.equal(plainProduct.status, 422);
  assert.equal(plainProduct.body.ok, false);
  assert.equal(plainProduct.body.isAffiliateLink, false);
  assert.equal(plainProduct.body.affiliatePortalUrl, 'https://affiliate.shopee.com.br/offer/custom_link');
});
