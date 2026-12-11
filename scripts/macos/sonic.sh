#!/bin/bash
set -euo pipefail

repo_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
agent_dir=${SONIC_AGENT_DIR:-"$HOME/Sonic/agent/sonic-agent-v2.7.2-macosx_arm64"}
java_bin=${SONIC_JAVA_BIN:-/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home/bin/java}
agent_jar=sonic-agent-macosx-arm64.jar
label=com.soniccloud.sonic-local
domain="gui/$(id -u)"
job="$domain/$label"
agents_dir="$HOME/Library/LaunchAgents"
plist="$agents_dir/$label.plist"
log_dir="$HOME/Library/Logs/Sonic"
export PATH="$HOME/.docker/bin:/opt/homebrew/bin:/usr/local/bin:/Applications/Docker.app/Contents/Resources/bin:$PATH"

fail() {
    printf '%s\n' "$*" >&2
    exit 1
}

check_agent() {
    [[ -x "$java_bin" ]] || fail "找不到可执行的 JDK 17（$java_bin）"
    [[ -f "$agent_dir/$agent_jar" ]] || fail "找不到 Sonic Agent（$agent_dir/$agent_jar）"
}

agent_process_running() {
    pgrep -f '[s]onic-agent-macosx-arm64[.]jar' >/dev/null
}

wait_for_docker() {
    command -v docker >/dev/null || fail '找不到 Docker CLI。'
    if docker info >/dev/null 2>&1; then
        return
    fi

    printf '%s\n' '等待 Docker 启动…'
    local deadline=$((SECONDS + 180))
    until docker info >/dev/null 2>&1; do
        ((SECONDS < deadline)) || fail 'Docker 在 180 秒内未就绪。'
        sleep 5
    done
}

compose() {
    if docker compose version >/dev/null 2>&1; then
        docker compose "$@"
    else
        docker-compose "$@"
    fi
}

build_web() (
    cd -- "$repo_dir/sonic-client-web"
    if command -v npm >/dev/null 2>&1 && command -v node >/dev/null 2>&1; then
        npm ci
        npm run build
        return
    fi

    printf '%s\n' '本机缺少 Node.js 或 npm，使用 Docker 构建前端…'
    mkdir -p dist
    docker run --rm --user "$(id -u):$(id -g)" --env HOME=/tmp \
        --mount "type=bind,source=$PWD,target=/source,readonly" \
        --mount "type=bind,source=$PWD/dist,target=/output" \
        node:16.20.2-bullseye-slim bash -euo pipefail -c '
            build_dir=$(mktemp -d)
            tar -C /source --exclude=./node_modules --exclude=./dist -cf - . |
                tar -C "$build_dir" -xf -
            cd -- "$build_dir"
            npm ci
            npm run build -- --outDir /output --emptyOutDir
        '
)

wait_for_sonic() {
    local address port response deadline=$((SECONDS + 300))
    printf '%s\n' '等待 Sonic 登录接口就绪…'
    while ((SECONDS < deadline)); do
        if address=$(compose port sonic-client-web 80 2>/dev/null); then
            port=${address##*:}
            if [[ "$port" =~ ^[0-9]+$ ]] &&
                response=$(curl -fsS --noproxy '*' --connect-timeout 2 --max-time 5 \
                    "http://127.0.0.1:$port/server/api/controller/users/loginConfig" 2>/dev/null) &&
                grep -Eq '"code"[[:space:]]*:[[:space:]]*2000[[:space:]]*[,}]' <<< "$response"; then
                printf 'Sonic 已就绪，可访问 http://127.0.0.1:%s\n' "$port"
                return
            fi
        fi
        sleep 5
    done
    fail 'Sonic 登录接口在 300 秒内未就绪。请检查 Controller 和数据库。'
}

xml_escape() {
    printf '%s' "$1" | sed -e 's/\&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g'
}

install_job() (
    check_agent
    mkdir -p "$agents_dir" "$log_dir"
    local temp_plist
    temp_plist=$(mktemp "$agents_dir/.sonic-XXXXXX")
    trap 'rm -f -- "$temp_plist"' EXIT

    cat > "$temp_plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key><string>$label</string>
    <key>ProgramArguments</key>
    <array>
        <string>/bin/bash</string>
        <string>$(xml_escape "$repo_dir/scripts/macos/sonic.sh")</string>
        <string>run</string>
    </array>
    <key>EnvironmentVariables</key>
    <dict>
        <key>SONIC_AGENT_DIR</key><string>$(xml_escape "$agent_dir")</string>
        <key>SONIC_JAVA_BIN</key><string>$(xml_escape "$java_bin")</string>
        <key>ANDROID_HOME</key><string>$(xml_escape "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}")</string>
    </dict>
    <key>RunAtLoad</key><true/>
    <key>KeepAlive</key><true/>
    <key>ThrottleInterval</key><integer>15</integer>
    <key>StandardOutPath</key><string>$(xml_escape "$log_dir/sonic.log")</string>
    <key>StandardErrorPath</key><string>$(xml_escape "$log_dir/sonic.log")</string>
</dict>
</plist>
EOF
    plutil -lint "$temp_plist"

    if launchctl print "$job" >/dev/null 2>&1; then
        if cmp -s "$temp_plist" "$plist"; then
            printf '%s\n' 'Sonic 后台任务已安装。'
            return
        fi
        launchctl bootout "$job"
    elif agent_process_running; then
        fail '检测到已有 Sonic Agent。请先在旧终端按 Ctrl+C，再安装后台任务。'
    fi

    mv -f -- "$temp_plist" "$plist"
    launchctl enable "$job"
    launchctl bootstrap "$domain" "$plist"
    printf 'Sonic 后台任务已启动，日志写入 %s\n' "$log_dir/sonic.log"
)

run_job() {
    check_agent
    wait_for_docker
    if [[ -n "$(compose ps -a -q sonic-client-web)" ]]; then
        compose start
    else
        compose up -d
    fi
    wait_for_sonic

    export ANDROID_HOME=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
    export PATH="$ANDROID_HOME/platform-tools:$(dirname -- "$java_bin"):$PATH"
    cd -- "$agent_dir"
    exec "$java_bin" -Dfile.encoding=utf-8 -jar "$agent_jar"
}

fetch_agent_update() {
    local current target
    [[ -e "$agent_dir/.git" ]] || fail 'Agent 运行目录需要是独立的 Git 仓库。只启动现有 JAR 时请使用 deploy。'
    git -C "$agent_dir" rev-parse --symbolic-full-name '@{upstream}' >/dev/null 2>&1 ||
        fail 'Agent 当前分支没有设置上游。只启动现有 JAR 时请使用 deploy。'
    git -C "$agent_dir" fetch >&2 || fail 'Agent 仓库拉取失败。'
    current=$(git -C "$agent_dir" rev-parse HEAD) || return
    target=$(git -C "$agent_dir" rev-parse '@{upstream}') || return
    if git -C "$agent_dir" merge-base --is-ancestor "$target" "$current"; then
        return
    fi
    git -C "$agent_dir" merge-base --is-ancestor "$current" "$target" ||
        fail 'Agent 当前分支和上游已分叉，请先在 Agent 仓库处理。'
    if git -C "$agent_dir" cat-file -e "$current:$agent_jar" 2>/dev/null &&
        ! git -C "$agent_dir" cat-file -e "$target:$agent_jar" 2>/dev/null; then
        fail "Agent 上游版本缺少运行用的 JAR（$agent_jar）。"
    fi
    printf '%s\n' "$target"
}

apply_agent_update() {
    local target=$1 restart_job=false
    if launchctl print "$job" >/dev/null 2>&1; then
        launchctl bootout "$job"
        restart_job=true
    elif agent_process_running; then
        fail '请先在旧终端按 Ctrl+C 停止手动启动的 Agent，再更新。'
    fi

    if ! git -C "$agent_dir" merge --ff-only "$target"; then
        if [[ "$restart_job" == true ]]; then
            launchctl bootstrap "$domain" "$plist"
        fi
        fail 'Agent 更新失败，请检查 Git 输出中的工作区改动。'
    fi
    if [[ "$restart_job" == true ]]; then
        launchctl bootstrap "$domain" "$plist"
    fi
}

cd -- "$repo_dir"
[[ $(uname -s) == Darwin ]] || fail '请在部署 Sonic Agent 的 Mac 上运行此脚本。'

case "${1:-}" in
    install)
        install_job
        ;;
    deploy|deploy-all)
        check_agent
        agent_update=''
        if [[ "$1" == deploy-all ]]; then
            if ! launchctl print "$job" >/dev/null 2>&1 && agent_process_running; then
                fail '请先在旧终端按 Ctrl+C 停止手动启动的 Agent，再进行联合部署。'
            fi
            agent_update=$(fetch_agent_update) || exit $?
        fi
        case "${2:-}" in
            --local-web)
                wait_for_docker
                build_web
                compose -f docker-compose.yml -f docker-compose.local.yml up -d
                ;;
            '')
                wait_for_docker
                compose up -d
                ;;
            *) fail 'deploy 和 deploy-all 支持 --local-web 参数。' ;;
        esac
        wait_for_sonic
        if [[ -n "$agent_update" ]]; then
            apply_agent_update "$agent_update"
        fi
        if ! launchctl print "$job" >/dev/null 2>&1; then
            install_job
        fi
        ;;
    status)
        compose ps
        launchctl print "$job"
        ;;
    run)
        run_job
        ;;
    *) fail '请为 bash scripts/macos/sonic.sh 指定 install、deploy、deploy-all 或 status。' ;;
esac
