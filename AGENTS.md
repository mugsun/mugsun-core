# AGENTS.md — mugsun-core

本文件写给在本仓工作的开发者和 AI 助手。内容以本仓代码为准；与代码不一致时以代码为准，并顺手修正本文件。

## 仓库是什么

mugsun 的基础库：BOM 加核心工具与 17 个 Spring Boot Starter（共 19 个模块），发布到 Maven Central。当前版本 `2.0.0`（基于 Spring Boot 4.1.4 + Jackson 3 + JDK 25），[mugsun-boot](https://github.com/mugsun/mugsun-boot) 与 [mugsun-cloud](https://github.com/mugsun/mugsun-cloud) 依赖本仓构件。下游需要使用本地未发布改动时，先在本仓执行 `mvn -B install` 安装到本地仓库。**业务代码不放这里**，放在 mugsun-boot / mugsun-cloud。

| 模块 | 包 | 内容 |
| --- | --- | --- |
| `mugsun-bom` | — | 依赖版本统一管理（MyBatis-Flex、Sa-Token、Spring Cloud 等），只有 `pom.xml` |
| `mugsun-core-tool` | `com.mugsun.core.tool` | `api.R` / `api.ResultCode`，`exception.ServiceException` / `ForbiddenException`，`tree.TreeUtil` / `INode`，`context.UserContextHolder` / `TenantContextHolder`，`spi.BatchLookupSpi` |
| `mugsun-starter-web` | `com.mugsun.core.web` | `handler.GlobalExceptionHandler`，`crypto.*`，`jackson.*`（Jackson 3 `SafeNumberModule`、`Jackson3ContractCustomizer`、`SerializationPipelineVerifier`、`@MugsunView`），`config.MugsunWebAutoConfiguration` |
| `mugsun-starter-mybatis` | `com.mugsun.core.mybatis` | `base.BaseEntity`，`web.DuplicateKeyExceptionHandler`，`config.MugsunMybatisWebAutoConfiguration` |
| `mugsun-starter-datasource` | `com.mugsun.core.datasource` | `ReadOnly`、`ReadOnlyContext`、`ReadOnlyReplicaAspect`、`ReadReplicaProperties`、`ReadReplicaHealthTracker`、`WriteStickyTracker`、`TenantDataSourceResolver`、`WriteStickyActorResolver`、`web.WriteStickyFilter`、`config.MugsunDatasourceAutoConfiguration` |
| `mugsun-starter-lock` | `com.mugsun.core.lock` | `annotation.DistributedLock`，`template.LockTemplate` / `LockHandle`，`client.LockClient`（`RedisLockClient` / `LocalLockClient`），`exception.LockFailedException`，`config.MugsunLockAutoConfiguration` |
| `mugsun-starter-i18n` | `com.mugsun.core.i18n` | `message.I18n` / `MessageTranslator`，`source.MugsunMessageSource` / `MessageBundles` / `MessageProvider`，`locale.LocaleNegotiator`，`web.TranslateResponseAdvice` / `AcceptLanguageLocaleResolver` / `LocaleContextFilter`，`config.MugsunI18nAutoConfiguration` |
| `mugsun-starter-mq` | `com.mugsun.core.mq` | `annotation.MqListener`，`message.MqMessage`，`template.MqTemplate`，`transport.MqTransport`（`LocalMqTransport` / `RedisStreamMqTransport`），`broadcast.MqBroadcaster`，`config.MugsunMqAutoConfiguration`（默认关闭） |
| `mugsun-starter-tx` | `com.mugsun.core.tx` | `annotation.DistributedTx`，`context.TxContext`，`template.TxTemplate`，`coordinator.TxCoordinator`（`LocalTxCoordinator` / `SeataTxCoordinator`），`outbox.*`（Transactional Outbox 与幂等守卫），`config.MugsunTxAutoConfiguration`（默认关闭） |
| `mugsun-starter-xss` | `com.mugsun.core.xss` | `annotation.XssIgnore`，`sanitizer.XssSanitizer`，`web.XssFilter`，`jackson.XssStringDeserializer`，`config.MugsunXssAutoConfiguration`（默认关闭） |
| `mugsun-starter-holidays` | `com.mugsun.core.holidays` | `HolidayCalendar`，`HolidayOverrideProvider`，`config.MugsunHolidaysAutoConfiguration` |
| `mugsun-starter-observability` | `com.mugsun.core.observability` | `web.ActuatorAuthFilter`，`SaTokenActuatorAccessChecker`，`logging.LogSecrets` / `LogSecretsMasking`，`config.MugsunObservabilityAutoConfiguration`，`config.ObservabilityEnvironmentPostProcessor` |
| `mugsun-starter-doc` | `com.mugsun.core.doc` | `DocProperties`，`config.MugsunDocAutoConfiguration`，`config.DocEnvironmentPostProcessor` |
| `mugsun-starter-cache` | `com.mugsun.core.cache` | `JetCacheRedisUri`，`RedisScanSupport`，`JetCacheRedisUriEnvironmentPostProcessor`，`JetCacheDevFallbackEnvironmentPostProcessor`，`MugsunCacheAutoConfiguration` |
| `mugsun-starter-excel` | `com.mugsun.core.excel` | `ExcelUtil`，`ExcelRowHook`，`MugsunExcelAutoConfiguration` |
| `mugsun-starter-trace` | `com.mugsun.core.trace` | `W3cTraceContext`，`TraceSegment`，`TraceResolver`，`web.TraceServletFilter`，`web.TraceWebFilter`，`client.TracePropagationClientInterceptor`，`config.MugsunTraceAutoConfiguration` |
| `mugsun-starter-http` | `com.mugsun.core.http` | `HttpClientFactory`，`annotation.HttpClient`，`Bulkhead`，`config.MugsunHttpAutoConfiguration` |
| `mugsun-starter-cloud` | `com.mugsun.core.cloud` | `annotation.MugsunCloudApplication` / `Inner`，`feign.MugsunFallbackFactory`，`sentinel.MugsunFeignSentinel` / `MugsunBlockExceptionHandler`，`loadbalancer.MugsunPriorIpServiceInstanceListSupplier`，`config.FeignJacksonEnvPostProcessor` / `MugsunCloudAutoConfiguration` |
| `mugsun-starter-test` | `com.mugsun.core.test` | `MugsunTestContainers`，`AbstractIntegrationTest`（PostgreSQL 16 / Redis 7 Testcontainers 集成测试基座） |

## 分层与命名

- 包名：`com.mugsun.core.<模块>.<子包>`。
- starter 通过 `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 注册自动配置；新增自动配置类必须登记到该文件。
- 这里的类被所有下游仓依赖：改公开类签名、字段或默认行为属于破坏性变更，提交用 `type!:` 并在 CHANGELOG 写明。

本仓**没有** Flyway、租户上下文持久化或数据权限实现；那些在 mugsun-boot。

## 实体基类

`com.mugsun.core.mybatis.base.BaseEntity`：

- `id`：雪花主键（`KeyGenerators.flexId`）
- `createTime` / `updateTime`：数据库 `now()` 填充
- `isDeleted`：逻辑删除（0 正常 / 1 删除）
- `sanitizeForInsert()` / `sanitizeForUpdate()`：清掉请求体伪造的审计字段

`tenantId` 不在基类里，由下游实体按需声明。

## 返回体与异常

- `R.data(data)` / `R.success(msg)` / `R.fail(msg)` / `R.fail(ResultCode)` / `R.fail(ResultCode, msg)`
- 业务错误抛 `ServiceException`，无权限抛 `ForbiddenException`，由 `GlobalExceptionHandler` 转换

## 接口加解密

`@ApiEncrypt`（响应加密）、`@ApiDecrypt`（请求解密）可标在类或方法上，由 `EncryptResponseAdvice`、`DecryptRequestAdvice`、`ApiCryptoService` 处理。改加密格式时须与前端（mugsun-pc）同步，并补齐本仓 `mugsun-starter-web` 下相关测试。

## 分布式锁

`mugsun-starter-lock`：`@DistributedLock`（方法上）和 `LockTemplate`（代码里）两种用法，锁存在哪里由 `LockClient` 决定。

- 零配置：应用里有 Redis 连接就用 `RedisLockClient`，没有就退回 `LocalLockClient` 并打一条 WARN；`mugsun.lock.type=redis` 时找不到 Redis 拒绝启动。Redis 是可选依赖，引用 Redis 类的代码只能放在 `RedisLockClient` 和 `RedisLockClientFactory` 里。
- 不传租期 = 占到释放为止并自动续期（默认租期 30 秒，每三分之一续一次）；传了租期 = 固定租期不续。改这条默认行为属于破坏性变更。
- 切面顺序 `DistributedLockAspect.ORDER`（`HIGHEST_PRECEDENCE + 50`）在读写分离、分布式事务和默认的 `@Transactional` 外面，先拿锁，提交或回滚完成后再放锁。已有事务内可用 `executeAfterCommit` 或 `releaseAfterTransaction` 延后释放。
- 释放和续期必须比对持有者令牌（Redis 里用脚本一次做完），不能改成直接删键。
- `RedisLockClientTest` 用 Testcontainers 起真实 Redis，没有 Docker 的机器自动跳过；改了 Redis 命令或脚本要在有 Docker 的机器上跑过它。

## 多语言

`mugsun-starter-i18n`：返回前把 `R.msg` 翻译成请求的语言（`TranslateResponseAdvice`），代码里取文案用 `I18n.get`，语言由 `LocaleNegotiator` 按请求头 `Accept-Language` 定。

- 零配置：类路径 `i18n/*.properties` 自动读（文件名 `名字_语言.properties`，键是中文原文，一行里第一个等号左边整个是键），类路径根目录的 `messages*.properties` 也读。支持的语言 = 默认语言 + 简体中文 + 有翻译文件的语言；`mugsun.i18n.supported-locales` 写了就只认默认语言和写的那几种。
- 找文案从具体到笼统（`zh_TW` → `zh` → 不带语言的兜底文案），不回退到服务器操作系统的语言；找不到原样返回，不报错。改这些默认行为属于破坏性变更。
- 各模块返回给用户的提示语（`ResultCode`、抛给前端的 `ServiceException`）新增或改字时，同步改 `mugsun-starter-i18n/src/main/resources/i18n/mugsun-core_en.properties`，键要和代码里的中文一字不差。`BuiltInTranslationsTest` 只查得出 `ResultCode` 漏翻译，别的靠自己核对。
- 只有 `web` 包和 `MugsunI18nAutoConfiguration.ServletI18nConfiguration` 可以引用 Servlet、Spring MVC、spring-web 的类：非 Servlet 应用也要能引入这个模块，`MugsunI18nAutoConfigurationTest` 里有一条测试把关。
- `TranslateResponseAdvice` 只动 `msg` 不动 `data`；换提示语时复制一份 `R`，不改原对象（原对象可能是共用的常量）。顺序 `TranslateResponseAdvice.ORDER`（`HIGHEST_PRECEDENCE + 1000`）排在响应加密前面。
- 过滤器里的语言由 `LocaleContextFilter`（顺序 `HIGHEST_PRECEDENCE + 5`）管：用名为 `localeResolver` 的 Bean 定语言、放成当前语言，并把请求包一层让 `request.getLocale()` 返回它。它必须排在 Spring Boot 的 `RequestContextFilter`（顺序 -105）前面，包请求那一步也不能去掉：`RequestContextFilter` 会按 `request.getLocale()` 重设当前语言。`localeResolver` 到第一次请求时才取，不要改成创建时注入。请求处理完往回走时，排在 `RequestContextFilter` 前面的过滤器取到的是默认语言，那里要用 `I18n.negotiate(请求头)` 自己定。
- `messageSource` 在容器启动的很早阶段创建，`MessageProvider` 要等第一次查文案才去容器里找（`LazyProviders`），不要改成创建时注入，否则会把数据库连接过早拉起来。
- 查文案的路上出错（`MessageProvider` 报错或建不起来、应用自己的 `messageSource` 报错）不能让请求失败：改用翻译文件里的文案或原文，同时记一条 WARN（同一类错一分钟最多一条）。这些地方不要改成不记日志的空 `catch`；`MessageProvider` 建不起来时一分钟后才重试，不要改成每次查文案都重试。

## 组件速查

| 需求 | 类 |
| --- | --- |
| 统一返回 | `com.mugsun.core.tool.api.R` |
| 结果码 | `com.mugsun.core.tool.api.ResultCode` |
| 实体基类 | `com.mugsun.core.mybatis.base.BaseEntity` |
| 树构建 | `com.mugsun.core.tool.tree.TreeUtil` |
| Excel | `com.mugsun.core.excel.ExcelUtil`（`mugsun-starter-excel`） |
| 加解密注解 | `com.mugsun.core.web.crypto.ApiEncrypt` / `ApiDecrypt` |
| 分布式锁 | `com.mugsun.core.lock.annotation.DistributedLock` / `com.mugsun.core.lock.template.LockTemplate` |
| 读写分离 | `com.mugsun.core.datasource.ReadOnly` / `com.mugsun.core.datasource.ReadOnlyContext` |
| 多语言取文案 | `com.mugsun.core.i18n.message.I18n` |

## 测试与构建

```bash
mvn -B install                                      # 编译、测试并安装到本地仓库
mvn -B install -DskipTests                          # 仅安装本地构件供下游联调
mvn -B -Prelease test-compile javadoc:jar -DskipTests  # 校验严格 Javadoc doclint
python3 scripts/ci/check-workflows.py .github/workflows
```

发布中央仓库走 `.github/workflows/publish-central.yml`（`-Prelease`），日常开发不要本地 `deploy`。

## 提交与审查

- Conventional Commits，主题中文，不超过 50 字，不用 emoji；详见 `.github/COMMIT_CONVENTION.md`。
- `CHANGELOG.md` 每行不超过 80 个字符。
- 接口加密公开测试向量在 `mugsun-starter-web/src/test/resources/crypto/api-crypto-vectors.json`，`.gitleaks.toml` 要求路径、精确值和单条规则（`generic-api-key`）同时匹配才放行。
- 改动 `.github/workflows/`、`.gitleaks.toml`、BOM 依赖版本或加解密实现属于敏感改动，合并前须经过严格安全审查并确保 CI 全绿，禁止 force push 到 `main`。
