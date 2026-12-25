# Duno（盾诺）

**面向企业应用开发的安全优先后台框架。**

Duno 的目标不是提供一套只能展示的管理模板，而是让开发者能够通过后台建模、生成业务 CRUD、配置菜单与权限，并在清晰的安全边界内持续扩展自己的业务系统。

> 当前版本：0.1.0-dev（重建中的开发基线）  
> 当前状态：工程骨架、PostgreSQL 迁移基础、统一 API 基础、前端起始界面和三员分立策略/角色分配服务正在建设中。尚未达到可生产部署状态。

## 产品体验原则

- **先让用户会用：** 后台以工作任务组织功能，提供清晰的首次使用引导和合理默认值。
- **开发路径短：** 在线建模后可生成真实数据表、菜单和通用 CRUD；进一步支持独立源码生成。
- **只展示可用能力：** 不把内部开发状态、调试入口或未交付功能放进普通用户菜单。
- **安全在服务端落实：** 前端隐藏按钮不等于授权；关键操作必须由服务端校验并留下可核验记录。
- **诚实交付：** 每项能力区分已实现、已验证和待实现；静态页面不冒充真实业务功能。

## 技术基线

- Java 17、Spring Boot 3.3.x、Maven
- PostgreSQL 16（MySQL 8 兼容性作为后续适配目标）
- Vue 3、TypeScript、Vite
- 国密能力规划：Bouncy Castle 软实现与密码设备 SPI 解耦

## 计划中的产品模块

| 模块 | 目标能力 |
| --- | --- |
| 工作台 | 待办、快捷入口、业务概览和新手引导 |
| 系统管理 | 用户、部门、岗位、角色、菜单、字典、参数 |
| 权限中心 | RBAC、API/按钮权限、数据范围、多租户边界、三员分立 |
| 开发工具 | 在线建模、字段管理、数据库迁移、CRUD、源码生成 |
| 业务中心 | 工作流、审批、工单、项目、消息、任务调度 |
| 安全中心 | 登录保护、MFA、国密、密钥管理、脱敏、审计链 |
| 运维中心 | 健康检查、监控、备份恢复、异常告警 |
| 合规中心 | 等保/密评自检矩阵、证据管理、审计链核验和报告 |

## 仓库结构

- `duno-core`：通用响应与核心基础类型
- `duno-server`：Spring Boot 应用、API、数据库迁移和领域服务
- `duno-web`：Vue 3 + TypeScript 管理端
- `docs`：架构、安全边界、开发和交付文档
- `.github/workflows`：后端和前端持续集成

后续按领域拆分 `duno-auth`、`duno-identity`、`duno-datascope`、`duno-crypto`、`duno-audit`、`duno-report`、工作流、示范业务和独立核验 CLI。

## 本地开发

前置条件：JDK 17+、Maven 3.9+、Node.js 22+、Docker Compose。

```bash
docker compose up -d postgres
mvn --batch-mode clean verify
mvn -pl duno-server -am spring-boot:run
```

前端：

```bash
cd duno-web
npm install
npm run typecheck
npm run build
npm run dev
```

健康检查：`GET http://localhost:8080/actuator/health`。

本地数据库默认值仅用于开发环境，不得用于生产部署。生产环境必须通过受控密钥管理注入数据库凭据，并在认证、授权、初始化和安全测试闭环完成前限制服务访问。

生产环境启用 `production` profile（`SPRING_PROFILES_ACTIVE=production`），并通过受控密钥管理提供 `DUNO_DATABASE_URL`、`DUNO_DATABASE_USERNAME` 和 `DUNO_DATABASE_PASSWORD`；生产 profile 不提供数据库连接默认值，缺少配置时应用应启动失败。认证、授权、初始化和安全测试闭环完成前，必须限制服务访问。

每个请求的 `X-Trace-Id` 由服务端生成，不信任客户端提交的同名请求头，避免伪造日志关联标识。

## 当前已提交的实现边界

- Spring Boot 工程、PostgreSQL/Flyway 基础和健康检查。
- 统一 API 响应、追踪 ID 和全局异常处理基础。
- 身份/部门/用户/角色/安全事件的初始数据库迁移。
- 三员分立角色枚举、互斥策略和角色分配服务。
- 角色分配服务在互斥违规时通过独立事务记录 `PERM_SOD_VIOLATION`。
- 当前角色分配服务尚未开放 HTTP API；调用方必须提供来自可信认证主体的操作者 ID。正式登录和授权闭环完成前，不得将其暴露给不可信调用方。

## 尚未交付的关键能力

正式登录与会话、TOTP、初始化向导、完整 RBAC/API 授权、菜单树和动态路由、在线建模与安全字段迁移、一键 CRUD、Java/Vue 源码生成、数据权限、国密密钥管理、审计哈希链、工单 Demo、合规报告和端到端部署验收。

## 安全与版本

当前开发版本不是生产安全产品，不应承载真实敏感业务数据。安全问题请遵循 [SECURITY.md](SECURITY.md)。

每次开发变更提交到 GitHub；构建与测试结果以仓库 GitHub Actions 为准。只有实际成功的构建和测试才会标记为通过。完整功能、集成验证和交付验收完成后，再统一制作源码 ZIP 与 Docker 部署包。

## 许可证

Apache-2.0，见 [LICENSE](LICENSE)。
