# smart-http-common 本地补丁（R-07 / B1-1）

`org.noear:smart-http-common` 上游 `2.5.22` 是 Maven Central 当前最新版（无官方修复）。
本目录保存 ALogin 的最小本地补丁，使用自定义版本 **`2.5.22-alogin.1`**，由根 `pom.xml`
的 `dependencyManagement` 与 `app/pom.xml` 显式锁定；本地仓库缺少该 artifact 时构建失败，
**不会静默回退到未打补丁的 2.5.22**。

## 1. 根因（已用字节码复核）

- 上游 artifact：`org.noear:smart-http-common:2.5.22`
  sha256 `A6DED946EF02C2EE99C155DD7FA80252490717CA6DFDE99AA9BB5D510A2DEFF1`（本地仓库 `.mvnrepo`）。
- `org/smartboot/http/common/io/PostInputStream.class`（major 52）反编译（`javap -p -c -l`）：
  `read(byte[], int, int)` 中 `remaining > 0` 且读缓冲为空时调用 `session.read()` 并**丢弃返回值**；
  随后 `readLength = min(len, byteBuffer.remaining())` 为 0，`remaining` 不变，仍
  `return readLength + read(data, off + readLength, len - readLength)` → **以相同参数递归调用自身**
  （字节码 219–242 行对应 `read` 方法第 74–81 行）。
- `AioSession.read()`（`TcpAioSession.read(long, TimeUnit)`，`aio-core-2.0.0`）是阻塞读
  `AsynchronousSocketChannel.read(...).get()`：对端在发满 `Content-Length` 前半关/断开时返回 `-1`
  （或 0），读缓冲仍为空 → 无进展递归 → `StackOverflowError`。Solon 的 `AppFitter` 捕获 `Throwable`
  后把它渲染成 HTTP 200 + `{"code":500001}`，并在日志打印巨型堆栈（R-07）。
- 2.5.10 的 `-sources.jar` 中 `PostInputStream.java` 与 2.5.22 字节码逐指令一致，唯一差异是
  `AioSession` 包名从 `org.smartboot.socket.transport` 迁到 `io.github.smartboot.socket.transport`；
  本目录源码以 2.5.10 sources 为基线并更新 import。

## 2. 补丁内容（仅替换一个类）

`src/org/smartboot/http/common/io/PostInputStream.java` 相对上游只改阻塞读路径（两处都在 `read`）：

1. **无进展抛 `IOException`**：`session.read()` 返回值 `<= 0` 或读缓冲仍为空时抛
   `IOException("incomplete request body: N byte(s) missing")`，不再以相同参数递归。
   Solon 的 `SmHttpContext.body` 捕获读取异常并经 `MultipartUtil.status4xx` 转成
   `StatusException(400, "Bad Request:METHOD /path")`，由 `AppFitter` 渲染为受控 400；
2. **尾递归改有界循环**：阻塞模式用 `while (remaining > 0 && total < len)` 循环累计，
   消除随分片数增长的调用栈；非阻塞（`readListener != null`）路径保持原语义
   （单次读取当前缓冲、必要时 `clearFlags(FLAG_READY)`、不等待后续数据）。

未改动：`maxPayload` 上限判断（仍抛 `HttpException(PAYLOAD_TOO_LARGE)` → 413）、
`checkState`/`isFinished`/`len == 0` 分支、`setReadListener` 及匿名 listener 行为、
其余 143 个 jar 条目（上游/补丁均为 145 个条目；逐条目哈希比对只有 `PostInputStream.class` 与
`PostInputStream$1.class` 两个条目变化，见 `build.py` 审计输出）。

## 3. 文件

| 路径 | 说明 |
|---|---|
| `src/.../PostInputStream.java` | 补丁源码（含改动注释） |
| `pom/smart-http-common-2.5.22-alogin.1.pom` | 补丁 artifact 的 POM 模板（父 POM 仍是 `smart-http-parent:2.5.22`，`@VERSION@` 由脚本替换） |
| `build.py` | 重建 + 审计 + 安装到本地仓库 `.mvnrepo`；`--verify` 只比对不覆盖 |
| `prebuilt/smart-http-common-2.5.22-alogin.1.jar` | 已构建产物（入库，sha256 见 `prebuilt/SHA256SUMS`） |
| `prebuilt/smart-http-common-2.5.22-alogin.1.pom` | 渲染后的 POM |
| `prebuilt/SHA256SUMS` | 补丁 jar/pom 与上游 2.5.22 jar 的 sha256 |

当前产物：`prebuilt/smart-http-common-2.5.22-alogin.1.jar` 189,023 字节，
sha256 `38aa99fbcf76009b0d558b646df8914b319a7d8d358f3b89359ff59f00202633`；
`prebuilt/smart-http-common-2.5.22-alogin.1.pom` 1,373 字节，
sha256 `ac97ea56a9e8ad7d3a05725e562bf884fabda81bd186c776f268aecbb58a8696`
（以 `prebuilt/SHA256SUMS` 为准）。

## 4. 安装（干净 checkout / 新机器必做）

前置：JDK 25（`javac`，脚本先找 `JAVA_HOME`，其次 `C:\Program Files\Zulu\zulu-25\bin\javac.exe`，
再 `PATH` 上的 `javac`）、Python 3（仅标准库）、本地仓库里已有上游
`org.noear:smart-http-common:2.5.22`（`.mvnrepo` 或 `D:\C\Apleax` 镜像，脚本校验其 sha256）。
构建期临时目录用 `<repo>/.tmp/`（已 gitignore；本机沙箱下系统临时目录可能不可写）。

```powershell
# 仓库根目录执行：重建 -> 与 dist 比对（--verify 可选）-> 安装到 .mvnrepo（.mvn/maven.config 配置的本地仓库）
py libs\smart-http-common-patch\build.py
# 之后正常构建；缺失补丁 artifact 时 mvn -o 会直接报 Could not find artifact ...:2.5.22-alogin.1
mvn -o -DskipTests package
```

脚本行为：
1. `javac --release 8` 编译 `PostInputStream.java`（class 版本 52，与上游一致）；
2. 以**上游 2.5.22 jar 为底**逐条目复制，仅替换 `org/smartboot/http/common/io/PostInputStream*.class`，
   zip 元数据固定（时间戳 2026-12-15 00:00:00、权限 0644），同工具链下可复现；
   审计输出列出全部变化条目，出现补丁范围外的变化直接失败；
3. 写 `prebuilt/`（jar/pom/SHA256SUMS）并复制到
   `.mvnrepo/org/noear/smart-http-common/2.5.22-alogin.1/`。

`py libs\smart-http-common-patch\build.py --verify` 在同一工具链下重建并与入库 `prebuilt/` 比对
（本机实测 `VERIFY OK: rebuild matches committed prebuilt jar`）；不改 `prebuilt/`，仍会安装到本地仓库。

## 5. 验证运行时确实使用补丁版

```powershell
# 1) 最终 jar 解包：BOOT-INF/lib/smart-http-common-*.jar 应为 2.5.22-alogin.1
jar tf app\target\ALogin.jar | findstr smart-http-common
# 2) 该内嵌 jar 的 sha256 应等于 prebuilt/SHA256SUMS 里的 38aa99...
# 3) 反编译内嵌类应含 "incomplete request body" 字符串与 while 循环（无 read 递归调用）
javap -p -c -classpath <extracted smart-http-common-2.5.22-alogin.1.jar> org.smartboot.http.common.io.PostInputStream
```

行为验证见 `TestServer/testrun-20261214/results/r07-fix-*.json`（`repro-r07.py` 全端点截断攻击）
与 `r07-normal-*.json`（`r07-normal-probe.py` 正常/边界/超限对比）。

## 6. 升级与移除

- 上游发布修复版后：把根 `pom.xml` 的 `smart-http-common.version` 改为上游版本、删除
  `app/pom.xml` 的显式补丁依赖（或指向新版本），重新跑全量测试与 `repro-r07.py`，确认无 SOE；
  然后移除本目录与 `TestServer` 外无其他引用即可。
- 每次升级 `solon-server-smarthttp` / smart-http 系版本时，必须复核 `PostInputStream.read`
  是否仍存在无进展递归；若上游已修，按上一条移除本补丁，不要长期携带本地 fork。
- 许可：补丁源码来自上游 `smart-http-common` 2.5.10 sources（保留原版权头），与上游同许可。

## 7. 这不是什么

- 不是反代/WAF 缓解的替代：生产入口当前还被 SafeLine WAF 挡住（`results/waf-r07-probe-1215.json`：
  WAF 400/0 字节、未到应用），反代请求体缓冲仍是运维必备项；本补丁修复的是**直连/内部/WAF 变更后**
  的后端根因。
- `AppFitter` 的 `StackOverflowError` 兜底只是防御纵深（固定 400/400002 + 一行 WARN，不打印堆栈），
  不是根因修复；根因修复即本补丁。
