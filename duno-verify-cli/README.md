# Duno 独立审计链核验工具

该工具以**只读数据库连接**读取审计链，在 CLI 进程内使用 Java SHA-256 重新计算事件摘要，并逐条检查链位置、前序摘要和事件摘要。它不调用 Duno 服务端核验 API，也不写入数据库。

## 环境要求

- Java 17+
- PostgreSQL 数据库连接
- 具备 `duno_security_event` 表 SELECT 权限的专用数据库账号

建议创建只读核验账号，并通过环境变量注入凭据。不要把密码写入命令行参数、脚本或版本库。

## 构建

在仓库根目录执行：

```bash
mvn -pl duno-verify-cli -am -DskipTests package
```

生成文件：

```
duno-verify-cli/target/duno-verify-cli-0.1.0.jar
```

## 执行

Linux / macOS：

```bash
export DUNO_DB_USER=duno_audit_reader
export DUNO_DB_PASSWORD='由密钥管理系统注入的密码'
java -jar duno-verify-cli/target/duno-verify-cli-0.1.0.jar \
  --url jdbc:postgresql://127.0.0.1:5432/duno
```

PowerShell：

```powershell
$env:DUNO_DB_USER = "duno_audit_reader"
$env:DUNO_DB_PASSWORD = "由密钥管理系统注入的密码"
java -jar duno-verify-cli/target/duno-verify-cli-0.1.0.jar --url "jdbc:postgresql://127.0.0.1:5432/duno"
```

## 退出码

| 退出码 | 含义 |
| --- | --- |
| 0 | 审计链完整 |
| 1 | 链位置、前序摘要或事件摘要校验失败 |
| 2 | 命令参数或凭据配置错误 |
| 3 | 数据库连接或核验执行错误 |

成功时输出核验记录数和末尾摘要；失败时输出首个异常链位置与错误代码。工具不输出审计事件详情。

## 信任边界

核验程序独立计算 SHA-256，但为了复用 PostgreSQL JSONB 的规范文本表示，事件规范化 JSON 文本由数据库查询返回。因此这不是完全脱离数据库的离线证据验证。拥有数据库超级用户权限的攻击者仍可能重写整条链并重新计算摘要。生产环境还应定期将链头摘要锚定到独立、不可变的外部存储或可信时间戳服务，并将核验结果异地留存。
