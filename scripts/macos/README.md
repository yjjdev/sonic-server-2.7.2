# 在 macOS 上启动 Sonic

在运行 Sonic Agent 的 Mac 上，首次安装前，在原来运行 Agent 的终端按 `Ctrl+C` 退出该 Java 进程。然后使用部署账户，从 `sonic-server-2.7.2` 仓库根目录运行安装命令。

```bash
bash scripts/macos/sonic.sh install
```

Mac 重启后，Docker Desktop 使用已开启的自启设置，Sonic 后台任务随部署账户的会话运行。后台任务等 Docker 引擎就绪后启动容器，然后启动 Agent。页面登录和 Agent 在线状态可以在启动后分别检查。

脚本默认使用 `~/Sonic/agent/sonic-agent-v2.7.2-macosx_arm64` 和 `/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home/bin/java`。路径有差异时，安装前设置 `SONIC_AGENT_DIR` 和 `SONIC_JAVA_BIN`。Android SDK 默认使用 `~/Library/Android/sdk`，自定义 SDK 时可在安装前设置 `ANDROID_HOME`。

## 发布 Web 和 Java 服务

只改 Web 源码时，把改动提交并合并到服务器跟踪的分支，再在 Mac 上拉取。运行以下命令会构建 `dist/` 并挂载到 Web 容器。服务器提供 Node.js 和 npm 时使用本机工具，否则用 Docker 中的 Node.js 16 构建。

```bash
bash scripts/macos/sonic.sh deploy --local-web
```

前后端一起发布时，在 Mac 上用以下命令从 GitHub 的 `main` 拉取代码，并构建 Compose 使用的 Java 服务镜像。只改 Web 时，可以保留拉取代码、`deploy --local-web` 和检查容器的步骤。

```bash
bash -e <<'BASH'
cd "$HOME/Sonic/server/sonic-server-2.7.2"
git switch main
git -c core.sshCommand="ssh -o IdentitiesOnly=yes -i $HOME/.ssh/github_mac_ed25519" \
    pull --ff-only github main
git log -1 --oneline

docker run --rm \
    -v "$PWD:/workspace" \
    -v sonic-maven-cache:/root/.m2 \
    -w /workspace \
    maven:3-eclipse-temurin-17 \
    mvn -Dcurrent.version=2.7.2 -Dmaven.test.skip=true clean package

for service in controller gateway folder eureka; do
    docker buildx build --load --platform linux/amd64 \
        -f "sonic-server-${service}/src/main/docker/Dockerfile" \
        -t "sonicorg/sonic-server-${service}:v2.7.2" .
done

bash scripts/macos/sonic.sh deploy --local-web
docker compose -f docker-compose.yml -f docker-compose.local.yml ps
BASH
```

`deploy` 在后台任务未加载时会用现有 JAR 启动 Agent。后台任务已加载时，发布 Web 和 Java 服务无需重启 Agent。若网关容器重建而 Web 容器继续运行，部署脚本会重载 Nginx，使它重新解析网关地址。仅更新前端静态文件时，Nginx 会直接读取新的构建产物。

## 更新或重启 Agent

Agent 补丁、应用信息采集器或配套 scrcpy 插件有改动时，先在服务器仓库拉取最新代码，再在仓库根目录运行：

```bash
bash scripts/macos/sonic.sh update-agent
```

这条命令在 Apple 芯片 Mac 上构建当前仓库的 Agent 补丁，备份现有 JAR 和同名插件后安装新版，并请求重启。构建需要 Mac 上已有的 JDK 17 和包含 Platform 34 和 Build-Tools 34.0.0 的 Android SDK。SDK 默认使用 `~/Library/Android/sdk`，也可以设置 `ANDROID_HOME`。

找不到本机 Maven 时，Agent 构建会复用前后端部署用的 Maven Docker 镜像和 `sonic-maven-cache` 卷。即使 Mac 已经有 Maven，也可以用 `SONIC_MAVEN_DOCKER=1 bash scripts/macos/sonic.sh update-agent` 指定 Docker。前后端和 Agent 一起发布时，在上面的前后端部署命令中，紧接在 `deploy --local-web` 后执行这条更新 Agent 的命令。

Agent 构建会应用本仓库的补丁到指定版本的 [Sonic Agent 上游源码](https://codeload.github.com/SonicCloudOrg/sonic-agent/tar.gz/acae68d4abe2a5cf22db732368912446f2172a9e)。把同一份归档以 `sonic-agent-upstream-acae68d4.tar.gz` 放在 Agent 运行目录的上一级，`update-agent` 会校验并直接使用它。归档存放在其他地方时，可以用 `SONIC_AGENT_SOURCE_ARCHIVE` 指定路径。

`update-agent` 也会优先复用 Agent 运行目录中通过校验的同版本 scrcpy 插件。可以用 `SONIC_SCRCPY_SERVER` 指定另一份本地插件，构建会在使用前校验文件。

如果 Agent 通过独立 Git 仓库管理发布包，也可以用 `deploy-all --local-web` 快进该仓库，并在有更新时重启 Agent。

只需要应用 Agent 配置改动或重启现有 JAR 时，在 Mac 的部署账户下运行：

```bash
launchctl kickstart -k "gui/$(id -u)/com.soniccloud.sonic-local"
ps -axo pid,lstart,command | grep '[s]onic-agent-macosx-arm64[.]jar'
```

重启会中断当前远控和测试会话。若 Java 进程还未出现，等待几秒后再查进程启动时间，或检查 `~/Library/Logs/Sonic/sonic.log`。

## Android 5.1 到 17

Fastbot 脚本的目标范围为 Android 5.1 到 17。Android 16（API 36）及以上设备使用 scrcpy 5.1 投屏。设备接入时开启 USB 调试并授权，等 Sonic 显示在线后可以验证远控。稳定性测试需要为每台新设备执行初始化。

需要更新 Fastbot 时，在仓库根目录用 JDK 17 和同一套 Android SDK 构建：

```bash
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
release_dir=$(mktemp -d)
bash scripts/fastbot/build-android16.sh "$release_dir"
```

备份 Mac 上的 `fastbotDir` 中旧的 `monkeyq.jar`，再复制新版进去。默认路径是 `/Users/luozi/Sonic/Fastbot_Android/monkeyq.jar`。继续使用该目录中的 `framework.jar`、`fastbot-thirdpart.jar` 和对应设备 ABI 的原生库。更新 JAR 后，对使用新版的设备重新执行初始化。

在 Sonic 中选中目标设备，用最新的 [fastbot-init.groovy](../fastbot-init.groovy) 更新并执行初始化用例的 Groovy 自定义步骤。脚本从 Agent 的 Mac 推送文件并校验。日志出现「Fastbot 初始化完成」后，确认测试 APK 已安装，且项目参数 `AndroidTestApk` 和包名一致，再直接运行 [稳定性脚本](../fastbot-run.groovy)。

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
