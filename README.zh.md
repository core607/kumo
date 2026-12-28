# Kumo Agent Runtime

[English](README.md)

Kumo（くも）的目标是让业务系统指定需求、节点和本次指令，提交任务后查询结果。起草用的进程退出后，人隔天回来仍能接着改稿。下一位 Agent 拿到的是人批准的那一版。

## 选择演示版本

- **当前分支（Go + React）**：在本机演示固定的订单导出案例。
- **[Java 21 + Vue 版](https://github.com/core607/kumo-runtime/tree/java)**：在同一案例之外提供[管理后台](https://github.com/core607/kumo-runtime/blob/java/docs/console.md)，支持账号登录、Agent 配置、业务接入、会话、任务和审计。

## 当前进度

[本地交接演示](docs/demo.md)用四个短时进程处理订单导出案例。回复由离线模板生成，无需凭据、模型服务或集群。完整范围见[产品说明](docs/product.md)。

演示分四次运行完成起草、追问、修订和技术设计。

## 打开演示

从新仓库检出当前分支：

```sh
git clone --branch main https://github.com/core607/kumo-runtime.git
cd kumo-runtime
```

Go 模块路径为 `github.com/core607/kumo-runtime`。已有调用方需更新导入路径，可执行文件仍叫 `kumo`。

准备 Go 1.27、Node.js 24.19 或更高版本和 npm。先用 Vite 构建 React 19 页面，再编译 Go 服务。程序会嵌入 `web/dist` 里的资源，运行时无需安装 Node.js。

```sh
npm --prefix web ci
npm --prefix web run build
go run ./cmd/kumo
```

打开[需求评审页](http://127.0.0.1:8787)。依次起草、追问、退回、修订、批准，再发起技术设计。展开“查看实际输入”，可将交接内容与 v2 对照。刷新可续看，重新启动时用 `--data` 指定新目录即可从头体验。

## 验证仓库

在上述构建工具之外还需要 Git 和 Python 3.10 或更高版本。Windows 下将构建和验收命令中的 `bin/kumo` 都换成 `bin/kumo.exe`。

```sh
python scripts/check_repo.py
python scripts/test_pr_size.py
npm --prefix web ci
npm --prefix web test
npm --prefix web run build
go test ./...
go build -o bin/kumo ./cmd/kumo
python scripts/verify_handoff.py bin/kumo
```

第一项检查协作规范、本地链接和项目技能入口。第二项用临时 Git 仓库验证 PR 规模规则。最后一项比对服务返回的文件与 Vite 产物，再在临时目录中重启服务，核对稿件版本和交接结果。

[产品范围](docs/product.md) · [架构](docs/architecture.md) · [决策记录](notes/README.md) · [协作流程](AGENTS.md)

## 许可证

Kumo 的代码和文档采用 [MIT 许可证](LICENSE)。第三方组件保留各自的许可条款。
