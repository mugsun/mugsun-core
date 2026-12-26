# 贡献指南

本仓库的贡献流程以账号默认指南为准（中文）：

**[贡献指南](https://github.com/mugsun/.github/blob/main/CONTRIBUTING.md)** · [English](https://github.com/mugsun/.github/blob/main/CONTRIBUTING_EN.md)

安全漏洞请按 [SECURITY.md](https://github.com/mugsun/.github/blob/main/SECURITY.md) 私密报告，不要公开开 Issue。

## 本仓要点

- 默认分支：`main`
- 提交信息：Conventional Commits，主题中文；详见 [`.github/COMMIT_CONVENTION.md`](./.github/COMMIT_CONVENTION.md)
- 变更记录：见 [CHANGELOG.md](./CHANGELOG.md)
- 文档：[docs.mugsun.com](https://docs.mugsun.com/)
- 最新发布版：`1.0.0`，基于 Spring Boot 4 + Jackson 3，发布于 Maven Central
- 主干的开发版本以根 `pom.xml` 为准；下游需要本地联调未发布改动时，先执行 `mvn -B clean install -DskipTests`
- 许可：MIT，见 [LICENSE](./LICENSE)
- 发布：创建 GitHub Release 或手动触发 `Publish to Maven Central` workflow
