# 在 macOS 上启动 Sonic

在运行 Sonic Agent 的 Mac 上，用部署账户登录桌面。首次安装前，在原来运行 Agent 的终端按 `Ctrl+C` 退出该 Java 进程。然后从 `sonic-server-2.7.2` 仓库根目录运行安装命令。

```bash
bash scripts/macos/sonic.sh install
```

安装后的后台任务会启动 Docker Desktop，等 Sonic 登录接口返回成功后启动 Agent。Mac 重启并登录同一账户时，任务会自动运行。Docker Desktop 和这个用户级任务都在登录会话中启动。

脚本默认使用 `~/Sonic/agent/sonic-agent-v2.7.2-macosx_arm64` 和 `/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home/bin/java`。路径有差异时，安装前设置 `SONIC_AGENT_DIR` 和 `SONIC_JAVA_BIN`。Android SDK 默认使用 `~/Library/Android/sdk`，自定义 SDK 时可在安装前设置 `ANDROID_HOME`。

## 手动发布代码

```bash
git pull --ff-only && bash scripts/macos/sonic.sh deploy
```

这会按项目根目录的 Compose 和 `.env` 启动容器。需要发布仓库内修改过的 Web 源码时，在有 Node.js 的终端执行下列命令。脚本会构建 `dist/`，再把它挂载到 Web 容器。重启后后台任务会启动已部署的容器，并沿用该挂载。

```bash
git pull --ff-only && bash scripts/macos/sonic.sh deploy --local-web
```

Java 服务仍由 Compose 中指定的镜像启动。发布 Java 源码改动时，先构建相应服务的镜像并更新 Compose 的镜像标签。

## 查看状态和日志

```bash
bash scripts/macos/sonic.sh status
tail -f "$HOME/Library/Logs/Sonic/sonic.log"
```

需要临时停止后台任务时执行 `launchctl bootout "gui/$(id -u)/com.soniccloud.sonic-local"`。需要再次启动时执行安装命令。
