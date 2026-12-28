# Kumo Agent Runtime

[用独立客户端提交与查询任务](docs/access.md)，按接入应用授权，使用 JVM 或 Python 测试进程。配置[节点反查](docs/access.md#resolve-current-nodes)后，省略 `node` 将按配额并行执行全部当前节点。传入 `node` 只执行指定节点。

[English](README.md)

Kumo（くも）的目标是让业务系统指定需求、节点和本次指令，提交任务后查询结果。起草用的进程退出后，人隔天回来仍能接着改稿。下一位 Agent 拿到的是人批准的那一版。

## 当前进度

[本地交接演示](docs/demo.md)用四个短时进程处理订单导出案例。回复由离线模板生成，无需凭据、模型服务或集群。完整范围见[产品说明](docs/product.md)。

演示分四次运行完成起草、追问、修订和技术设计。

## Java 对照实现

本分支使用 Java 21 和 Vue 3，与 [Go + React 主线](https://github.com/core607/kumo-runtime/tree/main)共用六步操作流程和验收脚本。两个版本同时启动时请使用不同端口与独立数据目录。

## 打开演示

从新仓库检出当前分支：

```sh
git clone --branch java https://github.com/core607/kumo-runtime.git
cd kumo-runtime
```

准备好 JDK 21 或更高版本、Node.js 24.19 或更高版本和 npm。Maven 会按锁文件安装依赖，用 Vite 构建 Vue 页面，运行 Java 与前端组件测试，再打包成一个 JAR。运行时只需 Java。

运行 `./mvnw clean verify`（PowerShell 使用 `.\mvnw.cmd clean verify`）。执行 `java -jar target/kumo.jar --port 8788`，打开[需求评审页](http://127.0.0.1:8788)。依次起草、追问、退回、修订、批准，再发起技术设计。展开“查看实际输入”，可将交接内容与 v2 对照。刷新可续看。下次启动时加上 `--data .kumo-java-demo/second` 可另开新案例。

修订、批准和发起设计需要分别按键。切换案例后，旧页面须刷新并重新核对；追问失败仍可退回原稿，失败记录继续保留。脚本调用请先阅读 [Java 请求格式和浏览器回归说明](docs/demo.md)。

## 打开管理后台

在评审页点击“管理后台”，或打开[独立入口](http://127.0.0.1:8788/admin/)。账号为 `admin`。首次启动可用环境变量 `KUMO_ADMIN_PASSWORD` 设置初始密码；未设置时，请在本机读取 `.kumo-java-demo/admin-initial-password` 并在登录后修改密码。不要提交数据目录。

先在示例中起草一份需求，再到后台查看最近任务和会话。可继续配置 Agent、接入系统、节点绑定、执行环境、账号角色与审计。后台和示例共用一个 JAR，设置 `KUMO_ACCESS_FILE` 会切换到纯接口模式。详见[管理后台与同源嵌入](docs/console.md)。

## 验证仓库

在上述构建工具之外还需要 Git 和 Python 3.10 或更高版本。首次运行时 Maven Wrapper 会自动下载 Maven。

```sh
python scripts/check_repo.py
python scripts/test_pr_size.py
./mvnw clean verify
python scripts/verify_handoff.py java -jar target/kumo.jar
```

第一项检查协作规范、本地链接和项目技能入口。第二项用临时 Git 仓库验证 PR 规模规则。最后一项比对服务返回的文件与 Vite 产物，再在临时目录中重启服务，核对稿件版本和交接结果。

[产品范围](docs/product.md) · [架构](docs/architecture.md) · [决策记录](notes/README.md) · [协作流程](AGENTS.md)

## 许可证

Kumo 的代码和文档采用 [MIT 许可证](LICENSE)。第三方组件保留各自的许可条款。
