# Repository Guidelines

## Project Structure & Module Organization
This repository is a multi-module Maven project for a real-estate middle-platform system. The root `pom.xml` manages shared versions and service modules. Shared DTOs, RPC contracts, and base models live in `common/src/main/java`. Each microservice follows the same layout: `src/main/java` for code and `src/main/resources` for configuration. Current modules include `gateway`, `agent-service`, `auth-service`, `listing-master-service`, `customer-service`, `platform-operations-service`, `interview-service`, and supporting services such as `marketing-content-service`. Versioned SQL migrations and checks live under `sql/migrations/` and `docker/mysql/`; initialization must use `docker/mysql/init-manifest.tsv` and its managed runner.

## Build, Test, and Development Commands
- `mvn -gs .mvn-settings.xml -s .mvn-settings.xml compile`
  Compiles every module with the repository-local Maven settings.
- `mvn -gs .mvn-settings.xml -s .mvn-settings.xml test`
  Runs unit and integration tests once they are added.
- `mvn -pl auth-service -am -DskipTests install`
  Builds and installs the selected service's upstream modules.
- `mvn -pl auth-service "-Dspring-boot.run.profiles=local" spring-boot:run`
  Starts the dependency-free local authentication smoke profile. Run `spring-boot:run` only on the child module; do not combine it with `-am`.
- `mvn -pl auth-service "-Dspring-boot.run.profiles=distributed" spring-boot:run`
  Starts the Nacos-backed distributed profile after importing the matching data ID and setting the required environment variables.
- `mvn -q -DskipTests package`
  Produces executable Spring Boot jars for deployable modules.

## Coding Style & Naming Conventions
- 新增或修改的代码注释使用简体中文。授权、状态流转、版本校验、幂等和回滚等关键节点，简短写明判定依据或拒绝条件，不复述代码。
Use Java 17, 4-space indentation, and UTF-8 files. Keep package names lowercase (`com.bkanent.agent...`), class names PascalCase, methods/fields camelCase, and constants UPPER_SNAKE_CASE. Controllers should end with `Controller`, Dubbo providers with `RpcServiceImpl`, MyBatis Plus entities with `Entity`, mappers with `Mapper`, and domain services with `Service` / `ServiceImpl`. Prefer concise methods and explicit DTO mapping over leaking entities across service boundaries.

For Spring MVC endpoints, always specify names on `@RequestParam` and `@PathVariable` (for example, `@RequestParam(name = "page")` and `@PathVariable(name = "id")`). Do not rely on Java compiler parameter metadata for HTTP binding; keep the `parameters=true` compiler option as compatibility support for other reflection-based frameworks.

## Testing Guidelines
New business logic should add tests under `src/test/java` in the owning module. Prefer focused unit tests for pure logic and Spring Boot tests for controller/service wiring. Name test classes `*Test` and mirror production package structure. At minimum, cover RPC providers, authentication, RAG/Milvus integration adapters, and MyBatis query behavior.

## Test and Temporary File Hygiene
- Permanent, reusable tests belong in the owning module's `src/test/java` or `src/test/resources`; keep and commit them as project source.
- One-off test harnesses, generated fixtures, and temporary inspection scripts belong under `.work/YYYY-MM-DD/<session-id>/`, never in the repository root or production source directories. `.work/` is local-only and must remain ignored by Git.
- Put test/build outputs in the tool's existing output directory (for Maven, `target/`). Put session logs in `runtime-logs/sessions/YYYY-MM-DD/<session-id>/` as described in `docs/runtime-logging.md`.
- After a test or investigation finishes, remove its disposable scripts, fixtures, and outputs. Keep an artifact only when it is a reproducible project test, required input, or useful diagnostic record; move retained diagnostics into the dated `runtime-logs/diagnostics/` archive.
- Before removing any pre-existing or shared file, inspect its purpose and references. Do not delete maintained tests, OpenSpec artifacts, user data, or another active session's files as cleanup.
- Apply these rules to every assistant, agent, and developer session working in this repository.

## Commit & Pull Request Guidelines
The repository has no commit history yet, so adopt short imperative commit messages such as `feat: add listing rag indexing` or `fix: handle empty Milvus search response`. Keep one logical change per commit. Pull requests should include scope, affected modules, config or schema changes, verification commands, and sample requests/responses for API changes.

## 项目提交与推送规则
每次修改完成并验证通过后，必须立即创建 commit 并 push 到当前对应的远程分支。commit message 必须使用中文，内容应简洁准确地概括本次修改。

## 项目认知清单（AI 必读）
本仓库维护两份动态清单，所有 AI 助手与开发者在改动相关模块前必须先查阅：
- `docs/logic-rationale.md`（逻辑释义清单，编号 LR-N）：记录「结论不显而易见、容易被误改」的设计根因——如凭据签发时机（LR-1）、状态机权限表（LR-5）、脱敏域自洽（LR-6）、MCP 只读边界（LR-8）。修改 interview-service、common-skill、agent-service 编排相关代码前，先查对应条目避免破坏既定逻辑；做出新的非显然设计决策后，必须在同一提交内追加条目（结论 → 根因 → 代码位置 → 关联）。
- `docs/known-issues.md`（Bug 与已知问题清单，编号 KI-N）：记录已修/待修缺陷与设计限制。修复任何 bug 前先在此查重，避免重复排查；修复后在条目上更新状态与修复 commit；发现新问题（含排查中确认的隐性缺陷）必须当日追加。修改运行面话轮或状态机时，KI-2 的防回归单测规则（新增 transition 调用点必须同步加单测）同样适用。
两份清单与代码同仓同提交维护，是项目设计决策与已知问题的唯一权威来源；条目编号稳定不复用，代码注释与 commit message 中引用时写 `LR-N` / `KI-N`。

## Security & Configuration Tips
### 个人开发阶段的服务与数据复用（全仓适用）
- 开发、联调、预检与回归默认使用已有非生产数据库和服务。优先核实现有实例、卷、端口和数据范围。本机 RAG 优先复用 r01。不要为了模拟生产或切换任务、分支、模型而另建整套 Docker 数据库、网络或卷。
- 数据标准更新时，先核对实际版本和来源，使用受管清单及执行器就地升级旧数据，保留业务主键、历史修订、删除和重试语义。迁移前留可核验的恢复依据，迁移后逐项回读，重复执行应无副作用。无法无损转换或来源冲突时保留原数据，列出具体缺口。不得清库重灌、猜测业务字段或把旧向量改标为新模型。
- 用数据范围、访问权限、时间窗口和回退点满足隔离与可比性。只有已有资源确有不可消除的冲突时，先说明影响和最小替代方案。复用资源不降低验收门槛，不授予生产操作、模型外发、故障注入或覆盖冻结基线的权限。

Do not hardcode secrets. Supply MySQL, Nacos, DeepSeek, DashScope, token, and Milvus values through environment variables or a secret manager. Apply database changes only through the checksummed initialization manifest; existing plaintext auth rows require a BCrypt migration.
