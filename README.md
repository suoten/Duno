# Duno（盾诺）

**面向安全合规场景的企业应用基座。**

Duno 从空仓库独立建设，采用模块化单体架构，目标是让安全能力成为默认能力，而不是项目上线前的补丁。

> 当前版本：v0.1.0 · 工程初始化阶段  
> 状态：工程骨架已建立；运行构建与集成测试尚待 CI/本地环境验证。

## 设计目标

- 默认安全：不提供出厂弱口令，不在代码中写入生产密钥。
- 三员分立：系统管理员、安全保密管理员、安全审计员职责互斥。
- 可验证审计：关键安全事件可追溯，审计完整性可独立核验。
- 国密兼容：密码算法实现与密码设备通过 SPI 解耦。
- 易部署、易理解：优先提供清晰默认配置、可读错误和渐进式初始化体验。

## 技术基线

- Java 17、Spring Boot 3.3.x、Maven
- PostgreSQL 16（后续适配 MySQL 8）
- Vue 3、TypeScript、Vite（管理端逐步建设）
- 密码能力规划：Bouncy Castle 软实现 + 密码机 SPI

## 仓库结构

| 路径 | 职责 |
| --- | --- |
| `duno-core` | 通用响应、错误码与基础类型 |
| `duno-server` | Spring Boot 应用入口与健康检查 |
| `duno-web` | Vue 3 + TypeScript 管理端前端 |
| `deploy` | 容器与部署配置 |
| `docs` | 架构、开发与版本文档 |

后续按领域逐步增加 `duno-crypto`、`duno-auth`、`duno-identity`、`duno-datascope`、`duno-audit`、`duno-report`、示范业务和独立核验 CLI。

## 快速开始

### 前置条件

- JDK 17+
- Maven 3.9+
- Docker / Docker Compose（启动 PostgreSQL 时需要）

### 构建

```bash
mvn -B clean verify
```

### 启动

```bash
mvn -pl duno-server -am spring-boot:run
```

健康检查：`GET http://localhost:8080/actuator/health`

## 本地开发

详细步骤见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。启动 PostgreSQL：

```bash
docker compose up -d postgres
```

启动后端：

```bash
mvn -pl duno-server -am spring-boot:run
```

启动前端：

```bash
cd duno-web
npm install
npm run dev
```

## 安全说明

首次初始化、身份认证、三员分立和审计功能尚未在此工程初始化版本中交付。**不要将 v0.1.0 当作生产环境安全产品部署。** 发现安全问题请遵循 [SECURITY.md](SECURITY.md)。

## 版本策略

每个版本都应经过代码审查、自动化构建和测试，再创建版本标签并发布变更说明。未经实际执行的检查不会标记为通过。

## 许可证

Apache-2.0，见 [LICENSE](LICENSE)。
