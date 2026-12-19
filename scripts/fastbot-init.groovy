import groovy.io.FileType
import java.nio.file.Files
import java.util.concurrent.TimeUnit

// 在 Sonic 的「自定义脚本」步骤中选择 Groovy，粘贴此文件的全部内容。
// 路径以运行 Sonic Agent 的机器或容器为准。
File sonicDir = new File('/Users/luozi/Sonic')
File fastbotDir = new File(sonicDir, 'Fastbot_Android')
def apks = [
    dev   : new File(sonicDir, 'app_timoClubDev_release_v282_2026-05-07_release.apk'),
    online: new File(sonicDir, 'app_timoClubOnline_release_v282_2026-05-07_release.apk')
]
String variant = 'both' // both、dev 或 online
String adb = '/Users/luozi/Sonic/agent/sonic-agent-v2.7.2-macosx_arm64/plugins/adb'
String aapt2 = '' // 留空时自动查找。也可以填写 SDK build-tools 中 aapt2 的绝对路径。

if (variant != 'both' && !apks.containsKey(variant)) {
    throw new IllegalArgumentException("variant 只能设置为 both、dev 或 online，当前值为 ${variant}")
}
def selectedApks = variant == 'both' ? apks.values().toList() : [apks[variant]]
def jars = ['monkeyq.jar', 'fastbot-thirdpart.jar', 'framework.jar'].collect {
    new File(fastbotDir, it)
}
File xpathActions = new File(fastbotDir, 'max.xpath.actions')
(jars + selectedApks + [xpathActions]).each { file ->
    if (!file.isFile() || !file.canRead() || file.length() == 0) {
        throw new IllegalArgumentException("Agent 无法读取文件，或文件为空：${file.absolutePath}")
    }
}
File libsDir = new File(fastbotDir, 'libs')
def libs = libsDir.listFiles()?.findAll { !it.name.startsWith('.') }
if (!libs || !libs.any { it.isDirectory() || it.name.endsWith('.so') }) {
    throw new IllegalArgumentException("Agent 找不到 Fastbot 原生库：${libsDir.absolutePath}")
}

String serial = androidStepHandler.iDevice?.serialNumber
if (!serial) {
    throw new IllegalStateException('Sonic 当前没有选中 Android 设备')
}
File adbFile = new File(adb)
if (!adbFile.isFile() || !adbFile.canExecute()) {
    throw new IllegalStateException("Agent 无法执行指定的 ADB：${adb}")
}
List<String> adbDevice = [adb, '-s', serial]

def executablePath = { File tool ->
    tool.isFile() && tool.canExecute() ? tool.absolutePath : null
}
if (!aapt2) {
    def sdkRoots = [
        System.getenv('ANDROID_HOME'),
        System.getenv('ANDROID_SDK_ROOT'),
        '/Users/luozi/Library/Android/sdk',
        new File(System.getProperty('user.home'), 'Library/Android/sdk').absolutePath
    ].findAll { it }.unique()
    aapt2 = sdkRoots.findResult { sdkPath ->
        def versions = new File(sdkPath, 'build-tools').listFiles()?.findAll { it.isDirectory() } ?: []
        versions.sort { version ->
            version.name.tokenize('.').collect { it.padLeft(6, '0') }.join('.')
        }
        versions.reverse().findResult { version -> executablePath(new File(version, 'aapt2')) }
    }
    if (!aapt2) {
        def pathDirs = (System.getenv('PATH') ?: '').tokenize(File.pathSeparator)
        def toolDirs = [
            new File(sonicDir, 'tools/aapt2-8.13.2').absolutePath,
            adbFile.absoluteFile.parent,
            '/opt/homebrew/bin',
            '/usr/local/bin'
        ] + pathDirs
        aapt2 = toolDirs.unique().findResult { dir -> executablePath(new File(dir, 'aapt2')) }
    }
    if (!aapt2) {
        throw new IllegalStateException(
            "Agent 找不到可执行的 aapt2。已检查 SDK：${sdkRoots.join('、')}，以及 Sonic 工具目录、ADB 所在目录、Homebrew 和 PATH。" +
            "请安装 Android SDK Build-Tools，或将脚本开头的 aapt2 填为服务器上该工具的绝对路径。")
    }
} else {
    File tool = new File(aapt2)
    if (!tool.isAbsolute() || !executablePath(tool)) {
        throw new IllegalStateException("请将 aapt2 填为 Agent 可以执行的文件的绝对路径。当前值：${aapt2}")
    }
}

File workDir = Files.createTempDirectory('sonic-fastbot-').toFile()
File stdout = new File(workDir, 'stdout.log')
File stderr = new File(workDir, 'stderr.log')
def run = { String description, List<String> command, File output ->
    Process process
    try {
        process = new ProcessBuilder(command)
            .redirectOutput(output)
            .redirectError(stderr)
            .start()
    } catch (IOException e) {
        throw new IllegalStateException("无法启动 ${command[0]}，请检查 Agent 上的工具路径：${e.message}", e)
    }
    try {
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            throw new IllegalStateException("${description}超时（120 秒）")
        }
        if (process.exitValue() != 0) {
            String detail = stderr.getText('UTF-8').trim() ?: output.getText('UTF-8').trim()
            throw new IllegalStateException("${description}失败（退出码 ${process.exitValue()}）：${detail}")
        }
    } finally {
        if (process.isAlive()) {
            process.destroyForcibly()
        }
    }
}

try {
    // Fastbot 按行读取 String #N: 内容，两个 APK 的编号可以重复。
    File validStrings = new File(workDir, 'max.valid.strings')
    validStrings.withWriter('UTF-8') { writer ->
        selectedApks.each { apk ->
            run("提取 ${apk.name} 的字符串", [aapt2, 'dump', 'strings', apk.absolutePath], stdout)
            boolean found = false
            stdout.eachLine('UTF-8') { line ->
                if (line =~ /^String #\d+ *: .+/) {
                    writer.write(line + '\n')
                    found = true
                }
            }
            if (!found) {
                throw new IllegalStateException("${apk.name} 未提取到可用字符串")
            }
        }
    }

    Map<String, Long> expectedSizes = [:]
    jars.each { jar ->
        String target = '/sdcard/' + jar.name
        expectedSizes[target] = jar.length()
        run("推送 ${jar.name}", adbDevice + ['push', jar.absolutePath, target], stdout)
    }

    String deviceLibsDir = '/data/local/tmp/'
    def recordLib = { File lib ->
        String relativePath = libsDir.toPath().relativize(lib.toPath()).join('/')
        expectedSizes[deviceLibsDir + relativePath] = lib.length()
    }
    libs.each { lib ->
        if (lib.isDirectory()) {
            lib.eachFileRecurse(FileType.FILES, recordLib)
        } else if (lib.isFile()) {
            recordLib(lib)
        }
    }
    run('推送 Fastbot 原生库', adbDevice + ['push'] + libs*.absolutePath + [deviceLibsDir], stdout)

    [
        '/sdcard/max.valid.strings': validStrings,
        '/sdcard/max.xpath.actions': xpathActions
    ].each { String target, File source ->
        String staged = target + '.' + UUID.randomUUID() + '.tmp'
        run("推送 ${source.name}", adbDevice + ['push', source.absolutePath, staged], stdout)
        run("启用 ${source.name}", adbDevice + ['shell', 'mv', '-f', staged, target], stdout)
        expectedSizes[target] = source.length()
    }

    // 从同一台设备读取每个目标文件的字节数，缺失或大小不符时让步骤失败。
    def sizeCommands = expectedSizes.keySet().collect { path ->
        String quotedPath = "'" + path.replace("'", "'\\''") + "'"
        "wc -c < ${quotedPath}"
    }
    run("校验设备 ${serial} 上的推送文件",
        adbDevice + ['shell', 'set -e; ' + sizeCommands.join('; ')], stdout)
    def actualSizes = stdout.readLines('UTF-8')
    if (actualSizes.size() != expectedSizes.size()) {
        throw new IllegalStateException("设备 ${serial} 返回的文件大小数量不符：${actualSizes}")
    }
    def verified = []
    expectedSizes.eachWithIndex { path, size, index ->
        String actual = actualSizes[index].trim()
        if (actual != size.toString()) {
            throw new IllegalStateException("设备 ${serial} 的 ${path} 大小不符，预期 ${size} 字节，实际 ${actual} 字节")
        }
        verified << "${path}（${actual} 字节）"
    }
    return "Fastbot 初始化完成。设备 ${serial}，字符串来源 ${variant}。已校验 ${verified.join('；')}。"
} finally {
    workDir.deleteDir()
}
