# 在 macOS 上启动 Sonic

在运行 Sonic Agent 的 Mac 上，首次安装前，在原来运行 Agent 的终端按 `Ctrl+C` 退出该 Java 进程。然后使用部署账户，从 `sonic-server-2.7.2` 仓库根目录运行安装命令。

```bash
bash scripts/macos/sonic.sh install
```

Mac 重启后，Docker Desktop 使用已开启的自启设置，Sonic 后台任务随部署账户的会话运行。后台任务等 Docker 引擎就绪后启动容器，再等 Sonic 登录接口返回成功后启动 Agent。

脚本默认使用 `~/Sonic/agent/sonic-agent-v2.7.2-macosx_arm64` 和 `/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home/bin/java`。路径有差异时，安装前设置 `SONIC_AGENT_DIR` 和 `SONIC_JAVA_BIN`。Android SDK 默认使用 `~/Library/Android/sdk`，自定义 SDK 时可在安装前设置 `ANDROID_HOME`。

## 手动发布代码

使用服务器仓库的现有 Compose 配置部署，并启动当前 Agent JAR。

```bash
git pull --ff-only && bash scripts/macos/sonic.sh deploy
```

如果 Agent 运行目录里的 Git 当前分支也设置了上游，使用 `deploy-all` 一起更新两个仓库。脚本先获取 Agent 更新，再部署前后端。Sonic 接口就绪后，脚本将 Agent 分支快进到上游版本，并在 Agent 有更新时重启它。Agent 直接运行目录里已有的 `sonic-agent-macosx-arm64.jar`，适用于 Git 管理发布包的方式。

```bash
git pull --ff-only && bash scripts/macos/sonic.sh deploy-all
```

需要发布修改过的 Web 源码时，为部署命令加上 `--local-web`。脚本会构建 `dist/` 并挂载到 Web 容器。服务器提供 Node.js 和 npm 时会使用本机工具，否则使用 Docker 中的 Node.js 16 构建。首次使用 Docker 构建会拉取 Node 镜像。重启后后台任务会启动已部署的容器，并沿用该挂载。

```bash
git pull --ff-only && bash scripts/macos/sonic.sh deploy-all --local-web
```

Java 服务仍由 Compose 中指定的镜像启动。发布 Java 源码改动时，先构建相应服务的镜像并更新 Compose 的镜像标签。

## 查看状态和日志

```bash
bash scripts/macos/sonic.sh status
tail -f "$HOME/Library/Logs/Sonic/sonic.log"
```

需要临时停止后台任务时执行 `launchctl bootout "gui/$(id -u)/com.soniccloud.sonic-local"`。需要再次启动时执行安装命令。
