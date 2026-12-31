# Duno 独立审计链核验工具

该工具以**只读数据库连接**读取审计链，在 CLI 进程内使用 Java SHA-256 重新计算事件摘要，并逐条检查链位置、前序摘要和事件摘要。它不调用 Duno 服务端核验 API，也不写入数据库。

## 环境要求

- Java 17+
- PostgreSQL 数据库连接
- 具备 `duno_security_event` 表 SELECT 权限的专用数据库账号

建议创建专用只读核验账号，并仅授予审计事件表的 SELECT 权限；不要使用应用写入账号、数据库所有者或超级用户运行核验。最小权限示例（请由 DBA 在目标数据库执行，并通过密钥管理系统设置强密码）：

```sql
CREATE ROLE duno_audit_reader LOGIN PASSWORD '<由密钥管理系统生成的强密码>';
GRANT CONNECT ON DATABASE duno TO duno_audit_reader;
GRANT USAGE ON SCHEMA public TO duno_audit_reader;
GRANT SELECT ON TABLE public.duno_security_event TO duno_audit_reader;
```

不要授予该账号 INSERT、UPDATE、DELETE、DDL、表所有权或 `pg_read_all_data` 等宽泛权限。CI 会使用独立只读账号实际运行检查点导出/比对，并验证其无法写入、修改或删除审计事件。

通过环境变量注入凭据。不要把密码写入命令行参数、脚本或版本库。

## 构建

在仓库根目录执行：

```bash
mvn -pl duno-verify-cli -am -DskipTests package
```

生成文件：

```
duno-verify-cli/target/duno-verify-cli-0.1.0.jar
```

## 执行与检查点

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

首次完成全链核验后导出链头检查点：

```bash
java -jar duno-verify-cli/target/duno-verify-cli-0.1.0.jar \
  --url jdbc:postgresql://127.0.0.1:5432/duno \
  --checkpoint-out /secure-export/duno-audit.checkpoint
```

输出文件采用严格的 UTF-8 版本化键值格式，包含格式版本、链位置、链头摘要和 UTC 创建时间。导出使用 CREATE_NEW 语义，目标文件已存在时拒绝覆盖。只有全链验证通过后才会写出检查点。

将文件复制到**独立管理的不可变/WORM存储、离线介质或可信见证系统**后，在后续核验时比对：

```bash
java -jar duno-verify-cli/target/duno-verify-cli-0.1.0.jar \
  --url jdbc:postgresql://127.0.0.1:5432/duno \
  --checkpoint /secure-import/duno-audit.checkpoint
```

比较会验证检查点所指向的历史链位置，因此审计链在检查点之后正常追加事件仍可匹配。若当前链短于锚点或该位置摘要不同，工具返回退出码 1 和明确的 mismatch code。检查点位置为 0 表示空链创世摘要。不能同时指定 `--checkpoint` 和 `--checkpoint-out`。

## 退出码

| 退出码 | 含义 |
| --- | --- |
| 0 | 审计链完整，且指定检查点匹配（如有） |
| 1 | 链完整性失败或检查点不匹配 |
| 2 | 命令参数、检查点格式或凭据配置错误 |
| 3 | 数据库连接/核验执行错误，或检查点文件读写失败 |

成功时输出核验记录数和末尾摘要；失败时输出首个异常链位置或检查点错误代码。工具不输出审计事件详情。

## 信任边界

检查点文件只是**可携带的链头证据**，本身不具备防篡改属性。若文件保存在数据库同一主机、同一可写目录或同一管理域内，攻击者可能同时改写数据库和检查点。必须由独立权限域将检查点送入 WORM/对象锁存储、离线介质或可信见证服务，才形成外部锚定。Duno 当前提供检查点导出与比对原语，不替代外部存储的访问控制、不可变策略、签名或时间戳服务。

此外，核验程序独立计算 SHA-256，但为了复用 PostgreSQL JSONB 的规范文本表示，事件规范化 JSON 文本仍由数据库查询返回。因此这不是完全脱离数据库的离线证据验证；拥有数据库超级用户权限的攻击者仍可能重写整条链并重新计算摘要。生产环境应定期外部锚定并异地留存核验结果。
