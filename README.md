<div align="center">
  <a href="https://mugsun.com/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://mugsun.com/logo-dark.svg" />
      <source media="(prefers-color-scheme: light)" srcset="https://mugsun.com/logo.svg" />
      <img src="https://mugsun.com/logo.svg" alt="Mugsun" width="220" />
    </picture>
  </a>

  <h1>mugsun-core</h1>

  <p><strong>零侵入的 JDK 21 + Spring Boot 4 + Jackson 3 企业级公共基座：1 个 BOM、1 个零 Spring 工具包与 17 个模块化 Starter，已发布至 Maven Central。</strong></p>

  <p>
    <a href="https://central.sonatype.com/artifact/com.mugsun/mugsun-bom"><img src="https://img.shields.io/maven-central/v/com.mugsun/mugsun-bom?style=flat-square&logo=apachemaven&logoColor=white&label=Maven%20Central&color=1d84ff" alt="Maven Central" /></a>
    <a href="https://github.com/mugsun/mugsun-core/releases/latest"><img src="https://img.shields.io/github/v/release/mugsun/mugsun-core?style=flat-square&color=1d84ff" alt="Release" /></a>
    <a href="https://github.com/mugsun/mugsun-core/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/mugsun/mugsun-core/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
    <a href="https://github.com/mugsun/mugsun-core/actions/workflows/repo-checks.yml"><img src="https://img.shields.io/github/actions/workflow/status/mugsun/mugsun-core/repo-checks.yml?branch=main&style=flat-square&label=Repo%20Checks" alt="Repo Checks" /></a>
    <a href="./pom.xml"><img src="https://img.shields.io/badge/JDK-21%2B-ED8B00?style=flat-square&logo=openjdk&logoColor=white" alt="JDK 21+" /></a>
    <a href="./LICENSE"><img src="https://img.shields.io/github/license/mugsun/mugsun-core?style=flat-square&color=2ea44f" alt="License: MIT" /></a>
  </p>

  <p>
    <strong>简体中文</strong> · <a href="./README_EN.md">English</a>
    &nbsp;&nbsp;|&nbsp;&nbsp;
    <a href="https://mugsun.com/core/">文档</a> ·
    <a href="#30-秒快速开始">30 秒快速开始</a> ·
    <a href="https://central.sonatype.com/artifact/com.mugsun/mugsun-bom">Maven Central</a> ·
    <a href="https://gitee.com/mugsun/mugsun-core">Gitee 镜像</a> ·
    <a href="./CHANGELOG.md">更新日志</a>
  </p>
</div>

## 30 秒快速开始

> 环境要求：JDK 21+ · Maven 3.9+ · Spring Boot 4.1.x。本仓为公共依赖库（不可单独启动），开箱即用的完整后端见 [mugsun-boot](https://github.com/mugsun/mugsun-boot)。

**1. 导入 BOM 并按需引入 Starter**（已发布至 Maven Central，无需本地编译）：

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>com.mugsun</groupId>
      <artifactId>mugsun-bom</artifactId>
      <version>1.2.0</version>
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

**2. 直接写一个标准 Controller：**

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
        if (book == null) throw new ServiceException("图书不存在");
        return R.data(book);
    }
}
```

**3. 零配置即得统一响应、长整型精度保护与 W3C 链路追踪：**

```http
HTTP/1.1 200 OK
Content-Type: application/json
X-Trace-Id: 4bf92f3577b34da6a3ce929d0e0e4736

{
  "code": 200,
  "success": true,
  "data": { "id": "632467910326329499", "title": "三体" },
  "msg": "操作成功",
  "dataType": null
}
```

- **Jackson 3 大整数安全序列化**：超过 JS 安全整数（`±2^53`）的 `Long` / `BigInteger` 自动输出为字符串，雪花主键在浏览器永不丢精度。
- **统一响应与零样板异常处理**：`ServiceException`、参数校验、Sa-Token `401`/`403`、唯一约束冲突及未捕获异常（可挂载 `ErrorLogListener` 落库）自动收敛为统一 `R<T>` 格式。
- **W3C `traceparent` / `X-Trace-Id` 透传**：自动规范化请求链路号、写入 MDC 与响应头 `X-Trace-Id`，并沿 Servlet / WebFlux / `RestClient` 全链路传播。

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

## 架构分层与 19 个模块

```mermaid
flowchart LR
    app["你的应用 (Spring Boot 4)"]
    bom["mugsun-bom (19 模块 + 第三方基线)"]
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

所有 Starter 均按 `@ConditionalOnMissingBean` 装配：自行声明同类型 Bean，默认实现即自动让位。

| 分组 | Maven 构件 (`com.mugsun:*`) | 核心能力 |
| --- | --- | --- |
| **核心与 BOM** | `mugsun-bom` | 锁定全仓 19 模块及 Jackson 3/2、MyBatis-Flex、Sa-Token、Spring Cloud、Resilience4j 等安全基线 |
| | `mugsun-core-tool` | 零 Spring 依赖内核：统一返回 `R`、`ResultCode`、业务异常、防成环 `TreeUtil` 及上下文/批量查找 SPI |
| **Web 与安全** | `mugsun-starter-web` | 全局异常处理、Jackson 3 大整数安全序列化、`@MugsunView` 四级视图过滤、Sa-Token 鉴权与 SM4-GCM 加解密 |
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
<summary>进阶能力速查：SM4-GCM 接口加解密（@ApiDecrypt / @ApiEncrypt）</summary>

在接口上标注 `@ApiDecrypt` / `@ApiEncrypt` 即可自动加解密请求体（`{"encryptData": "<密文>"}`）与响应 `data`（`dataType = "ENCRYPT"`），密文格式为 `base64(12 字节 IV + 密文 + 16 字节标签)`。跨端测试向量见 [api-crypto-vectors.json](./mugsun-starter-web/src/test/resources/crypto/api-crypto-vectors.json)，完整参数见[配置参考](https://mugsun.com/boot/configuration)。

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

- **确定性技术基线（`1.1.0`）**：JDK `21` · Spring Boot `4.1.4` · Jackson 3（`3.1.9`，业务主线）+ Jackson 2 BOM（`2.21.9`，中间件兼容）· Spring Cloud `2025.1.5` · Spring Cloud Alibaba `2025.1.0.0` · Nacos `3.2.4` · MyBatis-Flex `1.11.8` · Sa-Token `1.46.0` · Resilience4j `2.4.0` · jqwik `1.9.3`。
- **构建期 Enforcer 零冲突守卫**：根 `pom.xml` 强制拦截传递引入的 `spring-boot-jackson2*` 自动装配（防止双映射器破坏大整数保护与 `@MugsunView`）及旧版 `bcprov-jdk15on` / `bcpkix-jdk15on`，并前置收敛上游传递依赖安全版本。
- **570+ 单元与属性测试**：覆盖全仓 18 个代码模块的 JUnit 5 与 jqwik 属性测试，配合 Testcontainers 真实 Redis / PostgreSQL 集成基座。
- **TLA+ 形式化验证 Outbox 不变量**：`mugsun-starter-tx` 本地消息表状态机（[OutboxStateMachine.tla](./mugsun-starter-tx/src/test/resources/tla/OutboxStateMachine.tla)）经 TLC 穷举检验并发抢占、进程崩溃、租约过期与重复投递下的 `NoLostEvent` 与 `AtMostOnceSideEffect`。
- **严格发布门禁（`-Prelease`）**：强制执行 JDK 21 Javadoc `doclint=all,-missing` 且警告即失败（`failOnWarnings=true`），CI 集成 `gitleaks` 密钥扫描与工作流哈希钉死校验。

## Mugsun 开源生态

| 仓库 | 版本 | 定位 |
| --- | --- | --- |
| [mugsun-boot](https://github.com/mugsun/mugsun-boot) | `v1.1.0` | Spring Boot 4 模块化后端（权限、多租户、工作流、埋点、GIS、AI，六库方言） |
| [mugsun-pc](https://github.com/mugsun/mugsun-pc) | `v1.1.0` | Vue 3.5 + Vite 7 + Element Plus 管理后台，动态菜单权限与亮暗双主题 |
| **[mugsun-core](https://github.com/mugsun/mugsun-core)** | **`v1.1.0`** | **Maven Central 公共基座（BOM + 零 Spring 工具包 + 17 个 Spring Boot 4 Starter）** |
| [mugsun-track](https://github.com/mugsun/mugsun-track) | `v1.0.0` | 自托管浏览器埋点 SDK（`@mugsun/track-web`，行为、Web Vitals、错误与会话回放） |
| [mugsun-uniappx-ui](https://github.com/mugsun/mugsun-uniappx-ui) | `v1.1.1` | 原生 uni-app x 蒸汽模式五端 UI 组件库（151 个组件 + 9 套场景模板） |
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
