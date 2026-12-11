# 在 macOS 上启动 Sonic

在运行 Sonic Agent 的 Mac 上，首次安装前，在原来运行 Agent 的终端按 `Ctrl+C` 退出该 Java 进程。然后使用部署账户，从 `sonic-server-2.7.2` 仓库根目录运行安装命令。

```bash
bash scripts/macos/sonic.sh install
```

Mac 重启后，Docker Desktop 使用已开启的自启设置，Sonic 后台任务随部署账户的会话运行。后台任务等 Docker 引擎就绪后启动容器，然后启动 Agent。页面登录和 Agent 在线状态可以在启动后分别检查。

脚本默认使用 `~/Sonic/agent/sonic-agent-v2.7.2-macosx_arm64` 和 `/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home/bin/java`。路径有差异时，安装前设置 `SONIC_AGENT_DIR` 和 `SONIC_JAVA_BIN`。Android SDK 默认使用 `~/Library/Android/sdk`，自定义 SDK 时可在安装前设置 `ANDROID_HOME`。

## 手动发布代码

使用服务器仓库的现有 Compose 配置部署，并启动当前 Agent JAR。

```bash
git pull --ff-only && bash scripts/macos/sonic.sh deploy
```

如果 Agent 运行目录里的 Git 当前分支也设置了上游，使用 `deploy-all` 一起更新两个仓库。脚本先获取 Agent 更新，再启动前后端容器。Compose 启动命令完成后，脚本将 Agent 分支快进到上游版本，并在 Agent 有更新时重启它。Agent 直接运行目录里已有的 `sonic-agent-macosx-arm64.jar`，适用于 Git 管理发布包的方式。

```bash
git pull --ff-only && bash scripts/macos/sonic.sh deploy-all
```

需要发布修改过的 Web 源码时，为部署命令加上 `--local-web`。脚本会构建 `dist/` 并挂载到 Web 容器。服务器提供 Node.js 和 npm 时会使用本机工具，否则使用 Docker 中的 Node.js 16 构建。首次使用 Docker 构建会拉取 Node 镜像。重启后后台任务会启动已部署的容器，并沿用该挂载。

```bash
git pull --ff-only && bash scripts/macos/sonic.sh deploy-all --local-web
```

Java 服务仍由 Compose 中指定的镜像启动。发布 Java 源码改动时，先构建相应服务的镜像并更新 Compose 的镜像标签。

## Docker 内的 MySQL

部署会一起启动 `sonic-mysql`，初始化新数据库，并使用 `mysql-data` 数据卷保存数据。Controller 通过 Compose 内网连接 `sonic-mysql:3306`，使用 `sonic` 账号，数据库名和应用密码从 `.env` 中的 `MYSQL_DATABASE` 和 `MYSQL_PASSWORD` 读取。

第一次使用新库时，在 Sonic 页面重新注册账号，并在「Agent 中心」登记 Agent。把新 Key 写入 Agent 目录的 `config/application-sonic-agent.yml`，然后运行 `launchctl kickstart -k "gui/$(id -u)/com.soniccloud.sonic-local"` 重启 Agent。

部署后，通过 `bash scripts/macos/sonic.sh status` 查看 `sonic-mysql` 是否达到 `healthy`。确认 Sonic 使用新数据库、宿主机 MySQL 的其他使用方已迁移后，即可停止宿主机上的旧 MySQL。平时用 `docker compose down` 停止项目并保留数据卷。`docker compose down -v` 会删除项目的数据卷。

## 查看状态和日志

```bash
bash scripts/macos/sonic.sh status
tail -f "$HOME/Library/Logs/Sonic/sonic.log"
```

需要临时停止后台任务时执行 `launchctl bootout "gui/$(id -u)/com.soniccloud.sonic-local"`。需要再次启动时执行安装命令。
