# CONTEXTO_SISTEMA.md — Plataforma Achô

> **Finalidade deste documento:** servir como fonte única de contexto técnico sobre a arquitetura, módulos, regras de negócio, banco de dados, fluxos e invariantes do sistema **Achô**.
> Você pode referenciar este arquivo no início de qualquer prompt (`@CONTEXTO_SISTEMA.md`) para que a IA entenda imediatamente o sistema e gere alterações precisas, sem quebrar contratos existentes.

---

## 1. Visão Geral do Sistema (Achô)

O **Achô** é uma plataforma para **gestão de catálogo próprio**, **coleta multi-varejista de promoções em tempo real**, **filtragem antifraude de descontos ("Metade do Dobro")** com histórico temporal de preços (30d/90d) e **exibição pública em vitrine web**.

- **Vitrine em Produção:** `https://acho-ofertas.vercel.app`
- **Modelo de Execução em Produção (Vercel Container Services):** conforme `vercel.json`, os 3 serviços rodam em containers (`api-busca`, `api-filtros` e `acho-vitrine`) conectados por *service bindings* (`FILTER_SERVICE_URL` e `SEARCH_SERVICE_URL`), usando um **PostgreSQL 24h externo** (Supabase em produção, PostgreSQL 16 no Docker Compose ou H2 no perfil `local`). Não há cron contínuo rodando: a coleta é acionada **sob demanda** quando a vitrine é aberta ou quando o usuário solicita atualização.

```text
  16 Lojas & Redes (7 Oficiais VTEX públicas + 9 Varejistas/Afiliados)
          ▲
          │ coleta paralela sob demanda (POST /ofertas/coletar-e-filtrar)
┌─────────┴────────────────────────┐     POST /api/v1/filter/offers:evaluate-batch
│ 1. api-busca (:8080)             │ ────────────────────────────────────────────────┐
│    Spring Boot 3.5.16 / Java 25  │                                                 ▼
│    Raiz do repositório (./src/)  │                                 ┌───────────────────────────────┐
└─────────▲────────────────────────┘                                 │ 2. api-filtros (:8081)        │
          │                                                          │    Spring Boot 3.5.16 / Java 25│
          │         PostgreSQL Compartilhado ("catalogo")            │    ./api-filtros/             │
          │         Supabase 24h / Postgres 16 / H2 (local) ◄───────►└───────────────┬───────────────┘
          │                                ▲                                         │
          │ leitura direta (pg) ou fallback │ GET /api/v1/filter/offers              │ (opcional)
          │                                │                                         ▼
          │ POST /api/collect              ▼                         ┌───────────────────────────────┐
          └──────────────────────┌─────────────────────────┐         │ 4. api-compartilhamento       │
                                 │ 3. acho-vitrine (:3000) │         │    (:8082 - repo irmão)       │
                                 │    Node.js 22+ (ESM)    │         │    Telegram / WhatsApp        │
                                 └─────────────────────────┘         └───────────────────────────────┘
```

---

## 2. Mapa de Módulos e Stack Técnica

| Módulo | Caminho no Repositório | Stack | Porta | Responsabilidade Principal | Banco / Migração |
|---|---|---|---|---|---|
| **1. `api-busca`** | `./src/` (`pom.xml` na raiz) | Java 25 LTS, Spring Boot 3.5.16, Spring Data JPA, Actuator | `:8080` | Gestão de catálogo próprio (produtos, estoque, promoções, preço final) + orquestrador paralelo de 16 conectores varejistas, deduplicação e envio à `api-filtros`. | PostgreSQL / H2 (`JPA_DDL_AUTO`, padrão `update`) |
| **2. `api-filtros`** | `./api-filtros/` | Java 25 LTS, Spring Boot 3.5.16, Spring Data JPA, Flyway, Actuator | `:8081` | Recebe lotes idempotentes, calcula custo efetivo BRL, aplica motor antifraude contra mediana de 30 dias, calcula `qualityScore` (0–100), persiste histórico e expõe ofertas/fila. | PostgreSQL / H2 com Flyway (`V1`–`V6`, histórico em `flyway_schema_history_filtros`, `validate`/`none` configurável em prod) |
| **3. `acho-vitrine`** | `./acho-vitrine/` | Node.js 22+ (ES Modules, `node:http` nativo + `pg`), HTML/CSS/JS vanilla em `public/` | `:3000` | BFF/Proxy seguro (oculta URLs internas e `X-Internal-Api-Key`), lê ofertas aprovadas (DB direto ou HTTP), aciona coleta em tempo real, gera links Amazon SiteStripe e serve a UI. | Leitura direta opcional no PostgreSQL 24h via `pg` (`src/db.mjs`) |
| **4. `api-compartilhamento`** | `../api-compartilhamento` *(repositório irmão, fora deste workspace)* | Serviço externo opcional (profile `share` no `docker-compose.yml`) | `:8082` | Consome fila de ofertas aprovadas para envio automático em canais Telegram / WhatsApp. | Compartilha o banco `catalogo` |

---

## 3. Como Cada Módulo Funciona por Dentro

### 3.1. `api-busca` (`src/main/java/com/ecommerce/catalogo/`)

Dividida em **dois domínios** no mesmo serviço:

1. **Domínio de Catálogo e Gestão Interna:**
   - **Entidades (`model/`):** `Produto` (herança com `ProdutoFisico` e `ProdutoDigital`), `Estoque`, `Promocao` com padrão Strategy via `RegraDesconto` (`DescontoPercentual`, `DescontoQuantidade`, `CupomPromocional`), `Catalogo` e `CatalogoProduto`.
   - **Serviços (`service/`):** `ProdutoService`, `EstoqueService` (usa atualizações atômicas `reservarAtomicamente` / `reporAtomicamente` em `EstoqueRepository` contra *lost updates*, mantendo `buscarComLock` com `PESSIMISTIC_WRITE`), `PromocaoService`, `PrecoFinalService`, `CatalogoService`.
   - **Controllers (`controller/`):** `ProdutoController` (`/produtos`), `EstoqueController` (`/estoque`), `PromocaoController` (`/promocoes`), `PrecoFinalController` (`/produtos/{sku}/preco-final`), `CatalogoController` (`/catalogos`).

2. **Motor de Busca Multi-Varejista (`integration/`):**
   - **Orquestração (`OfferSearchOrchestratorService`):** consulta em paralelo os conectores habilitados usando `CompletableFuture` (`connectorSearchExecutor`) com timeout de 25s por conector e isolamento de falhas parciais (se uma loja cair, as outras continuam).
   - **16 Varejistas suportados (`RetailerId` + `ConnectorRegistry`):**
     - **7 Lojas Oficiais Públicas VTEX** (API pública Catalog System, sem necessidade de chave privada): `SAMSUNG`, `MOTOROLA`, `ACER`, `ELECTROLUX`, `POLISHOP`, `OSTER`, `PHILCO` (`VtexPublicRetailerConnector`).
     - **9 Varejistas / Redes de Afiliados:** `SHOPEE` (GraphQL Open API), `ALIEXPRESS` (AE-Affiliate Open Platform), `MERCADO_LIVRE` (REST OAuth2), `AMAZON` (Creators API OAuth2 + fluxo manual/SiteStripe em `/ofertas/amazon/sitestripe*`), `MAGALU`, `KABUM`, `CASAS_BAHIA`, `AMERICANAS`, `NETSHOES` (via Lomadee v3 e conectores híbridos `KabumHybridConnector`, `AmericanasHybridConnector`).
   - **Resiliência, Normalização e Deduplicação:**
     - `ConnectorResilienceExecutor`: timeout, retry com backoff e circuit breaker por varejista.
     - `PriceAndCurrencyNormalizer`: conversão USD → BRL (`CURRENCY_USD_BRL_RATE`) e estimativa de imposto de importação.
     - `OfferDeduplicator`: deduplicação intra-loja e cross-loja com TTL em memória (`INTEGRATION_DEDUP_TTL_MINUTES`, padrão `360`), além de controle de itens já despachados para evitar reenvios repetidos (ignorado quando `forcarAtualizacao=true`).
     - `FilterServiceClient`: envia lotes (`POST /api/v1/filter/offers:evaluate-batch`) com `X-Idempotency-Key`, `X-Correlation-Id`, `X-Internal-Api-Key`, retry curto para *cold start* e degradação graciosa se a `api-filtros` estiver desabilitada ou indisponível.
     - `LocalPipelineSimulatorsServer`: simulador local embutido opcional para desenvolvimento sem subir serviços externos.
   - **Regras de Coleta, Deduplicação e Guard Amazon SiteStripe:**
     - `BuscaOfertaController` usa `limite` padrão `50` (máx. `100`) e `OfferSearchOrchestratorService` despacha até `500` ofertas em `forceRefresh` (com chunking seguro ≤ 200 por requisição HTTP em `FilterServiceClient`).
     - `OfferDeduplicator` deduplica intra-loja por `(retailer, externalId, sha256(urlAffiliate))` e cross-store apenas por EAN/GTIN verificado (`EAN-...`), nunca descartando ofertas legítimas com mesmo título e `externalId` distinto.
     - **Amazon SiteStripe & Busca Pública (`AmazonConnector` + `amazon-sitestripe-catalog.json`):** catálogo curado com 50 ofertas reais verificadas + busca pública controlada em `amazon.com.br/s?k=...` (gzip, 4s timeout, abort imediato em CAPTCHA/anti-bot), sempre com `RETAILER_AMAZON_PARTNER_TAG` validada por `FilterServiceClient`; em `forceRefresh=true`, `OfferSearchOrchestratorService` intercala ofertas por loja em *round-robin* até o teto de `500` itens (com peso configurável para Shopee via `RETAILER_SHOPEE_ROUND_ROBIN_WEIGHT`, padrão `3`).
     - **Shopee SiteStripe, Imagens & Lote 12.12 (`ShopeeConnector` + `scripts/shopee-import.mjs`):** sem Open API, usa catálogo curado (`shopee-affiliate-catalog.json`) + ofertas em memória recebidas via `POST /ofertas/shopee/manual` e `POST /ofertas/shopee/manual/lote` (máx. 100 itens por lote, com validação de imagem/estoque/desconto 10–90% e tag `12.12` → `SHOPEE_CURATED_12_12`); `normalizeShopeeImageUrl` converte hashes/URLs relativas/`cf.shopee.*` para `https://down-br.img.susercontent.com/file/...` e bloqueia SSRF.
     - **Invariante Amazon SiteStripe:** `FilterServiceClient` aplica guard obrigatório antes do envio à `api-filtros` — toda oferta `AMAZON` precisa ter `urlAffiliate` válida com a tag configurada em `RETAILER_AMAZON_PARTNER_TAG`; quando inválida, reconstrói via `AmazonConnector` ou exclui do lote logando `X-Correlation-Id`.
     - **Cupons Amazon:** extraídos via Creators API (`Offers.Listings.Promotions`), parsing controlado do HTML no `fetchLiveSnapshot` (abortando em CAPTCHA/anti-bot, fallback `null`) ou payload SiteStripe manual.
     - `GET /ofertas/busca` — Busca agregada (opcionalmente envia para filtro com `enviarParaFiltro=true`).
     - `POST /ofertas/coletar-e-filtrar` — Coleta nas lojas e despacha o lote diretamente à `api-filtros` (suporta `forcarAtualizacao=true`).
     - `GET /ofertas/{loja}/{idExterno}` — Revalidação unitária de oferta na loja.
     - `GET /ofertas/amazon/sitestripe-busca` e `POST /ofertas/amazon/sitestripe` — Geração de links de busca e cadastro manual de ofertas Amazon SiteStripe.
     - `GET /lojas`, `GET /lojas/health`, `GET /lojas/{loja}/health`, `PATCH /lojas/{loja}/ativar`, `PATCH /lojas/{loja}/desativar`, `PATCH /lojas/{loja}/modo` — Gestão operacional e alternância `REAL`/`SANDBOX`.

---

### 3.2. `api-filtros` (`api-filtros/src/main/java/com/ecommerce/filtros/`)

Serviço responsável por receber ofertas normalizadas (`UnifiedOfferDto`), validar autenticidade do desconto, pontuar e persistir no banco compartilhado.

1. **Motor Antifraude e Qualidade (`OfferQualityFilterEngine` + `PriceStatisticsCalculator`):**
   - **Bloqueio de Sandbox em Produção:** se `filter.rules.block-sandbox-offers=true` e `dataSourceMode == SANDBOX`, rejeita com `SANDBOX_OFFER_NOT_PUBLISHABLE`.
   - **Loja Ativa & Expiração:** verifica `loja_parceira.ativa` (`STORE_DISABLED`) e `expiresAt` (`OFFER_ALREADY_EXPIRED`).
   - **Segurança da URL de Afiliado (anti-SSRF):** `isValidAffiliateUrl` aceita apenas `http`/`https` sem `userInfo` e bloqueia `localhost`, `.local`, `.internal`, `.localdomain`, `metadata.google.internal` e IPs privados/loopback/link-local/multicast/CGNAT (`MISSING_OR_INVALID_AFFILIATE_URL`).
   - **Cortes Mínimos Configuráveis (`FilterProperties`):**
     - Preço válido e custo efetivo mínimo (`minEffectivePriceBrl`, padrão `R$ 5,00`).
     - Estoque (`inStock == true` e `availableQuantity >= minStock`, padrão env `FILTER_MIN_STOCK: 1`, fallback Java `3`).
     - Avaliação mínima do produto (`averageStars >= minRating`, padrão env `FILTER_MIN_RATING: 4.0`, fallback Java `4.2`) e bloqueio de reputações ruins (`RED`, `ORANGE`, `LOW`, `BAD`, `SUSPENDED`, `BLOCKED`).
     - Para `SHOPEE`, exige `imageUrl` HTTPS válida e não-SSRF (`MISSING_OR_INVALID_IMAGE_URL`).
     - Desconto anunciado acima de `maxAnnouncedDiscountPct` (`90%`) é sinalizado como suspeito (`SUSPECTED_FAKE_DISCOUNT_ABOVE_90PCT`).
   - **Regra "Metade do Dobro" & Custo Efetivo BRL:**
     - `computeEffectiveCostBrl`: `currentPrice + estimatedImportTax + minShippingCost (se não for frete grátis) - cupom válido`.
     - **Com histórico de 30 dias (`historico_preco_oferta`):** compara o custo efetivo atual contra a **mediana de 30 dias**. Exige desconto real ≥ `minRealDiscountPct` (padrão env `FILTER_MIN_REAL_DISCOUNT_PCT: 10%`, fallback Java `15%`, ou `descontoMinimoOverride` da loja). Há exceção controlada quando o custo efetivo não ultrapassa a mediana com tolerância (`FILTER_HISTORY_PRICE_TOLERANCE_PCT`, padrão `2.0%`), o `originalPrice` não está inflado (≤ 1,02x a mediana dos originais) e o desconto vs. original atinge o mínimo (`realDiscountVerified=true` só se `< mediana`). Caso contrário, rejeita com `FAKE_DISCOUNT_DETECTED`.
     - **Sem histórico (*cold-start*):** exige mínimo de avaliações (`FILTER_MIN_REVIEWS_NO_HISTORY: 3`, fallback Java `5`, dispensado se `isOfficialStore=true`) e desconto efetivo sobre `originalPrice` ≥ `coldStartMinDiscountPct` (`FILTER_COLD_START_MIN_DISCOUNT_PCT: 10%`, fallback Java `15%`). Mantém `realDiscountVerified=false` até haver mediana de 30 dias.
   - **Cálculo de `qualityScore` (`0` a `100`):**
     - Desconto real/efetivo: até **40 pts** (teto em 50% de desconto).
     - Prova social: estrelas (até **15 pts**) + volume de vendas/reviews (até **10 pts**).
     - Confiança da loja/vendedor (até **12 pts**, incluindo `10 pts` para vendedores `PREFERRED`/`PREFERIDO`) + fulfillment premium (`FULL`, `PRIME`, `SHOPEE_XPRESS`, `ALIEXPRESS_CHOICE`, `MAGALU_ENTREGAS`, até **8 pts**).
     - Bônus (até **15 pts**): frete grátis (`+6`), cupom (`+4`), preço Pix menor que o atual (`+2`), menor preço dos últimos 90 dias (`+3`).
     - Ofertas rejeitadas recebem teto de score `39.99` (ou `0.00` para preço/estoque/sandbox inválidos).

2. **Idempotência e Auditoria (`FilterBatchEvaluationService`):**
   - Usa o header `X-Idempotency-Key` na tabela `lote_avaliacao_filtro` para evitar reprocessamento duplicado de lotes, gravando a resposta completa e cada decisão individual em `item_avaliacao_filtro`.

   - **Endpoints de Consulta e Gestão (`FilterEvaluationController`):**
     - `GET /api/v1/filter/offers` — Listagem paginada com filtros (`status`, `retailer` multi-select, `category` multi-select com slugs da taxonomia oficial, `mode`, `minScore`, `minPrice`, `maxPrice`, `onlyInStock`, `onlyNotExpired`, `onlyFreeShipping`, `onlyWithCoupon`, `search`) e ordenação (`sort=recent|price_asc|price_desc|score|discount`).
     - `OfertaFiltradaResponse` expõe `canonicalCategory`, `couponCode`, `couponDescription`, `couponType`, `couponDiscountValue`, `createdAt`, `updatedAt`, `collectedAt`, `evaluatedAt`, `expiresAt`.
   - **Taxonomia oficial de 13 categorias (`CategoryTaxonomy`):** `tecnologia`, `informatica`, `computadores`, `celulares-e-smartphones`, `games`, `eletrodomesticos`, `casa-e-decoracao`, `audio-e-video`, `moda`, `beleza`, `esporte-e-lazer`, `ferramentas`, `outros`.
   - **Contrato HTTP/DB para `api-compartilhamento` (serviço 4, fora deste workspace):**
     - Payload de publicação (`ShareServiceClient` → `POST /api/v1/share/publish`): envia `UnifiedOfferDto` incluindo `category.canonicalCategory` (13 slugs), `coupon` (`code`, `discountDescription`, `discountValue`, `discountType`, `validUntil`), além de `timestamps`.
     - Leitura direta/REST (`GET /api/v1/filter/queue/ready` / tabela `oferta_externa`): expõe `categoria_canonica` (`canonicalCategory`), `codigo_cupom`/`descricao_cupom`/`tipo_cupom`/`valor_cupom`, `criado_em` (`createdAt`) e `atualizado_em` (`updatedAt`).
   - `GET /api/v1/filter/offers/{id}`, `GET /api/v1/filter/offers/by-store/{retailer}/{externalId}`, `GET /api/v1/filter/offers/{id}/price-history`.
   - `GET /api/v1/filter/queue/ready` e `PATCH /api/v1/filter/offers/{id}/publication-status`.
   - `GET /api/v1/filter/batches/{batchId}`, `GET /api/v1/filter/stores`, `PATCH /api/v1/filter/stores/{retailer}`, `GET /api/v1/filter/metrics/summary`.
   - `GET /api/filtros/health` e `GET /actuator/health`.

---

### 3.3. `acho-vitrine` (`acho-vitrine/`)

Servidor Node.js ES Modules que atua simultaneamente como servidor de arquivos estáticos (`public/`) e **BFF / Proxy seguro** para o navegador.

1. **Rotas de API (`server.mjs`):**
    - `GET /api/offers`:
      1. Aceita `sort` (`recent` padrão | `price_asc` | `price_desc` | `score` | `discount`), `minPrice`, `maxPrice`, `minScore`, `onlyInStock`, `onlyNotExpired`, `onlyFreeShipping`, `onlyWithCoupon`, `campaign`, `retailer` (multi-select), `category` (multi-select), `search`.
      2. Calcula no servidor (`src/adapter.mjs`) o selo `freshnessBadge` (`NOVO` / `ATUALIZADO` / `null`) usando `VITRINE_FRESHNESS_HOURS` (padrão `24`), o selo `campaignBadge` (`12.12` via `SHOPEE_CAMPAIGN_1212`, padrão `auto`, ou `SHOPEE_CURATED_12_12`), normaliza URLs de imagem da Shopee e retorna `categoryCounts`.
      3. Se o pool `pg` estiver configurado (`src/db.mjs`), lê ofertas aprovadas diretamente do PostgreSQL 24h (`source: 'direct-db'`); caso falhe ou não esteja configurado, consulta `api-filtros` via HTTP com retry para *cold start* (`source: 'api-filtros'`), com cache `CACHE_MS`, *stale-while-revalidate* `STALE_MAX_MS`, fallback `lastGoodResponse` e `demoSnapshot()`.
    - `GET /api/amazon/go` e `POST /api/amazon/sitestripe-link`:
      - Toda geração de links Amazon SiteStripe (`src/amazon.mjs`) ocorre exclusivamente no servidor usando `RETAILER_AMAZON_PARTNER_TAG` (que **nunca** é exposta em `/api/offers`, `/health` ou `public/`).
   - `POST /api/collect`:
     - Protegido por rate limit por IP (`COLLECT_RATE_MAX`, padrão `25`/min) e cooldown de servidor (`COLLECT_COOLDOWN_MS`), além de coalescência de requisições concorrentes (`collectInflight`).
     - Quando recebe `?termo=...` (busca explícita de produto), normaliza variações comuns (`airfyers` → `air fryer`, `mouse pads` → `mousepad`, `tvs` → `smart tv`), usa fila e cooldown isolados por termo (não bloqueados pela coleta geral em segundo plano), aciona `POST /ofertas/coletar-e-filtrar` na `api-busca`, invalida o cache e retorna as ofertas atualizadas junto com o resumo (`collection`).
   - `POST /api/amazon/sitestripe-link`:
     - Rate limit por IP (`LINK_RATE_MAX`, padrão `40`/min).
     - Aceita termo, ASIN ou URL HTTPS da Amazon Brasil (`amazon.com.br`, `www.amazon.com.br`, `amzn.to`, `a.co`), expande links curtos `a.co` com validação de hosts permitidos e retorna URL afiliada (`tag` configurada) + texto/link de compartilhamento WhatsApp.
   - `GET /api/img-proxy`: proxy seguro restrito a imagens HTTPS da Shopee (`susercontent.com`, `*.susercontent.com`, `cf.shopee.com.br`, `cf.shopee.sg`, anti-SSRF, máx. 4 MB), usado como fallback automático antes do placeholder visual em `public/app.js`.
   - `GET /health`: retorna status, modo (`live`/`demo`), conexão com banco direto e `api-busca`, config Amazon e política de refresh.

2. **Adaptação, Domínio e Segurança:**
   - `src/adapter.mjs`: normaliza registros do banco ou da `api-filtros` para o formato da vitrine e contabiliza rejeições de contrato.
   - `public/domain.js`: regras compartilhadas entre servidor e browser (sanitização `safeLink`, formatação de preço/desconto e filtros de UI; geração de links Amazon SiteStripe isolada no servidor em `src/amazon.mjs`).
   - **Headers de Segurança:** `Content-Security-Policy` restritiva (`script-src 'self'; style-src 'self'`), `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, compressão `gzip` e leitura de JSON limitada a 4096 bytes.

---

## 4. Fluxos End-to-End Principais

1. **Abertura da Vitrine e Coleta em Tempo Real:**
   `Browser` → `GET /api/offers` (`acho-vitrine`) entrega rapidamente ofertas já persistidas no PostgreSQL 24h (ou `api-filtros`) → `Browser` / usuário aciona `POST /api/collect` → `acho-vitrine` chama `POST /ofertas/coletar-e-filtrar` (`api-busca`) → `OfferSearchOrchestratorService` consulta os conectores habilitados em paralelo, normaliza e deduplica → `FilterServiceClient` envia para `POST /api/v1/filter/offers:evaluate-batch` (`api-filtros`) → `OfferQualityFilterEngine` aprova/rejeita e grava em `oferta_externa` + `historico_preco_oferta` → `acho-vitrine` invalida cache e lê o catálogo atualizado.
2. **Avaliação Unitária / Amazon SiteStripe:**
   Usuário cola URL/ASIN/termo na ferramenta Amazon → `POST /api/amazon/sitestripe-link` (`acho-vitrine`) gera URL com `partnerTag` ou `POST /ofertas/amazon/sitestripe` (`api-busca`) envia oferta manual diretamente ao lote da `api-filtros`.
3. **Gestão de Catálogo Próprio:**
   Chamadas autenticadas para `/produtos`, `/estoque`, `/promocoes`, `/catalogos` e `/produtos/{sku}/preco-final` na `api-busca` manipulam produtos próprios locais no banco `catalogo`.

---

## 5. Banco de Dados e Migrações

Os serviços compartilham o mesmo banco PostgreSQL (`catalogo` por padrão):

- **Esquema da `api-busca` (JPA `ddl-auto=update`):** tabelas locais de catálogo próprio (`produto`, `produto_fisico`, `produto_digital`, `estoque`, `promocao`, `desconto_percentual`, `desconto_quantidade`, `cupom_promocional`, `catalogo`, `catalogo_produto`).
- **Esquema da `api-filtros` (Flyway com `flyway_schema_history_filtros`):**
  - `V1__create_filter_schema.sql`: cria `loja_parceira`, `oferta_externa` (chave única `(id_loja, id_externo)`), `historico_preco_oferta`, `lote_avaliacao_filtro` (`chave_idempotencia` única) e `item_avaliacao_filtro`.
  - `V2__seed_partner_stores.sql` e `V4__seed_vtex_official_stores.sql`: seed das lojas parceiras e das 7 lojas oficiais VTEX.
  - `V3__postgresql_extensions_and_indexes.sql`: extensões/índices específicos de PostgreSQL (`pg_trgm`).
  - `V5__enable_rls_and_lockdown_public_tables.sql`: ativa RLS e restringe acesso público nas tabelas no Supabase.
  - `V6__add_criado_em_and_normalize_categoria.sql`: adiciona `criado_em` em `oferta_externa`, normaliza `categoria_canonica` para os 13 slugs oficiais e cria índices para `atualizado_em` e `categoria_canonica` (portável em PostgreSQL e H2).

> **Ponto crítico:** `api-filtros` usa `FILTER_JPA_DDL_AUTO=validate` em produção/Docker e suporta H2 (`MODE=PostgreSQL`) no perfil `local`. Toda alteração de entidade JPA na `api-filtros` **exige** uma nova migration Flyway (`V6__...`) compatível com PostgreSQL e H2 (em `db/migration/common`) ou específica de PostgreSQL (em `db/migration/postgresql`).

---

## 6. Segurança, Contratos e Variáveis de Ambiente

- **Autenticação Interna (`InternalApiKeyAuthFilter`):** presente tanto na `api-busca` (protege `/produtos`, `/estoque`, `/promocoes`, `/catalogos`, `/ofertas`, `/lojas`) quanto na `api-filtros` (protege `/api/v1/filter/**`). Valida `X-Internal-Api-Key` em tempo constante (`MessageDigest.isEqual`) e propaga `X-Correlation-Id` no MDC dos logs.
  - Em `local`, se a chave estiver vazia e `internal.auth.require-key=false`, a validação é liberada para facilitar testes locais; em produção, configure `INTERNAL_AUTH_REQUIRE_KEY=true` e as chaves compartilhadas.
- **Principais Variáveis de Ambiente (`.env.example` / `application.properties`):**
  - **Banco / Infra:** `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `FILTER_DB_URL`, `DATABASE_URL` (para leitura direta na vitrine).
  - **Segurança:** `FILTER_INTERNAL_API_KEY`, `SEARCH_INTERNAL_API_KEY`, `INTERNAL_AUTH_REQUIRE_KEY`.
  - **Integração Busca → Filtros:** `FILTER_API_ENABLED`, `FILTER_API_BASE_URL`, `FILTER_API_KEY`.
  - **Regras Antifraude (`api-filtros`):** `FILTER_BLOCK_SANDBOX_OFFERS`, `FILTER_MIN_REAL_DISCOUNT_PCT`, `FILTER_COLD_START_MIN_DISCOUNT_PCT`, `FILTER_MAX_ANNOUNCED_DISCOUNT_PCT`, `FILTER_MIN_RATING`, `FILTER_MIN_STOCK`, `FILTER_MIN_REVIEWS_NO_HISTORY`, `FILTER_MIN_EFFECTIVE_PRICE_BRL`, `FILTER_DEFAULT_EXPIRATION_HOURS`, `FILTER_HISTORY_DEDUP_MINUTES`.
  - **Conectores (`api-busca`):** flags `RETAILER_<LOJA>_ENABLED`, `RETAILER_<LOJA>_SANDBOX_MODE` e credenciais de Shopee, AliExpress, Mercado Livre, Amazon (`RETAILER_AMAZON_PARTNER_TAG`), Lomadee e Awin.
  - **Vitrine (`acho-vitrine`):** `API_URL` / `FILTER_SERVICE_URL`, `SEARCH_SERVICE_URL`, `API_KEY`, `SEARCH_API_KEY`, `CACHE_MS`, `STALE_MAX_MS`, `COLLECT_COOLDOWN_MS`, `AUTO_COLLECT_INTERVAL_MS`.

---

## 7. Como Rodar e Testar

### Docker Compose (stack completo com PostgreSQL 16 e Redis 7)
```powershell
Copy-Item .env.example .env
# Preencha POSTGRES_PASSWORD e FILTER_INTERNAL_API_KEY no .env
docker compose up -d --build
```

### Rodar Localmente (sem Docker, perfil `local` com H2 em memória)
Requer **JDK 25 LTS** e **Node.js 22+**:
```powershell
# Terminal 1 — API de Filtros (:8081)
$env:JAVA_HOME = "C:\Program Files\Java\jdk-25.0.4"
cd api-filtros
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"

# Terminal 2 — API de Busca & Catálogo (:8080)
$env:JAVA_HOME = "C:\Program Files\Java\jdk-25.0.4"
$env:FILTER_API_ENABLED = "true"
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"

# Terminal 3 — Vitrine Achô (:3000)
cd acho-vitrine
npm ci
$env:API_URL = 'http://localhost:8081/api/v1/filter/offers?status=APPROVED&onlyNotExpired=true&onlyInStock=true&size=100'
$env:SEARCH_SERVICE_URL = 'http://localhost:8080'
npm start
```

### Testes Automatizados (Execute após mudanças!)
```powershell
# 1. API de Busca & Catálogo
.\mvnw.cmd -B test

# 2. API de Filtros
.\mvnw.cmd -f api-filtros/pom.xml -B test

# 3. Vitrine Achô (verificação de sintaxe + testes unitários/segurança)
cd acho-vitrine; npm run build; npm test
```

---

## 8. Regras de Ouro e Invariantes do Projeto

1. **Coexistência no mesmo banco (`catalogo`):** nunca altere a tabela `flyway_schema_history_filtros` nem mude `api-filtros` para `ddl-auto=update` em produção; alterações de schema na `api-filtros` precisam de nova migration Flyway compatível com H2 e PostgreSQL.
2. **Segredo no servidor apenas:** nunca exponha `X-Internal-Api-Key`, `DATABASE_URL` ou URLs internas de serviços no código de `acho-vitrine/public/`. Toda comunicação passa por `acho-vitrine/server.mjs`.
3. **Contrato `UnifiedOffer` sincronizado:** campos alterados em `UnifiedOffer` (`api-busca`), `UnifiedOfferDto` (`api-filtros`), `OfertaFiltradaResponse` (`api-filtros`) ou `acho-vitrine/src/adapter.mjs` (e `src/db.mjs` se ler diretamente do banco) devem ser atualizados em conjunto e validados pelos testes dos 3 módulos.
4. **Proteção contra dados falsos e SSRF:** nunca desative `blockSandboxOffers` em `prod` nem remova a validação anti-SSRF de `urlAffiliate` em `OfferQualityFilterEngine`.
5. **Minimalismo da `acho-vitrine`:** o front-end/BFF usa Node.js puro (ESM + `node:http` + `pg`) e JS/CSS vanilla sem bundler. Não introduza frameworks pesados sem pedido explícito.
6. **Escopo do repositório:** `api-compartilhamento` (Serviço 4) fica em `../api-compartilhamento` (fora deste workspace); mudanças nela só podem ser documentadas ou preparadas via contrato HTTP/DB.

---

## 9. Guia Prático: Como Escrever Prompts Melhores para Mim

Sempre que iniciar uma conversa nova ou pedir uma mudança grande, comece citando **`@CONTEXTO_SISTEMA.md`** e use um dos templates abaixo. Quanto mais claros forem **módulo alvo**, **comportamento atual vs. desejado** e **critérios de aceite**, mais rápido e assertivo será o resultado.

### Template 1 — Nova Funcionalidade / Regra de Negócio
```markdown
Leia @CONTEXTO_SISTEMA.md para contexto do projeto Achô.

Quero implementar uma nova funcionalidade:
- **Módulo(s) afetado(s):** [ex.: api-busca / api-filtros / acho-vitrine / banco]
- **Objetivo:** [o que precisa existir e por quê]
- **Regras de negócio / contrato:** [campos novos, validações, endpoints, impacto no UnifiedOffer ou UI]
- **Restrições:** [ex.: manter compatibilidade com perfil local H2, não quebrar adapter da vitrine]
- **Como validar:** rodar os testes dos módulos afetados (`mvnw test` / `npm test`).
```

### Template 2 — Correção de Bug
```markdown
Leia @CONTEXTO_SISTEMA.md. Estou com um bug no sistema Achô:
- **Módulo / Tela / Endpoint:** [ex.: POST /api/collect na acho-vitrine ou GET /ofertas/busca]
- **Comportamento atual (erro):** [cole aqui o erro HTTP, log, stack trace ou o que aparece na tela]
- **Comportamento esperado:** [o que deveria acontecer]
- **Ambiente:** [ex.: local com H2 / Docker / Produção Vercel + Supabase]
- **Peço que:** investigue a causa raiz, corrija com alteração mínima e adicione teste de regressão.
```

### Template 3 — Novo Conector de Varejista ou Ajuste em Conector
```markdown
Leia @CONTEXTO_SISTEMA.md (seção 3.1). Quero [adicionar/ajustar] um conector na `api-busca`:
- **Loja / Rede:** [ex.: Kabum, Mercado Livre, nova loja VTEX pública]
- **Tipo de integração:** [VTEX público / API oficial com OAuth / API key]
- **Campos e regras específicas:** [ex.: mapeamento de preço Pix, cupom, frete, categoria]
- **Configuração:** adicionar flags `enabled` e `sandbox-mode` em `application.properties` e `.env.example`, além de seed na `api-filtros` (nova migration Flyway) se for uma nova loja em `RetailerId`.
```

### Template 4 — Ajuste no Motor Antifraude, Score ou Banco de Dados
```markdown
Leia @CONTEXTO_SISTEMA.md (seções 3.2 e 5). Preciso ajustar a `api-filtros`:
- **Regra / Pontuação a alterar:** [ex.: peso do frete grátis no qualityScore, regra de cold-start, novo motivo de rejeição]
- **Impacto no banco:** [nenhum / nova coluna em `oferta_externa` -> criar migration Flyway compatível com PostgreSQL e H2]
- **Impacto na vitrine:** [verificar se `OfertaFiltradaResponse`, `src/db.mjs` e `src/adapter.mjs` precisam ser atualizados]
- **Validação:** atualizar/criar testes em `OfferQualityFilterEngineTest` e `FilterApiIntegrationTest`.
```

### Template 5 — Melhoria de UX/UI ou Proxy na `acho-vitrine`
```markdown
Leia @CONTEXTO_SISTEMA.md (seção 3.3). Quero melhorar a `acho-vitrine`:
- **Área:** [ex.: layout dos cards, filtros na UI, rota /api/offers, ferramenta Amazon SiteStripe]
- **O que mudar:** [descreva o comportamento visual ou de API desejado]
- **Invariantes:** manter JS/CSS vanilla sem novas dependências npm, respeitar CSP (`script-src 'self'`, `style-src 'self'`) e não expor chaves internas no front-end.
- **Validação:** rodar `npm run build` e `npm test` em `acho-vitrine/`.
```
