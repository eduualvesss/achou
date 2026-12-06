# Achô — Plataforma de Gestão, Busca, Filtragem Antifraude e Vitrine de Promoções

O **Achô** é um ecossistema completo para coleta multi-varejista em tempo real, validação antifraude de descontos ("Metade do Dobro") com série temporal de preços e exibição pública de ofertas em vitrine web.

- **Vitrine em Produção:** https://acho-ofertas.vercel.app
- **Repositório:** https://github.com/eduualvesss/acho

## Arquitetura do Ecossistema

```text
  Lojas Oficiais & Varejistas (Samsung, Motorola, Acer, Electrolux, Polishop, Oster, Philco + Afiliados)
          ▲
          │ coleta em tempo real ao abrir a vitrine (POST /ofertas/coletar-e-filtrar)
┌─────────┴─────────────────────┐     POST /api/v1/filter/offers:evaluate-batch
│ 1. API de Catálogo & Busca    │ ──────────────────────────────────────────────┐
│    Spring Boot 3.5 / Java 25  │                                               ▼
│    Porta :8080 (raiz)         │                               ┌───────────────────────────────┐
└─────────▲─────────────────────┘                               │ 2. API de Filtros Antifraude  │
          │                                                     │    Spring Boot 3.5 / Java 25  │
          │         Supabase PostgreSQL 17 (24h separado) ◄────►│    Porta :8081 (api-filtros/) │
          │         (ou PostgreSQL 16 + Flyway local)           └───────────────┬───────────────┘
          │                                                                     │ GET /api/v1/filter/offers
          │ POST /api/collect                                                   ▼
          └─────────────────────────────────────────────────────┌───────────────────────────────┐
                                                                │ 3. Vitrine Achô               │
                                                                │    Node.js 22+ (sem deps)     │
                                                                │    Porta :3000 (acho-vitrine) │
                                                                └───────────────────────────────┘
```

- **Banco de Dados 24h Independente (Supabase PostgreSQL):** hospedado fora da Vercel para manter o histórico de preços (30d/90d) e as ofertas persistidas continuamente disponíveis 24h.
- **APIs sob demanda (Vercel Container Services):** `api-busca` e `api-filtros` não rodam cron contínuo; entram em ação automaticamente quando a **Vitrine Achô** é aberta (`POST /api/collect` → `POST /ofertas/coletar-e-filtrar` → `POST /api/v1/filter/offers:evaluate-batch`), buscando promoções reais em tempo real e atualizando a tela sem reload.

## Módulos do Repositório

| Módulo | Caminho | Stack | Porta | Responsabilidade |
|---|---|---|---|---|
| **API de Catálogo & Busca** | `./src/` | Java 25 LTS, Spring Boot 3.5.16, JPA | `:8080` | CRUD de produtos (`FISICO`/`DIGITAL`), estoque com lock pessimista, promoções (Strategy), catálogos e orquestrador paralelo de 16 conectores (7 lojas oficiais públicas VTEX + 9 redes de afiliados) com deduplicação e circuit breaker. |
| **API de Filtros Antifraude** | [`api-filtros/`](api-filtros/README.md) | Java 25 LTS, Spring Boot 3.5.16, Flyway | `:8081` | Recebe lotes via `X-Idempotency-Key`, calcula custo efetivo BRL, combate falsos descontos contra mediana de 30 dias, calcula `qualityScore` (`0–100`) e expõe fila e ofertas aprovadas. |
| **Vitrine Achô** | [`acho-vitrine/`](acho-vitrine/README.md) | Node.js 22+ (ES Modules, zero deps) | `:3000` | Proxy seguro (oculta URLs internas e `X-Internal-Api-Key`), aciona coleta em tempo real ao abrir a vitrine (`POST /api/collect`), adapta contratos e exibe ofertas com filtros e favoritos. |

## Como Rodar

### Opção 1: Docker Compose (stack completo)

```powershell
Copy-Item .env.example .env
# Edite POSTGRES_PASSWORD e FILTER_INTERNAL_API_KEY no .env
docker compose up -d --build
```

Serviços expostos:
- **Vitrine Achô:** http://localhost:3000
- **API de Busca & Catálogo:** http://localhost:8080 (`/actuator/health`)
- **API de Filtros Antifraude:** http://localhost:8081 (`/actuator/health`)

### Opção 2: Local (Windows / PowerShell sem Docker, perfil `local` com H2)

> Requer **JDK 25 LTS** e **Node.js 20+** (22/24 recomendados).

1. **Subir API de Filtros (`:8081`)** — Terminal 1:
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Java\jdk-25.0.4"
   cd api-filtros
   .\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"
   ```
2. **Subir API de Busca & Catálogo (`:8080`)** — Terminal 2:
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Java\jdk-25.0.4"
   $env:FILTER_API_ENABLED = "true"
   .\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"
   ```
   *(Para simular `:8081`/`:8082` embutidos sem subir `api-filtros/`, defina `$env:LOCAL_SIMULATORS_ENABLED = "true"` antes de iniciar.)*
3. **Subir Vitrine Achô (`:3000`)** — Terminal 3:
   ```powershell
   cd acho-vitrine
   npm ci
   $env:API_URL = 'http://localhost:8081/api/v1/filter/offers?status=APPROVED&onlyNotExpired=true&onlyInStock=true&size=100'
   $env:SEARCH_SERVICE_URL = 'http://localhost:8080'
   npm start
   ```

## Principais Endpoints

### API de Catálogo & Busca (`:8080`)
- **Produtos, Estoque, Promoções e Catálogos:** `/produtos`, `/produtos/{sku}/preco-final`, `/estoque/{sku}`, `/promocoes`, `/catalogos`
- **Busca Multi-varejista e Conectores:** `GET /ofertas/busca`, `POST /ofertas/coletar-e-filtrar`, `GET /ofertas/{loja}/{idExterno}`, `GET /lojas`, `PATCH /lojas/{loja}/ativar`, `PATCH /lojas/{loja}/modo`

### API de Filtros (`:8081`)
- `POST /api/v1/filter/offers:evaluate-batch` — Avaliação em lote idempotente
- `GET /api/v1/filter/offers` — Listagem paginada com filtros (`status`, `retailer`, `mode`, `minScore`, `onlyInStock`, `onlyNotExpired`, `search`)
- `GET /api/v1/filter/offers/{id}/price-history` — Série temporal de preços (30d/90d)
- `GET /api/v1/filter/queue/ready` e `GET /api/v1/filter/metrics/summary`

## Testes Automatizados

```powershell
# 1. API de Busca & Catálogo (Java 25)
.\mvnw.cmd -B test

# 2. API de Filtros (Java 25)
.\mvnw.cmd -f api-filtros/pom.xml -B test

# 3. Vitrine Achô (Node.js)
cd acho-vitrine; npm run build; npm test
```

## Documentação Técnica (`docs/`)

- [Modelagem Conceitual (MER / DER)](docs/modelagem-conceitual.md)
- [Modelo Físico DDL (PostgreSQL 16+)](docs/modelo-fisico.sql)
- [Arquitetura do Banco de Filtros](docs/arquitetura-banco-filtros.md)
- [Documentação da API de Filtros e Comunicação](docs/api-filtros-comunicacao-banco.md)
- [Requisitos para Rodar e Variáveis de Ambiente](docs/requisitos-para-rodar.md)
- [Pendências de Integração com Outros Serviços](docs/pendencias-outros-servicos.md)
- [Histórico de Expansão](docs/changelog-expansao.md)
