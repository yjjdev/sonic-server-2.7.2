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

## Android 16 和 17

Android 16（API 36）及以上设备使用 scrcpy 5.1 投屏。稳定性测试使用修正了 Android 旋转接口调用的 Fastbot `monkeyq.jar`。

在仓库根目录构建兼容文件。Agent 需要 JDK 17 和 Maven。Fastbot 需要 JDK 17，以及 `ANDROID_HOME` 指向的 Android SDK Platform 34 和 Build-Tools 34.0.0。

```bash
release_dir=$(mktemp -d)
bash scripts/agent/build-android16.sh macosx-arm64 "$release_dir/agent"
bash scripts/fastbot/build-android16.sh "$release_dir/fastbot"
```

在运行 Agent 的 Mac 上，将 `sonic-agent-macosx-arm64.jar` 和 `plugins/scrcpy-server-v5.1` 放进现有 Agent 目录的对应位置。保留现有配置和插件，并备份将要替换的 Agent JAR。如果 Agent 有自己的源码改动，请把 [Agent 补丁](../agent/android16.patch) 应用到该源码后构建。

将新版 `monkeyq.jar` 复制到运行 Agent 的 Mac，替换 `fastbotDir` 里的同名文件。默认路径是 `/Users/luozi/Sonic/Fastbot_Android/monkeyq.jar`。继续使用该目录中的 `framework.jar`、`fastbot-thirdpart.jar` 和原生库。

在 Sonic 中选中目标设备，执行一次已有的 Fastbot 初始化用例。如果还没有这个用例，在 Android 用例里添加「自定义脚本」步骤，语言选择 Groovy，粘贴 [fastbot-init.groovy](../fastbot-init.groovy) 的全部内容，然后执行。脚本从 Agent 的 Mac 读取 JAR，推送到手机的 `/sdcard/monkeyq.jar` 并校验文件。日志出现「Fastbot 初始化完成」后，即可运行 [五分钟冒烟脚本](../fastbot-smoke-5min.groovy) 或 [稳定性脚本](../fastbot-run.groovy)。

```bash
bash scripts/macos/sonic.sh deploy --local-web
launchctl kickstart -k "gui/$(id -u)/com.soniccloud.sonic-local"
```

在 Android 16 和 17 设备上分别确认投屏首帧、旋转后画面和触控，再运行五分钟冒烟脚本，检查任务正常结束并输出事件数和 Activity 覆盖率。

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
