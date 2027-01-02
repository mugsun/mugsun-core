<div align="center">
  <a href="https://mugsun.com/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/logo-dark.svg" />
      <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/logo.svg" />
      <img src="https://mugsun.com/logo.svg" alt="Mugsun" width="220" />
    </picture>
  </a>

  <h1>mugsun-core</h1>

  <p><strong>用 JDK 25、Spring Boot 4 和 Jackson 3 构建 API 与服务。Maven Central 提供 17 个可按需引入的 Starter、1 个 BOM 和 1 个不依赖 Spring 的工具包。</strong></p>

  <p>
    <a href="https://central.sonatype.com/artifact/com.mugsun/mugsun-bom"><img src="https://img.shields.io/maven-central/v/com.mugsun/mugsun-bom?style=flat-square&logo=apachemaven&logoColor=white&label=Maven%20Central&color=1d84ff" alt="Maven Central" /></a>
    <a href="https://github.com/mugsun/mugsun-core/releases/latest"><img src="https://img.shields.io/github/v/release/mugsun/mugsun-core?style=flat-square&color=1d84ff" alt="Release" /></a>
    <a href="https://github.com/mugsun/mugsun-core/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/mugsun/mugsun-core/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
    <a href="https://github.com/mugsun/mugsun-core/actions/workflows/repo-checks.yml"><img src="https://img.shields.io/github/actions/workflow/status/mugsun/mugsun-core/repo-checks.yml?branch=main&style=flat-square&label=Repo%20Checks" alt="Repo Checks" /></a>
    <a href="./pom.xml"><img src="https://img.shields.io/badge/JDK-25%2B-ED8B00?style=flat-square&logo=openjdk&logoColor=white" alt="JDK 25+" /></a>
    <a href="./LICENSE"><img src="https://img.shields.io/github/license/mugsun/mugsun-core?style=flat-square&color=2ea44f" alt="License: MIT" /></a>
  </p>

  <p>
    <strong>简体中文</strong> · <a href="./README_EN.md">English</a>
    &nbsp;&nbsp;|&nbsp;&nbsp;
    <a href="https://mugsun.com/core/">文档</a> ·
    <a href="https://start.mugsun.com">Mugsun Start · 一键生成独立服务脚手架</a> ·
    <a href="#快速开始">快速开始</a> ·
    <a href="https://central.sonatype.com/artifact/com.mugsun/mugsun-bom">Maven Central</a> ·
    <a href="https://gitee.com/mugsun/mugsun-core">Gitee 镜像</a> ·
    <a href="./CHANGELOG.md">更新日志</a>
  </p>
</div>

## 快速开始

想直接生成独立服务？打开 [Mugsun Start](https://start.mugsun.com) 选择 Starter，一键生成项目。需要带权限和多租户的完整后端，可用 [mugsun-boot](https://github.com/mugsun/mugsun-boot)。

`mugsun-core` 是依赖库。下面用两个文件运行一个独立的图书 API，依赖由 Maven Central 下载，无需克隆本仓、配置数据库或登录。

> **版本要求**　示例使用 Maven 3.9+ 和 Spring Boot 4.1.4。先运行 `mvn -v`，确认 Maven 使用 JDK 25 或更高版本。`mugsun-core 2.0.0` 编译和运行都至少需要 JDK 25。
>
> **仍在使用 JDK 21？** 请将 `mugsun-bom` 和所有 Mugsun 构件锁定在 `1.2.0`。仅调低 `java.version` 无法运行 `2.0.0`。

**1. 在空目录中创建 `pom.xml`**

BOM 统一管理版本。这里只引入 `web` 和 `trace`，分别提供 Web 接口支持和请求追踪。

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

**2. 创建 `src/main/java/com/example/books/BookApplication.java`**

在 `pom.xml` 所在目录下逐级创建上述目录，再保存 Java 文件。它包含启动入口、Controller 和返回类型 `Book`。接口把路径中的 ID 和固定书名包装成 `R<Book>` 返回。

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

**3. 启动并验证**

在 `pom.xml` 所在目录运行以下命令。

```bash
mvn spring-boot:run
```

启动完成后，另开一个终端请求接口。

```bash
curl -i http://127.0.0.1:8080/books/9007199254740993
```

预期 HTTP 状态码为 `200`，响应头包含 `X-Trace-Id`。示例 ID 超出了 JavaScript 的安全整数范围，响应中的 `data.id` 应保留全部数字并带有双引号。

```json
{
  "code": 200,
  "success": true,
  "data": { "id": "9007199254740993", "title": "Spring Boot" },
  "msg": "操作成功",
  "dataType": null
}
```

把请求路径改为 `/books/1` 再试一次，`data.id` 应为数字 `1`。`web` 在 `Long` 或 `BigInteger` 的绝对值**大于** 2⁵³ 时才将其写成字符串。验证完毕后，在启动服务的终端按 `Ctrl+C` 停止服务。

<details>
<summary>全局异常状态码映射 & 使用主干源码本地安装</summary>

| 触发场景 | HTTP 状态码 | `R.code` |
| --- | --- | --- |
| 抛出 `ServiceException` | `200` | `400`（或自定义 `ResultCode`） |
| 参数校验失败 / 唯一约束冲突（需 `mugsun-starter-mybatis`） | `400` | `400` |
| 未登录 / 无权限或抛出 `ForbiddenException` | `401` / `403` | `401` / `403` |
| 地址不存在 / 请求方法不支持 | `404` / `405` | `404` / `400` |
| 其他未捕获异常（同时通知 `ErrorLogListener`） | `500` | `500` |

如需使用 `main` 分支尚未发布的代码，先本地安装再将 BOM 版本改为根 `pom.xml` 版本：

```bash
git clone https://github.com/mugsun/mugsun-core.git && cd mugsun-core
mvn -B clean install -DskipTests
```

</details>

## 按场景选择 Starter

表中使用构件名的后缀，例如 `web` 对应 `com.mugsun:mugsun-starter-web`。下方的完整参考表列出了所有构件。

| 场景 | 推荐组合 | 接入要点 |
| --- | --- | --- |
| ① 快速 API | `web` + `trace` | 运行上面的示例，用 `R<T>` 返回数据，用 `X-Trace-Id` 查找请求日志。 |
| ② 数据库服务 | `web` + `mybatis` + `trace` | 添加数据库驱动并配置数据源。需要读写分离时再加 `datasource`。 |
| ③ 第三方接口集成 | `http` + `trace` | 用 `@HttpClient` 声明外部接口，配置超时，只对幂等请求重试。 |
| ④ 微服务接入 | `web` + `cloud` + `trace` + `observability` | 配置 Nacos 服务发现，通过 OpenFeign 调用其他服务，按需开放监控端点。 |
| ⑤ 消息驱动 | `mq` | 设置 `mugsun.mq.enabled=true`，用 `MqTemplate` 发送、`@MqListener` 消费。跨实例投递可选 Redis Stream。 |
| ⑥ 可靠消息 Outbox | `tx` + `mq` + Spring JDBC | 在同一个本地事务中写业务数据和消息记录，提交后由中继器投递。消费端需处理重复消息。 |

### 启用默认 Outbox

`tx` 将 JDBC 和 `mq` 声明为可选依赖。Outbox 默认关闭，开关 `mugsun.tx.outbox.enabled=true` 与事务门面的 `mugsun.tx.enabled` 相互独立。

1. **配置存储。** 通过 `spring-boot-starter-jdbc` 或 `mybatis` 引入 JDBC，配置驱动和数据源，确保有 `JdbcTemplate`。
2. **准备表。** 默认消息表为 `sys_tx_outbox`，幂等消费守卫使用 `sys_tx_processed_event`。建表语句可参考 `JdbcOutboxStore` 和 `JdbcProcessedEventStore` 的 `createTableDdl()`。
3. **配置投递。** 默认发布器需要 `MqTemplate`，请引入 `mq` 并设置 `mugsun.mq.enabled=true`，也可自行提供 `OutboxPublisher`。存储和发布器就绪后，中继器默认开启。仅消费消息时可设置 `mugsun.tx.outbox.relay-enabled=false`。

## 架构分层与 19 个模块

```mermaid
flowchart LR
    app["你的应用 (Spring Boot 4)"]
    bom["mugsun-bom (18 个库 + 第三方依赖版本)"]
    web["mugsun-starter-web (Web / 安全 / Jackson 3)"]
    data["数据与消息 (mybatis / datasource / cache / lock / mq / tx)"]
    cloud["云原生与观测 (trace / observability / http / cloud)"]
    tool["mugsun-core-tool (零 Spring 内核 SPI)"]

    app -.->|"import BOM"| bom
    app --> web
    app --> data
    app --> cloud
    web --> tool
    data --> tool
    cloud --> tool
```

### 17 个 Starter、BOM 与工具包完整参考

`mq`、`tx`、`xss` **默认关闭**，分别通过 `mugsun.mq.enabled=true`、`mugsun.tx.enabled=true`、`mugsun.xss.enabled=true` 开启。`doc` 在**生产环境（`prod`）默认关闭**。

| 分组 | Maven 构件 (`com.mugsun:*`) | 核心能力 |
| --- | --- | --- |
| **核心与 BOM** | `mugsun-bom` | 管理工具包、17 个 Starter 及 Jackson 3/2、MyBatis-Flex、Sa-Token、Spring Cloud、Resilience4j 等依赖版本 |
| | `mugsun-core-tool` | 零 Spring 依赖内核：统一返回 `R`、`ResultCode`、业务异常、防成环 `TreeUtil` 及上下文/批量查找 SPI |
| **Web 与安全** | `mugsun-starter-web` | 全局异常处理、Jackson 3 大整数安全序列化、`@MugsunView` 四级视图过滤、Sa-Token 集成与国密 SM4-GCM 接口传输加解密 |
| | `mugsun-starter-i18n` | 零配置 `Accept-Language` 响应文案翻译，支持 `i18n/*.properties`、`MessageProvider` 及 WebFlux |
| | `mugsun-starter-xss` | 基于原生 Jsoup 的表单与 JSON XSS 净化（默认关闭），支持三级策略、路径排除与 `@XssIgnore` |
| | `mugsun-starter-excel` | 基于 FastExcel 的流式导入导出工具 `ExcelUtil` 与 `ExcelRowHook` 行级钩子 |
| | `mugsun-starter-holidays` | 中国法定节假日与调休工作日历 `HolidayCalendar`，支持 YAML 配置与动态覆写 |
| **数据与消息** | `mugsun-starter-mybatis` | MyBatis-Flex 自动装配、雪花主键/逻辑删除 `BaseEntity` 与多库唯一约束冲突转换 |
| | `mugsun-starter-datasource` | 声明式 `@ReadOnly` 读写分离、写后即读主库粘滞、副本主动探活/复制延迟熔断与突发断连主库重试 |
| | `mugsun-starter-cache` | JetCache Redis URI 自动合成、非生产无 Redis 自动降级与 `RedisScanSupport` 分批扫描 |
| | `mugsun-starter-lock` | `@DistributedLock` 与 `LockTemplate` 分布式锁，支持 Redis 自动续期与单机降级 |
| | `mugsun-starter-mq` | 统一消息门面（默认关闭）：本地分发、Redis Stream 消费组（重试/死信/`XCLAIM`）与集群广播 |
| | `mugsun-starter-tx` | 分布式事务门面（默认关闭）：本地事务桥接、Transactional Outbox、幂等消费守卫与 Seata XID 透传 |
| **云原生与观测** | `mugsun-starter-trace` | W3C `traceparent` / `X-Trace-Id` 解析传播，覆盖 Servlet、WebFlux、MDC 与 `RestClient` |
| | `mugsun-starter-observability` | Actuator 端点 fail-closed 鉴权门控 `ActuatorAuthFilter` 与日志凭证脱敏 `LogSecretsMasking` |
| | `mugsun-starter-doc` | SpringDoc OpenAPI 3 零样板装配，支持多分组且生产环境默认关闭 |
| | `mugsun-starter-http` | 基于 `HttpServiceProxyFactory` 的声明式 `@HttpClient`，内置超时、幂等重试与并发舱壁 |
| | `mugsun-starter-cloud` | Spring Cloud / Nacos / OpenFeign Jackson 3 适配、Sentinel 多语言 429 响应与优先 IP 选路 |
| **测试基座** | `mugsun-starter-test` | PostgreSQL 16 / Redis 7 惰性单例 Testcontainers 与 `AbstractIntegrationTest` 基座 |

<details>
<summary>国密 SM4-GCM 接口传输加解密（@ApiDecrypt / @ApiEncrypt）</summary>

`web` 的国密能力限于标注接口的 SM4-GCM 传输加解密。`@ApiDecrypt` 解密以 `{"encryptData": "<密文>"}` 传入的请求体。`@ApiEncrypt` 加密 `R<T>` 响应中的 `data` 字段，并将 `dataType` 设为 `"ENCRYPT"`。

传输格式为 `base64(12 字节 IV + 密文 + 16 字节标签)`。详见[跨端测试向量](./mugsun-starter-web/src/test/resources/crypto/api-crypto-vectors.json)和[配置参考](https://mugsun.com/boot/configuration)。

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `mugsun.crypto.api-key` | 空 | 32 位 hex 或解码后 16 字节 base64（可用 `openssl rand -hex 16` 生成）；格式错误拒绝启动 |
| `mugsun.home` | `~/.mugsun` | 未配密钥时自动生成并持久化 `api-transport.key` 的目录（Docker / 多实例须显式配密钥或挂共享卷） |

> [!WARNING]
> 接口加解密属于传输混淆，不能替代 HTTPS（密钥需下发客户端，不防重放）。

</details>

<details>
<summary>进阶能力速查：分布式锁（@DistributedLock / LockTemplate）</summary>

有 Redis 自动使用 Redis 分布式锁（不设 `leaseTime` 时默认 `30s` 并在持有期自动续期；切面位于事务外层，支持同线程重入），无 Redis 时自动降级单机锁并打印告警。

```java
@DistributedLock(key = "#orderId", waitTime = 3)
public void pay(Long orderId) { /* 抢锁失败抛 LockFailedException */ }

boolean ran = lockTemplate.tryRun("job:log-clean", this::clean);
```

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `mugsun.lock.type` | `auto` | `auto` 自动探测；`redis` 强制 Redis（无 Redis 拒绝启动，生产推荐）；`local` 仅单机锁 |
| `mugsun.lock.key-prefix` / `lease-time` / `retry-interval` | `lock:` / `30s` / `100ms` | Redis 键前缀、默认自动续期租期与等锁重试间隔 |

</details>

<details>
<summary>进阶能力速查：零侵入多语言（i18n）与 BaseEntity / TreeUtil / ExcelUtil</summary>

引入 `mugsun-starter-i18n` 后无需改动代码中的中文提示，在 `src/main/resources/i18n/messages_en.properties` 添加 `原文=译文` 即可按 `Accept-Language` 自动翻译 `R.msg`；带参数文案用 `I18n.get("用户 {0} 不存在", username)`，数据库动态词条可实现 `MessageProvider`（默认 `mugsun.i18n.default-locale=zh-CN`，`translate-response=true`）。

```java
@Table("book")
public class Book extends BaseEntity { private String title; } // 自带雪花 id、审计时间、逻辑删除与 sanitizeForInsert()

List<Menu> tree = TreeUtil.build(menus, 0L);                   // 带环保护防栈溢出
ExcelUtil.export(response, "图书", "Sheet1", rows, BookRow.class);
```

</details>

## 工程保障与技术基线

- **确定性技术基线（`2.0.0`）**：JDK `25` · Spring Boot `4.1.4` · Jackson 3（`3.1.9`，业务主线）+ Jackson 2 BOM（`2.21.9`，中间件兼容）· Spring Cloud `2025.1.5` · Spring Cloud Alibaba `2025.1.0.0` · Nacos `3.2.4` · MyBatis-Flex `1.11.8` · Sa-Token `1.46.0` · Resilience4j `2.4.0` · jqwik `1.9.3`。
- **构建期 Enforcer 零冲突守卫**：根 `pom.xml` 强制拦截传递引入的 `spring-boot-jackson2*` 自动装配（防止双映射器破坏大整数保护与 `@MugsunView`）及旧版 `bcprov-jdk15on` / `bcpkix-jdk15on`，并前置收敛上游传递依赖安全版本。
- **570+ 单元与属性测试**：覆盖全仓 18 个代码模块的 JUnit 5 与 jqwik 属性测试，配合 Testcontainers 真实 Redis / PostgreSQL 集成基座。
- **TLA+ 形式化验证 Outbox 不变量**：`mugsun-starter-tx` 本地消息表状态机（[OutboxStateMachine.tla](./mugsun-starter-tx/src/test/resources/tla/OutboxStateMachine.tla)）经 TLC 穷举检验并发抢占、进程崩溃、租约过期与重复投递下的 `NoLostEvent` 与 `AtMostOnceSideEffect`。
- **严格发布门禁（`-Prelease`）**：强制执行 JDK 25 Javadoc `doclint=all,-missing` 且警告即失败（`failOnWarnings=true`），CI 集成 `gitleaks` 密钥扫描与工作流哈希钉死校验。

## Mugsun 开源生态

| 仓库 | 版本 | 定位 |
| --- | --- | --- |
| [mugsun-boot](https://github.com/mugsun/mugsun-boot) | `v2.0.0` | Spring Boot 4 模块化后端（权限、多租户、工作流、埋点、GIS、AI，六库方言） |
| [mugsun-pc](https://github.com/mugsun/mugsun-pc) | `v2.0.0` | Vue 3.5 + Vite 7 + Element Plus 管理后台，动态菜单权限与亮暗双主题 |
| [mugsun-app](https://github.com/mugsun/mugsun-app) | `v2.0.0` | 基于 uni-app x 的跨平台移动应用 |
| [mugsun-start](https://github.com/mugsun/mugsun-start) | `v2.0.0` | [一键生成独立服务脚手架](https://start.mugsun.com)，按需选择 Starter |
| **[mugsun-core](https://github.com/mugsun/mugsun-core)** | **`v2.0.0`** | **Maven Central 公共基座（BOM + 零 Spring 工具包 + 17 个 Spring Boot 4 Starter）** |
| [mugsun-track](https://github.com/mugsun/mugsun-track) | `v1.0.0` | 自托管浏览器埋点 SDK（`@mugsun/track-web`，行为、Web Vitals、错误与会话回放） |
| [ms-ui](https://github.com/mugsun/mugsun-uniappx-ui) | `v1.1.6` | 原生 uni-app x 五端 UI 组件库与场景模板 |
| [mugsun-docs](https://github.com/mugsun/mugsun-docs) | `v1.1.0` | 双语文档站 [mugsun.com](https://mugsun.com/) 与 `llms.txt` 源码 |
| [mugsun-skills](https://github.com/mugsun/mugsun-skills) | `v1.1.0` | 13 套 Agent Skills 工程化协作技能包（规划、设计、多库迁移、蒸汽 UI、TDD、巡检与审查） |

> ⭐ **100% MIT 开源，无加密包、无商业墙。** 如果这个项目帮你的团队省下了搭建与踩坑时间，欢迎点亮右上角的 **Star**，或在 [Issues](https://github.com/mugsun/mugsun-core/issues) 提出建议与需求。

## 参与贡献与许可

- 提交前请阅读[贡献指南](./CONTRIBUTING.md)；安全漏洞请按 [SECURITY.md](https://github.com/mugsun/.github/blob/main/SECURITY.md) 私下报告，切勿开启公开 Issue。
- 本项目采用 [MIT](./LICENSE) 协议开源，详见 [NOTICE](./NOTICE)。

<details>
<summary>发布到 Maven Central</summary>

在本仓库发布 GitHub Release，或手动触发 `Publish to Maven Central` 工作流；本地等价命令（需配置 Central Portal 令牌与 GPG）：

```bash
mvn -B -Prelease clean deploy -DskipTests
```

</details>
