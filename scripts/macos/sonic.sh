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

wait_for_docker() {
    command -v docker >/dev/null || fail '找不到 Docker CLI。'
    if docker info >/dev/null 2>&1; then
        return
    fi

    if [[ -d /Applications/Docker.app || -d "$HOME/Applications/Docker.app" ]]; then
        open -g -a Docker || true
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
    launchctl print "$domain" >/dev/null 2>&1 || fail '请先登录 Mac 桌面，再安装后台启动任务。'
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
    elif pgrep -f '[s]onic-agent-macosx-arm64[.]jar' >/dev/null; then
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

cd -- "$repo_dir"
[[ $(uname -s) == Darwin ]] || fail '请在部署 Sonic Agent 的 Mac 上运行此脚本。'

case "${1:-}" in
    install)
        install_job
        ;;
    deploy)
        check_agent
        case "${2:-}" in
            --local-web)
                (cd sonic-client-web && npm ci && npm run build)
                wait_for_docker
                compose -f docker-compose.yml -f docker-compose.local.yml up -d
                ;;
            '')
                wait_for_docker
                compose up -d
                ;;
            *) fail '请运行 bash scripts/macos/sonic.sh deploy 或加上 --local-web。' ;;
        esac
        if ! launchctl print "$job" >/dev/null 2>&1; then
            install_job
        fi
        wait_for_sonic
        ;;
    status)
        compose ps
        launchctl print "$job"
        ;;
    run)
        run_job
        ;;
    *) fail '请为 bash scripts/macos/sonic.sh 指定 install、deploy 或 status。' ;;
esac
