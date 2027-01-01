<div align="center">
  <a href="https://mugsun.com/en/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/logo-dark.svg" />
      <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/logo.svg" />
      <img src="https://mugsun.com/logo.svg" alt="Mugsun" width="220" />
    </picture>
  </a>

  <h1>mugsun-core</h1>

  <p><strong>Zero-intrusion shared kernel for JDK 25 + Spring Boot 4 + Jackson 3: 1 BOM, 1 zero-Spring core library, and 17 modular starters on Maven Central.</strong></p>

  <p>
    <a href="https://central.sonatype.com/artifact/com.mugsun/mugsun-bom"><img src="https://img.shields.io/maven-central/v/com.mugsun/mugsun-bom?style=flat-square&logo=apachemaven&logoColor=white&label=Maven%20Central&color=1d84ff" alt="Maven Central" /></a>
    <a href="https://github.com/mugsun/mugsun-core/releases/latest"><img src="https://img.shields.io/github/v/release/mugsun/mugsun-core?style=flat-square&color=1d84ff" alt="Release" /></a>
    <a href="https://github.com/mugsun/mugsun-core/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/mugsun/mugsun-core/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
    <a href="https://github.com/mugsun/mugsun-core/actions/workflows/repo-checks.yml"><img src="https://img.shields.io/github/actions/workflow/status/mugsun/mugsun-core/repo-checks.yml?branch=main&style=flat-square&label=Repo%20Checks" alt="Repo Checks" /></a>
    <a href="./pom.xml"><img src="https://img.shields.io/badge/JDK-25%2B-ED8B00?style=flat-square&logo=openjdk&logoColor=white" alt="JDK 25+" /></a>
    <a href="./LICENSE"><img src="https://img.shields.io/github/license/mugsun/mugsun-core?style=flat-square&color=2ea44f" alt="License: MIT" /></a>
  </p>

  <p>
    <a href="./README.md">简体中文</a> · <strong>English</strong>
    &nbsp;&nbsp;|&nbsp;&nbsp;
    <a href="https://mugsun.com/en/core/">Docs</a> ·
    <a href="#30-second-quick-start">30-Second Quick Start</a> ·
    <a href="https://central.sonatype.com/artifact/com.mugsun/mugsun-bom">Maven Central</a> ·
    <a href="https://gitee.com/mugsun/mugsun-core">Gitee Mirror</a> ·
    <a href="./CHANGELOG.md">Changelog</a>
  </p>
</div>

## 30-Second Quick Start

> Requirements: JDK 25+ · Maven 3.9+ · Spring Boot 4.1.x. This is a shared library (not runnable standalone); see [mugsun-boot](https://github.com/mugsun/mugsun-boot) for the runnable backend.

**1. Import the BOM and add only the starters you need** (published on Maven Central, no local build required):

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>com.mugsun</groupId>
      <artifactId>mugsun-bom</artifactId>
      <version>2.0.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>com.mugsun</groupId>
    <artifactId>mugsun-starter-web</artifactId>
  </dependency>
  <dependency>
    <groupId>com.mugsun</groupId>
    <artifactId>mugsun-starter-trace</artifactId>
  </dependency>
</dependencies>
```

**2. Write a minimal controller:**

```java
@RestController
@RequestMapping("/books")
public class BookController {
    private final BookService bookService;

    public BookController(BookService bookService) { this.bookService = bookService; }

    @SaCheckPermission("book:view")
    @GetMapping("/{id}")
    public R<BookVO> detail(@PathVariable Long id) {
        BookVO book = bookService.detail(id);
        if (book == null) throw new ServiceException("Book not found");
        return R.data(book);
    }
}
```

**3. Get unified `R<T>`, safe Snowflake IDs, and W3C trace propagation out of the box:**

```http
HTTP/1.1 200 OK
Content-Type: application/json
X-Trace-Id: 4bf92f3577b34da6a3ce929d0e0e4736

{
  "code": 200,
  "success": true,
  "data": { "id": "632467910326329499", "title": "The Three-Body Problem" },
  "msg": "Success",
  "dataType": null
}
```

- **Jackson 3 safe big-integer serialization**: Any `Long` or `BigInteger` outside JavaScript's `±2^53` safe range is serialized as a JSON string automatically — zero Snowflake ID precision loss in browsers.
- **Unified `R<T>` envelope & global exception mapping**: `ServiceException`, validation failures, Sa-Token `401`/`403`, duplicate-key conflicts, and uncaught exceptions (with `ErrorLogListener` hook) convert into one predictable shape.
- **W3C `traceparent` / `X-Trace-Id` propagation**: Normalizes inbound trace IDs, populates MDC and response header `X-Trace-Id`, and propagates across Servlet, WebFlux, and `RestClient`.

<details>
<summary>Global Exception Status Matrix & Local Snapshot Install</summary>

| Case | HTTP Status | `R.code` |
| --- | --- | --- |
| `ServiceException` thrown | `200` | `400` (or custom `ResultCode`) |
| Validation error / unique constraint conflict (with `mugsun-starter-mybatis`) | `400` | `400` |
| Unauthenticated / missing permission or `ForbiddenException` | `401` / `403` | `401` / `403` |
| Unknown route / unsupported HTTP method | `404` / `405` | `404` / `400` |
| Any other uncaught exception (also invokes `ErrorLogListener`) | `500` | `500` |

To test unreleased `main` commits locally, install into your local Maven repository and match the root `pom.xml` version:

```bash
git clone https://github.com/mugsun/mugsun-core.git && cd mugsun-core
mvn -B clean install -DskipTests
```

</details>

## Architecture & 19 Modules

```mermaid
flowchart LR
    app["Your Application (Spring Boot 4)"]
    bom["mugsun-bom (19 Modules + Stack Pins)"]
    web["mugsun-starter-web (Web / Security / Jackson 3)"]
    data["Data & Messaging (mybatis / datasource / cache / lock / mq / tx)"]
    cloud["Cloud & Observability (trace / observability / http / cloud)"]
    tool["mugsun-core-tool (Zero-Spring Kernel SPI)"]

    app -.->|"import BOM"| bom
    app --> web
    app --> data
    app --> cloud
    web --> tool
    data --> tool
    cloud --> tool
```

Every starter bean registers with `@ConditionalOnMissingBean` — declare your own bean of the same type and the default backs off cleanly.

| Group | Maven Artifact (`com.mugsun:*`) | Value Proposition |
| --- | --- | --- |
| **Core & BOM** | `mugsun-bom` | Pins all 19 modules plus curated Jackson 3/2, MyBatis-Flex, Sa-Token, Spring Cloud, and Resilience4j baselines |
| | `mugsun-core-tool` | Zero-Spring kernel: `R<T>`, `ResultCode`, domain exceptions, cycle-safe `TreeUtil`, and context/lookup SPIs |
| **Web & Security** | `mugsun-starter-web` | Global exception handler, Jackson 3 safe big-integer serialization, `@MugsunView` role filtering, Sa-Token auth, and SM4-GCM encryption |
| | `mugsun-starter-i18n` | Zero-config `Accept-Language` response translation with `i18n/*.properties`, `MessageProvider`, and WebFlux support |
| | `mugsun-starter-xss` | Native Jsoup XSS sanitizer for forms and inbound JSON (off by default) with 3 modes, exclusions, and `@XssIgnore` |
| | `mugsun-starter-excel` | FastExcel streaming import/export helper (`ExcelUtil`) with row-level `ExcelRowHook` |
| | `mugsun-starter-holidays` | Chinese statutory holiday and adjusted workday calendar (`HolidayCalendar`) with YAML defaults and dynamic overrides |
| **Data & Messaging** | `mugsun-starter-mybatis` | MyBatis-Flex auto-configuration, `BaseEntity` (Snowflake ID, audit fields, soft delete), and cross-dialect duplicate-key handling |
| | `mugsun-starter-datasource` | Declarative `@ReadOnly` read/write splitting, read-your-own-writes primary stickiness, replica health/lag eviction, and primary failover retry |
| | `mugsun-starter-cache` | JetCache Redis URI synthesis, non-prod Redis fallback, and non-blocking `RedisScanSupport` |
| | `mugsun-starter-lock` | `@DistributedLock` and `LockTemplate` with Redis auto-renewal (`30s` lease) and in-process fallback |
| | `mugsun-starter-mq` | Unified messaging facade (off by default): local dispatch, Redis Stream consumer groups (retry/DLQ/`XCLAIM`), and cluster broadcast |
| | `mugsun-starter-tx` | Distributed transaction facade (off by default): local tx bridge, Transactional Outbox, idempotent consumer guard, and Seata XID bridge |
| **Cloud & Observability** | `mugsun-starter-trace` | W3C `traceparent` / `X-Trace-Id` parsing and propagation across Servlet, WebFlux, MDC, and `RestClient` |
| | `mugsun-starter-observability` | Fail-closed Actuator endpoint auth filter (`ActuatorAuthFilter`) and `LogSecretsMasking` egress redaction |
| | `mugsun-starter-doc` | Zero-boilerplate SpringDoc OpenAPI 3 auto-configuration with grouping and disabled-by-default production guard |
| | `mugsun-starter-http` | Declarative `@HttpClient` on `HttpServiceProxyFactory` with timeouts, idempotent retries, and concurrency bulkhead |
| | `mugsun-starter-cloud` | Spring Cloud / Nacos / OpenFeign Jackson 3 bridge, Sentinel localized 429 handler, and prior-IP load-balancer support |
| **Testing** | `mugsun-starter-test` | Lazy singleton PostgreSQL 16 / Redis 7 Testcontainers and `AbstractIntegrationTest` harness |

<details>
<summary>Advanced Reference: SM4-GCM API Transport Encryption (@ApiDecrypt / @ApiEncrypt)</summary>

Annotate endpoints with `@ApiDecrypt` / `@ApiEncrypt` to decrypt request envelopes (`{"encryptData": "<ciphertext>"}`) and encrypt response `data` (`dataType = "ENCRYPT"`). Ciphertext layout is `base64(12-byte IV + ciphertext + 16-byte tag)`. Cross-language test vectors live in [api-crypto-vectors.json](./mugsun-starter-web/src/test/resources/crypto/api-crypto-vectors.json); see the [configuration reference](https://mugsun.com/en/boot/configuration) for full details.

| Property | Default | Notes |
| --- | --- | --- |
| `mugsun.crypto.api-key` | empty | 32 hex chars or base64 decoding to 16 bytes (generate via `openssl rand -hex 16`); invalid format fails startup |
| `mugsun.home` | `~/.mugsun` | Directory where auto-generated `api-transport.key` is persisted (set explicit key or shared volume in Docker / multi-instance deployments) |

> [!WARNING]
> Transport encryption provides payload obfuscation and does not replace HTTPS (the key is shared with the browser and ciphertext is not replay-proof).

</details>

<details>
<summary>Advanced Reference: Distributed Lock (@DistributedLock / LockTemplate)</summary>

Uses Redis automatically when present (unbounded `leaseTime` defaults to `30s` with background renewal; aspect executes outside DB transactions and supports reentrancy), falling back to an in-process lock with a startup warning when Redis is absent.

```java
@DistributedLock(key = "#orderId", waitTime = 3)
public void pay(Long orderId) { /* throws LockFailedException on contention */ }

boolean ran = lockTemplate.tryRun("job:log-clean", this::clean);
```

| Property | Default | Notes |
| --- | --- | --- |
| `mugsun.lock.type` | `auto` | `auto` detects Redis; `redis` requires Redis at startup (recommended for production); `local` forces in-process lock |
| `mugsun.lock.key-prefix` / `lease-time` / `retry-interval` | `lock:` / `30s` / `100ms` | Redis key prefix, default auto-renewing lease, and retry backoff |

</details>

<details>
<summary>Advanced Reference: Zero-Boilerplate i18n & BaseEntity / TreeUtil / ExcelUtil</summary>

Add `mugsun-starter-i18n` and drop `src/main/resources/i18n/messages_en.properties` (`key=translation`, accepting either dot-separated keys or default-locale source literals) to localize `R.msg` automatically from `Accept-Language` without changing existing call sites. Use `I18n.get("user.not.found", username)` for parameterized messages or implement `MessageProvider` for DB-backed translations (defaults: `mugsun.i18n.default-locale=zh-CN`, `translate-response=true`).

```java
@Table("book")
public class Book extends BaseEntity { private String title; } // Snowflake id, audit timestamps, soft delete, sanitizeForInsert()

List<Menu> tree = TreeUtil.build(menus, 0L);                   // Cycle-safe tree builder
ExcelUtil.export(response, "books", "Sheet1", rows, BookRow.class);
```

</details>

## Engineering Guarantees & Stack Baseline

- **Curated Stack Baseline (`2.0.0`)**: JDK `25` · Spring Boot `4.1.4` · Jackson 3 (`3.1.9`, primary) + Jackson 2 BOM (`2.21.9`, middleware) · Spring Cloud `2025.1.5` · Spring Cloud Alibaba `2025.1.0.0` · Nacos `3.2.4` · MyBatis-Flex `1.11.8` · Sa-Token `1.46.0` · Resilience4j `2.4.0` · jqwik `1.9.3`.
- **Build-Time Maven Enforcer Guards**: Transitive dependency bans immediately fail the build if `spring-boot-jackson2*` auto-configuration (which would silently break Jackson 3 `SafeNumberModule` and `@MugsunView`) or legacy `bcprov-jdk15on` / `bcpkix-jdk15on` enter the dependency tree, while supply-chain CVE overrides are pinned ahead of upstream BOMs.
- **570+ Unit & Property Tests**: Comprehensive JUnit 5 and jqwik property tests across all 18 code modules, backed by Testcontainers PostgreSQL 16 and Redis 7 integration harnesses.
- **TLA+-Verified Outbox Invariants**: `mugsun-starter-tx` Transactional Outbox ([OutboxStateMachine.tla](./mugsun-starter-tx/src/test/resources/tla/OutboxStateMachine.tla)) is exhaustively model-checked with TLC for `NoLostEvent` and `AtMostOnceSideEffect` under concurrent workers, hard crashes, GC lease expiry, and duplicate deliveries.
- **Strict Release & Security Gates (`-Prelease`)**: Enforces JDK 25 Javadoc `doclint=all,-missing` with `failOnWarnings=true`, plus CI `gitleaks` secret scanning and pinned workflow lint (`actionlint`).

## Mugsun Ecosystem

| Repository | Version | Role |
| --- | --- | --- |
| [mugsun-boot](https://github.com/mugsun/mugsun-boot) | `v1.1.0` | Modular Spring Boot 4 backend (RBAC, multi-tenancy, workflow, analytics, GIS, AI, 6 SQL dialects) |
| [mugsun-pc](https://github.com/mugsun/mugsun-pc) | `v1.1.0` | Vue 3.5 + Vite 7 + Element Plus admin console with dynamic permissions and light/dark themes |
| **[mugsun-core](https://github.com/mugsun/mugsun-core)** | **`v2.0.0`** | **Maven Central foundation (BOM + zero-Spring core tool + 17 Spring Boot 4 starters)** |
| [mugsun-track](https://github.com/mugsun/mugsun-track) | `v1.0.0` | Self-hosted browser analytics SDK (`@mugsun/track-web`: events, Web Vitals, errors & replay) |
| [mugsun-uniappx-ui](https://github.com/mugsun/mugsun-uniappx-ui) | `v1.1.1` | Native uni-app x Vapor UI library for 5 platforms (151 components + 9 scene templates) |
| [mugsun-docs](https://github.com/mugsun/mugsun-docs) | `v1.1.0` | Bilingual documentation site [mugsun.com](https://mugsun.com/en/) & `llms.txt` source |
| [mugsun-skills](https://github.com/mugsun/mugsun-skills) | `v1.1.0` | 13 Agent Skills for AI coding workflows (planning, design, SQL migrations, Vapor UI, TDD, patrol & review) |

> ⭐ **100% MIT open source — no paywalls, no encrypted bundles.** If Mugsun saves your team engineering time, give the repository a **Star** or open an [Issue](https://github.com/mugsun/mugsun-core/issues) with feedback and feature requests.

## Contributing & License

- Please read the [Contributing Guide](https://github.com/mugsun/.github/blob/main/CONTRIBUTING_EN.md) before opening a PR. Report security vulnerabilities privately via [SECURITY.md](https://github.com/mugsun/.github/blob/main/SECURITY.md).
- Released under the [MIT License](./LICENSE); see [NOTICE](./NOTICE).

<details>
<summary>Publishing to Maven Central</summary>

Publish a GitHub Release in this repository or trigger the `Publish to Maven Central` workflow manually. Local equivalent (requires Central Portal credentials and GPG):

```bash
mvn -B -Prelease clean deploy -DskipTests
```

</details>
