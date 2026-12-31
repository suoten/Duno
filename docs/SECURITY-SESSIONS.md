# 登录会话管理

Duno 使用 Spring Security 的服务端 HTTP Session。V89 增加共享 PostgreSQL 会话登记表；应用仅持久化 Servlet Session ID 的 SHA-256 摘要，不保存原始 Session ID。

## API

- `GET /api/v1/security/sessions`：列出当前账户的未过期会话，标记当前会话，并返回创建时间、最近活动时间、过期时间、来源 IP 和 User-Agent。
- `POST /api/v1/security/sessions/{sessionToken}/revoke`：撤销当前账户名下指定会话。token 必须为 64 位小写十六进制 SHA-256 摘要；跨账户撤销不会暴露目标会话是否存在。

两个接口都要求完整认证（包括 MFA 完成权限），并继续受 Spring Security CSRF 保护。服务端从认证主体解析用户，不接受客户端提交 user ID。

## 撤销语义

- 撤销当前会话时，当前请求立即清除 SecurityContext 并使 HTTP Session 失效。
- 撤销其他会话时，共享数据库记录立即标记 `revoked_at`；该会话在下一次到达任一应用实例时，由安全过滤器拒绝并失效。
- 会话登记使用数据库 upsert 条件阻止已撤销摘要重新激活，因此并发请求不能覆盖撤销结果。
- 会话登记只对具备 `MFA_COMPLETE` 权限的完整认证会话生效；MFA 挑战会话不会进入会话清单。
- 用户停用后不能再登记或管理会话；用户删除时通过外键级联清理会话记录。

## 数据与隐私

- 数据库仅存 Session ID 的 SHA-256 摘要；API 返回该摘要作为撤销 token，不返回原始 Session ID。
- IP 取 Servlet 容器提供的 remote address，不直接信任客户端传入的 `X-Forwarded-For`。
- User-Agent 截断为最多 512 个字符。
- 会话清单仅查询当前用户，不能通过参数读取其他账户的会话。
- 后台维护任务默认每天运行一次，启动后延迟 2 分钟首次执行；仅清理已过期或已撤销超过保留期限的记录，默认保留 90 天。每轮最多删除 500 条，并使用 `FOR UPDATE SKIP LOCKED`，允许多实例并发执行而不争抢同一批记录。
- 撤销操作写入 `duno_security_event`，审计详情只保留摘要前缀。

## 验证与边界

单元测试覆盖摘要生成、MFA 完成会话登记、挑战会话排除、撤销与登记并发竞争、撤销审计和会话失效。Flyway V89 建立会话表及索引。

安全中心已提供会话清单、当前会话标记、手动刷新和会话撤销 UI。仍未提供设备指纹、地理位置推断、主动推送式跨节点失效通知或主动推送式跨节点失效通知；历史会话元数据按默认 90 天保留期限定期清理，清理参数可通过 `DUNO_SESSION_RETENTION_DAYS`、`DUNO_SESSION_CLEANUP_BATCH_SIZE`、`DUNO_SESSION_CLEANUP_INTERVAL_MS` 和 `DUNO_SESSION_CLEANUP_INITIAL_DELAY_MS` 调整；跨节点撤销依赖目标会话下一次请求触发过滤器。代理环境下的真实客户端 IP 需要在受信任反向代理和 Spring ForwardedHeader 策略配置后另行验收。
