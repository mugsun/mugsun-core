# 更新日志

本文件记录 [mugsun-core](https://github.com/mugsun/mugsun-core) 的重要变更，
格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循
[语义化版本](https://semver.org/lang/zh-CN/)。

## [Unreleased]

## [2.0.0] - 2027-01-01

全仓编译与运行基线正式升级至 JDK 25 LTS（与 `mugsun-boot`、`mugsun-cloud`、
`mugsun-start` 全生态统一 JDK 25 + Spring Boot 4.1.4 + Jackson 3），
公开 API 与 `1.2.0` 源码完全兼容。

### 变更

- 破坏性变更：最低编译与运行要求由 JDK 21 升级至 JDK 25 LTS（classfile 69）；
  JDK 21 项目请继续锁定 `1.2.0`
- 全仓 19 个模块及 `mugsun-bom` 版本升至 `2.0.0`
- CI、Maven Central 发布流水线与 `-Prelease` Javadoc 门禁全面切换至 JDK 25

## [1.2.0] - 2027-01-01

基于 JDK 21、Spring Boot 4.1.4 与 Jackson 3 的生产可靠性增强版本，新增有界本地缓存
`BoundedLocalCache`、事务提交后回调 `TransactionHooks`、`LockTemplate`
外层事务延迟解锁与 MyBatis-Flex `FlexTransactionSupport`，同时保持 `OutboxStore`
`v1.1.0` 二进制 SPI 兼容。

### 新增

- `mugsun-starter-cache`：新增 `BoundedLocalCache`（有界容量 + 单飞防击穿）与
  `RedisScanSupport.scan` 流式扫描接口
- `mugsun-starter-lock`：`LockTemplate` 新增 `releaseAfterTransaction` 与
  `SpringTransactionLockBridge`，`@DistributedLock` 在外层 `@Transactional`
  下自动延后至事务完成后解锁并拦截异步返回类型；`LockWatchdog` 改为有界虚拟线程池
- `mugsun-starter-tx`：新增 `TransactionHooks` / `SpringTransactionHookBridge`、
  `OutboxStore` 默认 CAS 契约 `tryMark*`、`FlexTransactionSupport`（兼容
  `FlexTransactionManager` + `FlexDataSource` 并修复 Savepoint 回滚代理吞错）

### 变更

- 全仓 19 个模块版本升至 `1.2.0`
- `mugsun-starter-mq`：非安全字符或超长标签派生消费组改用定长 SHA-256 哈希后缀
  （`tag-[prefix]~<16hex>`），安全字符组名（`[A-Za-z0-9_-]`，≤48 字符）保持不变；
  纯空白标签独立分组，仅空字符串匹配全部消息
- `mugsun-starter-tx`：Outbox 桥接本地 MQ 改为严格投递（`sendChecked`），
  无匹配订阅者或消费失败会触发重试与死信，与 `mugsun-starter-mq` 配套升级；
  `last_error` 保存结构化脱敏诊断（根因类、错误码、traceId 与 ≤256B 脱敏摘要）
- 破坏性变更：`mugsun-starter-trace` 移除 `MugsunTraceAutoConfiguration`
  顶层公开方法 `mugsunTracePropagationInterceptor()`，改按 `spring-web`
  类路径条件装配，直接调用方请改为按需注入同名 Bean
- `mugsun-starter-mq`：`RedisStreamMqTransport.isRunning()` 专指生命周期状态，
  新增 `areWorkersHealthy()` 检查消费线程存活

### 修复

- `mugsun-starter-tx`：修复 Outbox 租约回收误杀未尝试行、单条脏数据阻塞批次、
  `pollOnce` 未启 `REQUIRES_NEW` 事务跳过 `SKIP LOCKED`、PG/Oracle/DM 重复事件
  污染事务（`25P02`）及 Linux 纳秒时间写入 `TIMESTAMP(6)` 四舍五入进位问题
- `mugsun-starter-trace`：修复同步 `Mono` 场景 OTel Scope 泄漏，绑定
  `TraceServletFilter` `ORDER = -200` 并在 `ASYNC`/`ERROR` 派发生成子 `spanId`

- `mugsun-starter-mq`：Redis Stream 建组与 `NOGROUP` 补组失败退避重试，
  消费线程异常退出自动重建，停机重启围栏防旧线程误认领/确认，
  `trimAckedOnly` 增加近似 `MAXLEN ~` 硬顶兜底防僵尸消费组致 OOM
- `mugsun-starter-http`：声明式客户端静态解析幂等动词（fail-closed、忽略大小写、
  支持父接口继承、拦截动态 `HttpMethod`/`Optional<HttpMethod>`），保留自定义
  请求工厂重试能力，重试改为指数退避+抖动并尊重 `Retry-After`，舱壁信号量
  收窄至单次尝试内避免退避等待占槽
- `mugsun-starter-tx`：`SeataTxCoordinator` 提交失败不再二次终结，保留原异常与 XID
- `mugsun-starter-datasource`：关闭读写分离时不解析数据源，Redis 与 Micrometer
  子装配改用 `@ConditionalOnSingleCandidate`，并修复单测 Gauge 弱引用 GC 抖动
- `mugsun-starter-datasource`：为 Micrometer 只读副本健康度与延迟 `Gauge` 启用
  `strongReference(true)`，防止临时 Lambda 被 GC 回收后指标退化为 `NaN`

## [1.1.0] - 2026-12-30

基于 JDK 21、Spring Boot 4.1.4 与 Jackson 3 的小版本更新，新增共享读写分离
Starter `mugsun-starter-datasource`（共 19 个模块），并修复 Outbox 自动装配
顺序、OTLP W3C 链路桥接与 JetCache 环境变量口令兜底。

### 新增

- `mugsun-starter-datasource`：新增零业务耦合读写分离底座并纳入 `mugsun-bom`，
  提供 `@ReadOnly`、`ReadOnlyContext.forcePrimary`、`ReadOnlyReplicaAspect`、
  `WriteStickyTracker` / `WriteStickyFilter`（无 Redis 自动本地回退）与
  `ReadReplicaHealthTracker`（2s 建连超时收紧、复制延迟熔断、断连重试主库与
  Micrometer 指标），支持租户解析 SPI 与 `tenant_*` 前缀保护，兼容非 Servlet 环境

### 变更

- 父 POM 升级至 Spring Boot `4.1.4`（同步对齐 Jackson 3 `3.1.9`、Jackson 2
  `2.21.9` 与 Tomcat `11.0.30`），全仓 19 个模块版本升至 `1.1.0`

### 修复

- `mugsun-starter-tx`：为 `MugsunOutboxAutoConfiguration` 显式声明在
  `JdbcTemplateAutoConfiguration` 与 `MugsunMqAutoConfiguration` 之后求值，
  移除无条件注册的失败占位 `OutboxPublisher`，默认转发至 `MqTemplate`，
  并新增 `mugsun.tx.outbox.relay-enabled` 开关支持仅消费域关闭中继轮询
- `mugsun-starter-trace`：消除 `mugsunTraceOtlpObservationHandler` 与
  `ObservationRegistry` 的循环依赖，通过 `SegmentAwareIdGenerator` 与
  `SegmentTracingObservationHandler` 无损桥接 W3C `TraceSegment` 至 OTel Span
- `mugsun-starter-cache`：将 JetCache 环境后处理器顺序移至
  `ConfigDataEnvironmentPostProcessor` 之后，补齐
  `MUGSUN_REDIS_PASSWORD` 与 `MUGSUN_REDIS_DATABASE` 环境变量兜底，
  修复带口令 Redis 场景合成 URI 漏口令导致的 `NOAUTH` 故障

## [1.0.0] - 2026-12-26

首个 `1.0.0` 正式发布版本，基于 JDK 21、Spring Boot 4.1.3 与 Jackson 3，
包含依赖管理 BOM、核心工具库与 16 个 Spring Boot Starter（共 18 个模块）。

### 依赖管理与工具

- `mugsun-bom`：统一管理本仓 18 个模块及核心第三方依赖版本（Jackson 3/2、
  MyBatis-Flex、Sa-Token、JetCache、FastExcel、Jsoup、BouncyCastle、
  Resilience4j、Spring Cloud 2025.1、Nacos 3.2.4 与 jqwik）
- `mugsun-core-tool`：零 Spring 依赖的统一返回 `R`、`ResultCode`、业务异常
  `ServiceException`/`ForbiddenException`、防成环 `TreeUtil` 及跨模块 SPI

### Web、安全与持久化

- `mugsun-starter-web`：全局异常处理、Jackson 3 大整数安全序列化、
  `@MugsunView` 四级角色视图过滤、Sa-Token 注解鉴权与 SM4-GCM 接口传输加解密
- `mugsun-starter-mybatis`：MyBatis-Flex 自动装配、`BaseEntity` 雪花主键与
  逻辑删除、多库唯一约束冲突统一转换（含达梦错误码映射）
- `mugsun-starter-xss`：基于原生 Jsoup 的入站表单与 JSON XSS 净化（默认关闭），
  支持 `STRICT`/`RELAXED`/`ESCAPE` 模式、路径排除与 `@XssIgnore`
- `mugsun-starter-i18n`：零配置 `Accept-Language` 响应文案与占位符翻译，
  支持 `i18n/*.properties` 与 `MessageProvider` 数据库扩展

### 分布式基础设施

- `mugsun-starter-lock`：`@DistributedLock` 与 `LockTemplate` 分布式锁，
  支持 Redis 自动续期与无 Redis 时单机降级
- `mugsun-starter-cache`：JetCache Redis URI 自动合成与口令编码核对、
  非生产环境无 Redis 自动降级及 `RedisScanSupport` 分批扫描
- `mugsun-starter-mq`：统一消息门面（默认关闭），支持本地分发、
  Redis Stream 消费组（`XACK`/重试/死信/`XCLAIM`）与集群广播 `MqBroadcaster`
- `mugsun-starter-tx`：分布式事务门面（默认关闭），提供本地事务桥接、
  Transactional Outbox 本地消息表、幂等消费守卫与 Seata XID 透传
- `mugsun-starter-cloud`：微服务基座，提供 `@MugsunCloudApplication`、`@Inner`、
  OpenFeign + Jackson 3 适配、Sentinel 多语言 429 响应与优先 IP 负载均衡

### 可观测、扩展与测试

- `mugsun-starter-trace`：W3C `traceparent` 与 `X-Trace-Id` 解析传播，
  支持 Servlet / WebFlux 双栈与 `RestClient` 出站拦截器
- `mugsun-starter-observability`：Actuator 端点 fail-closed 鉴权门控与
  `LogSecretsMasking` 日志凭证出口脱敏
- `mugsun-starter-doc`：SpringDoc OpenAPI 零样板装配，支持多分组配置且生产默认关闭
- `mugsun-starter-http`：基于 `HttpServiceProxyFactory` 的声明式 HTTP 客户端，
  内置超时、幂等重试与并发舱壁
- `mugsun-starter-excel`：基于 FastExcel 的导入导出工具，支持流式写出与行级钩子
- `mugsun-starter-holidays`：中国法定节假日与调休工作日历，支持配置与动态覆写
- `mugsun-starter-test`：PostgreSQL 16 / Redis 7 惰性单例容器与集成测试基座

[Unreleased]: https://github.com/mugsun/mugsun-core/compare/v2.0.0...main
[2.0.0]: https://github.com/mugsun/mugsun-core/compare/v1.2.0...v2.0.0
[1.2.0]: https://github.com/mugsun/mugsun-core/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/mugsun/mugsun-core/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/mugsun/mugsun-core/releases/tag/v1.0.0
