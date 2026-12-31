# 在线建模：安全 DDL 执行器实施边界

本文定义从“元数据发布与只读核验”进入“物理数据库执行”前必须满足的安全约束。它是实现与验收规格，不代表执行器已经存在。

## 当前真实状态

当前在线建模链路已具备模型草稿、字段/索引/关系元数据、不可变发布快照、SQL SHA-256、迁移计划、独立审批、预检、PREPARED 任务和 append-only 任务事件。

执行仍被明确关闭，而且不只是应用层开关：

- V23 的迁移任务表将 `execution_enabled` 默认设为 FALSE，并以 CHECK constraint 强制其始终为 FALSE。
- V24 的数据库触发器拒绝任何 `execution_enabled` 开启，并只允许 `PREPARED -> CANCELLED` 状态变化。
- V25 的任务事件触发器只接受 `TASK_PREPARED` 和 `TASK_CANCELLED`，事件表不可更新/删除。
- V91 为任务事件表增加独立的 `BEFORE TRUNCATE` 语句级触发器，复用不可变事件拒绝函数；即使尝试整表清空，也会以 SQLSTATE `55000` 拒绝。PostgreSQL 16 CI 同时验证逐行 UPDATE、DELETE 和整表 TRUNCATE 均不能修改/清除事件证据。
- V88 增加延迟约束触发器，要求 PREPARED/CANCELLED 任务在同一事务提交对应的 append-only 生命周期事件；任务记录本身也禁止删除，避免留下无审计轨迹的任务或清除任务证据。
- V90 为迁移任务增加发布契约绑定：记录 `install_release_number`、`install_release_sha256` 和 `install_table_name`，并通过复合外键关联不可变发布记录；任务创建时由数据库核对该版本必须等于迁移记录的 `from_release`，任务后续不能修改绑定。历史任务按其 `from_release` 尝试回填；无法找到发布契约的历史任务会在服务端复核时 fail closed。
- 重复准备请求复用既有任务前，服务端会重新锁定任务、迁移记录、审批和模型，并复核迁移计划摘要、发布契约摘要/表名/版本、审批有效期、三方职责分离、草稿/发布版本及任务状态；不能仅凭任务记录存在就直接返回。
- 服务端 `inspectMigrationTask` 目前始终返回 `executionEnabled=false`，并将“平台尚未开放真实 DDL 执行”列为阻断项。
- 当前模型发布（`POST /api/v1/developer/models/{id}/releases`）只记录元数据快照，不创建物理表。不能把发布成功理解为数据库表已创建。
- 新增只读接口 `GET /api/v1/developer/models/{id}/releases/{releaseNumber}/ddl-plan`：从不可变发布快照重建表/索引/外键语句，要求重建 SQL 与已摘要校验的 `snapshot.sql` 完全一致，并检查外键目标发布契约、目标物理表、物理字段类型及有效、就绪且存活的单列唯一索引；同时检查当前 schema 中是否已有对象占用待创建的索引名。现在还会在同一只读事务中固定读取 `current_database()`、`current_schema()` 和 schema `CREATE` 权限，并将目标表、索引和外键依赖的 catalog 查询统一限定到该 schema；输出清单中的表和外键引用均显式限定 schema，索引名称遵循 PostgreSQL 语法不带 schema 前缀、由所属表确定 schema；缺少 schema、落在 PostgreSQL 系统/临时 schema 或当前角色没有 `CREATE` 权限时均加入阻断项。接口会将数据库名、目标 schema 和权限结果返回给管理界面。返回的执行清单在先验证不可变快照中的规范 SQL 摘要后，再将表、索引所属表和外键两端表转换为显式 schema 限定名称，避免未来执行器依赖 `search_path`；遵循 PostgreSQL 语法，索引名称本身不加 schema 前缀（索引继承所属表的 schema）。该接口只返回执行清单和阻断原因，`executionAvailable` 始终为 `false`。同时返回独立的 `installManifestSha256`：采用带长度前缀的确定性编码，将 manifest 格式版本、数据库名、目标 schema、原始发布 SQL SHA-256、语句数量及每条 schema-qualified DDL 的完整内容纳入 SHA-256。它与 `sqlSha256` 的语义不同：前者绑定实际安装环境和语句清单，后者只验证不可变发布快照的规范 SQL。管理界面展示安装清单指纹。新增 `POST /api/v1/developer/models/migration-tasks/{taskId}/install-manifest`，服务端在同一事务中锁定任务、迁移记录、审批记录和模型，重新核验计划摘要、审批仍有效且未过期、审批人与计划创建者分离、任务创建者与计划创建者/审批人三方分离、模型版本及发布契约，再生成预检清单并复核 schema 权限和所有依赖阻断项；仅当唯一阻断项是平台尚未开放真实 DDL 执行时，才允许将数据库名、目标 schema、完整语句快照及 `installManifestSha256` 一次性绑定到任务。绑定快照采用 JSONB 格式版本 1，数据库触发器只允许在执行关闭的 PREPARED 阶段首次写入，之后摘要、环境和语句快照不可修改或清除；重复请求仅在重新计算得到完全相同的环境化摘要时幂等返回。该接口不执行 DDL、不打开执行开关，也不构成执行授权。 首次成功绑定会在同一事务追加 `TASK_INSTALL_MANIFEST_BOUND` 事件；V93 将此事件限定为任务仍处于 PREPARED 且清单已持久化，未绑定清单前不能伪造该事件。 V94 进一步收紧首次绑定触发器：只允许更新五个安装清单字段及 `updated_at`，通过 `to_jsonb(NEW/OLD)` 差异比较拒绝同一 UPDATE 顺带修改任务状态、计划摘要、创建者或发布契约；首次绑定还必须提供非空目标 schema、非空字符串语句和格式版本 1 的有效 JSONB 清单。PostgreSQL 16 CI 覆盖原子性、空 schema、空语句拒绝。幂等重试不重复追加事件。 `GET /api/v1/developer/models/migration-tasks/{taskId}/inspection` 同步返回已绑定的清单摘要、数据库、schema、绑定时间和语句数量，并使用同一规范编码重新计算安装清单 SHA-256；若快照、数据库、schema 或发布摘要不一致，会加入任务阻断项，不会仅因数据库触发器保护就盲目信任存储值。页面重新加载后可通过任务检查恢复展示。 外键目标模型还必须仍处于有效草稿生命周期，当前草稿版本与最新发布版本保持一致，`published_version` 指向被核验的最新发布；归档、发布版本漂移或模型身份变化都会阻断依赖。 清单还会复核模型仍处于 DRAFT、当前草稿版本仍是该发布快照发布后产生的版本、`published_version` 仍指向所请求发布；任何后续草稿编辑、新发布或归档都会作为阻断项，避免把历史发布误当作当前首次安装目标。同时要求快照内 `modelCode`、`tableName` 与发布记录表名及确定性物理表名三者一致。

因此，启用执行必须同时变更数据库状态机、服务端执行器、API、审计事件和 PostgreSQL 集成测试；只删除某个 Java 检查或打开布尔开关是不安全且不完整的。

## 持久化预检证据（V95）

- `GET /api/v1/developer/models/migration-records/{recordId}/preflight` 仍是只读即时检查，不会写入证据。
- `POST /api/v1/developer/models/migration-records/{recordId}/preflight` 会在锁定模型行后重新计算预检，并写入独立的 `duno_data_model_migration_preflight` 证据记录。
- 每条证据绑定迁移记录 ID、模型 ID 和确切 `plan_sha256`；快照包含计划摘要、完整性、审批有效性、草稿版本有效性、阻断项和 `executionEnabled=false`。
- 快照按 PostgreSQL JSONB 规范文本计算独立 SHA-256。数据库复合外键确保预检记录引用的计划摘要与迁移记录完全一致。
- 证据有效期固定为 15 分钟；数据库约束拒绝超出有效期的记录。更新、删除和 TRUNCATE 均由数据库触发器拒绝。
- `GET /api/v1/developer/models/migration-records/{recordId}/preflight-evidence` 提供按 ID 游标分页的不可变历史；每条历史记录在读取时重新校验快照摘要，标记是否最新、是否处于时间有效窗口，并保留当时阻断项。页面可查看历史摘要、结果和时间，不会把历史通过记录误当作当前可用证据。
- 新建迁移任务前，服务端要求最新一条预检证据通过、未过期、计划摘要匹配且快照摘要和安全标志均验证通过。已有任务的幂等查询仍返回原任务，不会重复创建。
- 页面现在通过 POST 生成并保存预检证据，显示证据摘要和失效时间；过期证据不能再用于创建新任务。
- 这只是任务准备前的短期证据，不会开放 DDL，也不替代任务创建时对审批、版本和职责分离的再次校验。 V96 已增加 PostgreSQL `BEFORE INSERT` 触发器：直接 SQL 创建迁移任务也必须引用最新、未过期、计划摘要匹配且快照 SHA-256 正确的通过证据；触发器同时验证完整性、审批、草稿版本、预检通过和 `executionEnabled=false` 标志。触发器锁定模型行，服务端预检记录与任务准备采用相同的模型优先锁顺序，减少并发刷新证据与建任务的竞态。PostgreSQL CI 覆盖缺失证据、过期证据和错误快照摘要的拒绝路径。 并发回归使用两个独立数据库会话：一方持有模型锁并追加失败预检，另一方并发尝试创建任务；任务创建必须等待预检事务提交，再基于最新失败证据拒绝，防止竞态下复用旧的通过记录。该测试曾暴露 V87 触发器在联表 `FOR UPDATE` 时可能先锁迁移记录、再等待模型，导致预检插入的外键锁与任务创建形成死锁；V97 已将数据库触发器和服务端幂等查询统一调整为模型优先锁定，然后才锁迁移记录与审批。

## 执行尝试审计（V98，仍保持 fail closed）

- 新增不可变表 `duno_data_model_migration_execution_attempt`，记录操作者、任务、幂等键、请求操作、固定阻断结果、固定原因和记录时间。
- `POST /api/v1/developer/models/migration-tasks/{taskId}/execution-attempts` 只会登记一次“请求执行但被平台关闭开关阻断”的审计记录；它不启动执行器、不读取或执行 DDL、不改变任务状态，也不打开 `execution_enabled`。
- 同一任务与幂等键重复请求返回原记录；幂等键被其他操作者占用时拒绝复用。读取接口 `GET /api/v1/developer/models/migration-tasks/{taskId}/execution-attempts` 支持 ID 游标分页，并继续执行模型数据范围校验。
- 数据库约束只允许 `requested_operation=EXECUTE` 与 `outcome=BLOCKED_EXECUTION_DISABLED`；触发器再次确认任务执行开关关闭。UPDATE、DELETE、TRUNCATE 均被拒绝，避免事后改写或清除被阻断的执行尝试。
- PostgreSQL CI 覆盖幂等重复、拒绝记录 EXECUTED、拒绝 UPDATE/DELETE/TRUNCATE。此记录表是执行安全审计基础，不是执行授权或执行状态机；真正的 RUNNING/SUCCEEDED/FAILED 状态转换仍未开放。

## 第一阶段：受限首次物理建表

首个可执行版本只允许把一个已批准的不可变发布契约安装为物理结构，不开放任意 SQL，也不处理已有业务表的破坏性迁移。

允许的操作：

1. 从经 digest 验证的发布快照读取服务端生成的 CREATE TABLE SQL。
2. 创建快照中声明的普通/唯一索引。
3. 创建快照中声明的外键；执行前验证目标表存在、目标字段具备受支持且已就绪的单列唯一性，并检查关系依赖顺序。
4. 只在目标表不存在、目标 schema 明确、对象名称无冲突时执行。
5. 执行后重新读取 PostgreSQL catalog，要求列、索引和外键漂移检查均达到覆盖范围内的 IN_SYNC。

明确禁止：

- 接收或执行客户端传入的 SQL、标识符片段或任意 DDL。
- 覆盖、删除或“修复”已存在的表、索引、约束。
- 执行 DROP、TRUNCATE、字段删除、字段类型变更、必填约束收紧或其他破坏性 ALTER。
- 将缺少目标表、命名冲突、快照摘要不匹配、版本变化、审批失效、未验证数据关系等情况降级为警告后继续执行。
- 把执行成功等同于 CRUD 已可用或生产环境已验收。

## 执行前必须重新验证

执行事务中必须锁定任务、迁移记录、审批记录和模型记录，并再次核验：

- 当前用户拥有模型管理权限；计划创建者、审批者、迁移任务创建者必须是三个不同用户。V87 已在任务 INSERT 触发器中强制任务创建者同时区别于计划创建者和审批者；V26 已在审批 INSERT 触发器中强制审批者区别于计划创建者。执行者仍须在真实执行阶段重新进行授权和 SoD 复核。
- 任务处于允许执行的唯一状态，且幂等键和任务摘要与原始不可变迁移记录完全一致。
- 迁移计划快照摘要有效；审批为 APPROVED、摘要相同且未过期。
- 模型仍为 DRAFT；草稿版本、fromRelease 和当前已发布版本与计划一致。
- 任务绑定的发布版本、表名和 SQL SHA-256 必须与不可变发布记录完全一致；发布快照的 tableName、sql_sha256 与 snapshot.sql 一致；快照内容完整且结构版本受支持。
- 物理表不存在；目标 schema 确定且没有同名对象或不受支持的残留对象。
- 所有索引字段和关系字段均来自已校验元数据；所有外键目标已安装且符合唯一目标要求。
- 数据库连接目标处于受支持的 DDL 执行环境；不允许仅凭请求参数选择 schema 或数据库。

## 状态机和事务要求

执行器必须通过新的 Flyway migration 同步更新任务表 CHECK constraint、状态转换触发器和事件校验触发器。建议状态：

`PREPARED -> RUNNING -> SUCCEEDED | FAILED`

`CANCELLED` 仅允许从 `PREPARED` 转入。终态不可再次执行或重写。

- 通过行锁和唯一幂等键保证同一任务只有一个执行者。
- PostgreSQL 支持事务性 DDL 的首发操作必须在一个数据库事务中完成；DDL 或最终 catalog 验证失败时，DDL、状态更新和成功事件一起回滚。
- 失败诊断不得把敏感 SQL、凭据或未脱敏数据写入审计事件。
- 同一事务中写入执行开始/结果事件和安全审计记录；若采用独立事务记录失败，则必须明确其一致性和恢复语义。
- 重复调用：SUCCEEDED 返回原结果；RUNNING 返回冲突/处理中；FAILED 不自动重试，必须经明确的重新预检/新任务流程。
- 不能宣称任意未来 DDL 都可事务回滚；仅对经过验证的首发 PostgreSQL 操作范围作此保证。

## 必须具备的自动化验收

PostgreSQL 16 集成测试至少覆盖：

1. 首次执行创建真实表、普通/唯一索引及外键，catalog 检查达到 IN_SYNC。
2. 快照 SQL digest 被篡改时拒绝执行。
3. 迁移计划摘要或任务摘要不匹配时拒绝执行。
4. 无审批、拒绝审批、审批过期、创建者自批、审批者/操作者违反 SoD 时拒绝执行。
5. 草稿版本或发布版本变化后拒绝执行。
6. 目标表或同名对象已存在时 fail closed，不覆盖任何对象。
7. 两个并发请求只能有一个成功；重复成功请求幂等返回。
8. 在创建索引或外键时注入失败，验证事务回滚且没有残留表/索引/约束。
9. 执行事件不可修改/删除，非法状态迁移由 PostgreSQL 拒绝。
10. 任务的发布契约绑定必须在 PostgreSQL 层不可变，且任务引用的 release/version/hash/table 必须精确匹配；服务端重复准备和任务检查必须重新验证该绑定。
11. DDL 预检必须固定目标数据库/schema，排除系统和临时 schema，并确认执行数据库角色具备 schema CREATE 权限；所有对象冲突和依赖检查必须使用同一目标 schema。生成的 CREATE TABLE、CREATE INDEX 所属表、ALTER TABLE 和 REFERENCES 必须显式指向该 schema，并由 PostgreSQL 16 集成测试验证实际语法和 catalog 归属。
12. 执行后对比物理列、索引、外键，验证所有覆盖维度 IN_SYNC。

## 后续阶段

- 第二阶段：非破坏性扩展（可空列、普通索引新增）并补充锁等待、超时、容量和维护窗口策略。
- 第三阶段：必填字段回填、唯一性数据预检、外键数据验证、约束验证状态和长事务风险管理。
- 第四阶段：破坏性变更的双人审批、备份/恢复点验证、分批迁移、补偿或人工恢复流程。
- 另行交付通用 CRUD、关联查询和页面生成；物理表创建本身不意味着这些能力自动存在。

## 完成判定

只有当数据库约束、服务端执行器、权限/SoD、幂等与并发、审计事件、失败回滚、PostgreSQL 集成测试和操作文档全部交付，才能将“首发受控 DDL 执行”标记为代码完成。CI 全绿仅表示自动化验证通过；真实环境数据库发布和生产验收仍需单独完成。
