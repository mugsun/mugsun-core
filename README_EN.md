<div align="center">
  <a href="https://mugsun.com/en/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/logo-dark.svg" />
      <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/logo.svg" />
      <img src="https://mugsun.com/logo.svg" alt="Mugsun" width="220" />
    </picture>
  </a>

  <h1>mugsun-core</h1>

  <p><strong>Build APIs and services with JDK 25, Spring Boot 4, and Jackson 3. Maven Central hosts all 17 starters, the BOM, and a utility library that has no Spring dependencies.</strong></p>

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
    <a href="https://start.mugsun.com">Mugsun Start · Generate a standalone service</a> ·
    <a href="#quick-start">Quick Start</a> ·
    <a href="https://central.sonatype.com/artifact/com.mugsun/mugsun-bom">Maven Central</a> ·
    <a href="https://gitee.com/mugsun/mugsun-core">Gitee Mirror</a> ·
    <a href="./CHANGELOG.md">Changelog</a>
  </p>
</div>

## Quick Start

Use [Mugsun Start](https://start.mugsun.com) to pick starters and generate a standalone service in one click. For a complete backend with access control and multi-tenancy, see [mugsun-boot](https://github.com/mugsun/mugsun-boot).

`mugsun-core` is a library. The two files below run a standalone books API. Maven downloads the dependencies from Maven Central. You can try the endpoint without cloning this repository, setting up a database, or signing in.

> **Version requirements** This example uses Maven 3.9+ and Spring Boot 4.1.4. Run `mvn -v` to check which JDK Maven uses. You need JDK 25 or later to build and run `mugsun-core 2.0.0`.
>
> **Still on JDK 21?** Pin `mugsun-bom` and all Mugsun artifacts to `1.2.0`. Lowering `java.version` alone cannot make `2.0.0` run on JDK 21.

**1. Create `pom.xml` in an empty directory**

The BOM manages dependency versions. This example uses `web` for the API and `trace` for request tracing.

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>4.1.4</version>
    <relativePath/>
  </parent>

  <groupId>com.example</groupId>
  <artifactId>books</artifactId>
  <version>1.0.0</version>
  <properties>
    <java.version>25</java.version>
  </properties>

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

  <build>
    <plugins>
      <plugin>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-maven-plugin</artifactId>
      </plugin>
    </plugins>
  </build>
</project>
```

**2. Create `src/main/java/com/example/books/BookApplication.java`**

Create the directories shown above under the directory containing `pom.xml`, then save the Java file. It contains the application entry point, the controller, and the `Book` record. The endpoint wraps the ID from the URL and a fixed title in an `R<Book>` response.

```java
package com.example.books;

import com.mugsun.core.tool.api.R;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
@RestController
public class BookApplication {
    public static void main(String[] args) {
        SpringApplication.run(BookApplication.class, args);
    }

    public record Book(Long id, String title) {}

    @GetMapping("/books/{id}")
    public R<Book> detail(@PathVariable("id") Long id) {
        return R.data(new Book(id, "Spring Boot"));
    }
}
```

**3. Start the application and verify the response**

Run this command in the directory containing `pom.xml`.

```bash
mvn spring-boot:run
```

Once the application starts, open a second terminal and request a book.

```bash
curl -i http://127.0.0.1:8080/books/9007199254740993
```

Expect HTTP `200` and an `X-Trace-Id` response header. The sample ID exceeds JavaScript’s safe integer range. Check that `data.id` contains every digit in double quotes. The default success message is in Chinese.

```json
{
  "code": 200,
  "success": true,
  "data": { "id": "9007199254740993", "title": "Spring Boot" },
  "msg": "操作成功",
  "dataType": null
}
```

Try `/books/1` next. The value of `data.id` should be the number `1`. The `web` starter writes a `Long` or `BigInteger` as a string only when its absolute value is **greater than** 2⁵³. Press `Ctrl+C` in the first terminal to stop the service.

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

## Choose Starters by Use Case

Each short name stands for a Maven artifact. For example, `web` means `com.mugsun:mugsun-starter-web`. The full reference follows the table.

| Use case | Recommended combination | Getting started |
| --- | --- | --- |
| ① Quick API | `web` + `trace` | Run the example above. Return data with `R<T>` and use `X-Trace-Id` to find the request in your logs. |
| ② Database service | `web` + `mybatis` + `trace` | Add a database driver and configure a data source. Add `datasource` for read/write splitting. |
| ③ Third-party API integration | `http` + `trace` | Define the external API with `@HttpClient`, set timeouts, and retry only idempotent requests. |
| ④ Microservices | `web` + `cloud` + `trace` + `observability` | Configure Nacos discovery, call services with OpenFeign, and expose the monitoring endpoints you need. |
| ⑤ Event-driven service | `mq` | Set `mugsun.mq.enabled=true`. Send with `MqTemplate` and consume with `@MqListener`. Use Redis Streams for delivery across instances. |
| ⑥ Reliable messaging with Outbox | `tx` + `mq` + Spring JDBC | Write business data and the event in the same local transaction. The relay publishes after commit. Consumers must handle duplicates. |

### Enable the default Outbox

JDBC and `mq` are optional dependencies of `tx`. Outbox is off by default. Set `mugsun.tx.outbox.enabled=true` to enable it independently of the transaction facade’s `mugsun.tx.enabled` switch.

1. **Configure storage.** Add `spring-boot-starter-jdbc` or `mybatis` and configure a database driver and data source to provide a `JdbcTemplate`.
2. **Prepare the tables.** The default event table is `sys_tx_outbox`. The idempotent consumer guard uses `sys_tx_processed_event`. See `createTableDdl()` in `JdbcOutboxStore` and `JdbcProcessedEventStore` for example SQL.
3. **Configure delivery.** The default publisher needs an `MqTemplate`. Add `mq` and set `mugsun.mq.enabled=true`, or supply your own `OutboxPublisher`. The relay runs by default when both a store and a publisher are available. For a consumer-only service, set `mugsun.tx.outbox.relay-enabled=false`.

## Architecture & 19 Modules

```mermaid
flowchart LR
    app["Your Application (Spring Boot 4)"]
    bom["mugsun-bom (18 libraries + third-party versions)"]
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

### Full reference for all 17 starters, the BOM, and the utility library

`mq`, `tx`, and `xss` are **off by default**. Enable each separately with `mugsun.mq.enabled=true`, `mugsun.tx.enabled=true`, or `mugsun.xss.enabled=true`. API documentation (`doc`) is **off by default in production** (`prod`).

| Group | Maven artifact (`com.mugsun:*`) | Features |
| --- | --- | --- |
| **Core & BOM** | `mugsun-bom` | Manages versions for the utility library, 17 starters, Jackson 3/2, MyBatis-Flex, Sa-Token, Spring Cloud, and Resilience4j |
| | `mugsun-core-tool` | Zero-Spring kernel: `R<T>`, `ResultCode`, domain exceptions, cycle-safe `TreeUtil`, and context/lookup SPIs |
| **Web & Security** | `mugsun-starter-web` | Global exception handling, Jackson 3 safe integer serialization, `@MugsunView` role filtering, Sa-Token integration, and SM4-GCM API payload encryption and decryption in transit |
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
| | `mugsun-starter-doc` | SpringDoc OpenAPI 3 auto-configuration with multiple groups, off by default in production (`prod`) |
| | `mugsun-starter-http` | Declarative `@HttpClient` on `HttpServiceProxyFactory` with timeouts, idempotent retries, and concurrency bulkhead |
| | `mugsun-starter-cloud` | Spring Cloud / Nacos / OpenFeign Jackson 3 bridge, Sentinel localized 429 handler, and prior-IP load-balancer support |
| **Testing** | `mugsun-starter-test` | Lazy singleton PostgreSQL 16 / Redis 7 Testcontainers and `AbstractIntegrationTest` harness |

<details>
<summary>SM4-GCM API transport encryption and decryption (@ApiDecrypt / @ApiEncrypt)</summary>

The `web` starter uses SM4-GCM for payloads on annotated endpoints. `@ApiDecrypt` decrypts the request body sent as `{"encryptData": "<ciphertext>"}`. `@ApiEncrypt` encrypts the `data` field of an `R<T>` response and sets `dataType` to `"ENCRYPT"`.

The wire format is `base64(12-byte IV + ciphertext + 16-byte tag)`. See the [cross-platform test vectors](./mugsun-starter-web/src/test/resources/crypto/api-crypto-vectors.json) and the [configuration reference](https://mugsun.com/en/boot/configuration).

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
| [mugsun-boot](https://github.com/mugsun/mugsun-boot) | `v2.0.0` | Modular Spring Boot 4 backend (RBAC, multi-tenancy, workflow, analytics, GIS, AI, 6 SQL dialects) |
| [mugsun-pc](https://github.com/mugsun/mugsun-pc) | `v2.0.0` | Vue 3.5 + Vite 7 + Element Plus admin console with dynamic permissions and light/dark themes |
| [mugsun-app](https://github.com/mugsun/mugsun-app) | `v2.0.0` | Cross-platform mobile app built with uni-app x |
| [mugsun-start](https://github.com/mugsun/mugsun-start) | `v2.0.0` | [Generate a standalone service](https://start.mugsun.com) with your choice of starters |
| **[mugsun-core](https://github.com/mugsun/mugsun-core)** | **`v2.0.0`** | **Maven Central foundation (BOM + zero-Spring core tool + 17 Spring Boot 4 starters)** |
| [mugsun-track](https://github.com/mugsun/mugsun-track) | `v1.0.0` | Self-hosted browser analytics SDK (`@mugsun/track-web`: events, Web Vitals, errors & replay) |
| [ms-ui](https://github.com/mugsun/mugsun-uniappx-ui) | `v1.1.6` | Native uni-app x UI components and templates for five platforms |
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
