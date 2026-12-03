package io.workbuddy.pibutler

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.ChannelSftp
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ───────────────────────────── 指标模型与解析 ─────────────────────────────

data class Metrics(
    val ts: Float = 0f,
    val tempC: Float? = null,
    val load1: Float? = null,
    val load5: Float? = null,
    val load15: Float? = null,
    val memTotalKb: Float? = null,
    val memAvailKb: Float? = null,
    val freqMhz: Float? = null,
    val powerW: Float? = null,
    val throttled: String? = null,
) {
    val memUsedPct: Float?
        get() {
            val t = memTotalKb ?: return null
            val a = memAvailKb ?: return null
            return if (t > 0) (((t - a) / t) * 100f).coerceIn(0f, 100f) else null
        }
}

// 一次 SSH exec 采集全部指标；vcgencmd 缺失时各段独立为空
val COLLECT_CMD = """
echo "TEMP=${'$'}(cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null)";
echo "LOAD=${'$'}(cut -d ' ' -f1-3 /proc/loadavg 2>/dev/null)";
echo "MEM=${'$'}(awk '/^MemTotal/{print ${'$'}2}' /proc/meminfo 2>/dev/null) ${'$'}(awk '/^MemAvailable/{print ${'$'}2}' /proc/meminfo 2>/dev/null)";
V=${'$'}(command -v vcgencmd 2>/dev/null || echo /usr/bin/vcgencmd);
echo "FREQ=${'$'}(${'$'}V measure_clock arm 2>/dev/null | cut -d= -f2)";
echo "THR=${'$'}(${'$'}V get_throttled 2>/dev/null | cut -d= -f2)";
echo "PMIC_START"; ${'$'}V pmic_read_adc 2>/dev/null; echo "PMIC_END"
"""

fun parseOutput(raw: String, ts: Float): Metrics {
    var temp: Float? = null
    var l1: Float? = null; var l5: Float? = null; var l15: Float? = null
    var memT: Float? = null; var memA: Float? = null
    var freq: Float? = null
    var thr: String? = null
    val currents = HashMap<String, Float>()
    val volts = HashMap<String, Float>()
    var inPmic = false

    raw.lines().forEach { line0 ->
        val line = line0.trim()
        when {
            line == "PMIC_START" -> inPmic = true
            line == "PMIC_END" -> inPmic = false
            inPmic -> {
                // 形如：3V3_SYS_A current(1)=0.06245952A
                val eq = line.indexOf('=') ; if (eq > 0) {
                    val namePart = line.substring(0, eq).trim()
                    val valueStr = line.substring(eq + 1).trim().trimEnd('A', 'V').trim()
                    val value = valueStr.toFloatOrNull() ?: return@forEach
                    val name = namePart.split(" ").firstOrNull() ?: return@forEach
                    if (name.endsWith("_A")) currents[name.removeSuffix("_A")] = value
                    else if (name.endsWith("_V")) volts[name.removeSuffix("_V")] = value
                }
            }
            else -> {
                val idx = line.indexOf('=')
                if (idx > 0) {
                    val k = line.substring(0, idx)
                    val v = line.substring(idx + 1).trim()
                    when (k) {
                        "TEMP" -> temp = v.toFloatOrNull()?.div(1000f)
                        "LOAD" -> {
                            val p = v.split(" ").filter { it.isNotBlank() }
                            if (p.isNotEmpty()) l1 = p[0].toFloatOrNull()
                            if (p.size > 1) l5 = p[1].toFloatOrNull()
                            if (p.size > 2) l15 = p[2].toFloatOrNull()
                        }
                        "MEM" -> {
                            val p = v.split(" ").filter { it.isNotBlank() }
                            if (p.isNotEmpty()) memT = p[0].toFloatOrNull()
                            if (p.size > 1) memA = p[1].toFloatOrNull()
                        }
                        "FREQ" -> freq = v.toFloatOrNull()?.div(1_000_000f)
                        "THR" -> if (v.isNotEmpty()) thr = v
                    }
                }
            }
        }
    }

    // Pi 5 PMIC：Σ(各支路电压×电流)，经验校准补偿未计量支路
    var power: Float? = null
    if (currents.isNotEmpty()) {
        var sum = 0f
        for ((branch, i) in currents) {
            val v = volts[branch]
            if (v != null) sum += i * v
        }
        if (sum > 0f) power = sum * 1.1451f + 0.588f
    }

    return Metrics(ts, temp, l1, l5, l15, memT, memA, freq, power, thr)
}

// ───────────────────────────── 应用状态（全局单例） ─────────────────────────────

data class WakeTarget(
    val name: String,
    val mac: String,
    val broadcast: String = "",
    val ip: String = "",
    val iface: String = "eth0",
    val method: String = "wakeonlan",
)

object Store {
    // 连接配置
    var host by mutableStateOf("")
    var port by mutableStateOf("22")
    var user by mutableStateOf("pi")

    // 网络环境自动切换（WiFi SSID -> 家庭局域网地址 / 公网地址）
    var autoSwitch by mutableStateOf(false)
    var homeSsid by mutableStateOf("")
    var homeHost by mutableStateOf("")
    var homePort by mutableStateOf("22")
    var awayHost by mutableStateOf("")
    var awayPort by mutableStateOf("22")
    var currentSsid by mutableStateOf("")
    var ssidDiag by mutableStateOf("")
    var activeProfile by mutableStateOf("Away")
    var keyText by mutableStateOf("")
    var passphrase by mutableStateOf("")

    // 运行状态
    var connected by mutableStateOf(false)
    var status by mutableStateOf("Disconnected")
    var latest by mutableStateOf<Metrics?>(null)
    var lastUpdate by mutableStateOf("")
    var interval by mutableStateOf(2f)

    // 远程命令 / 文件传输
    var cmdText by mutableStateOf("uptime")
    var cmdOutput by mutableStateOf("")
    var cmdBusy by mutableStateOf(false)

    // 交互式终端（带 PTY，可输入 sudo 密码）
    var shellActive by mutableStateOf(false)
    var shellOutput by mutableStateOf("")
    var shellInput by mutableStateOf("")
    var shellHideTyping by mutableStateOf(false)
    private var shellChannel: ChannelShell? = null
    private var shellReadJob: Job? = null
    var browsePath by mutableStateOf("/home/")
    var uploadName by mutableStateOf("")
    var uploadUri: android.net.Uri? = null
    var downloadTarget by mutableStateOf("")
    var fileMsg by mutableStateOf("")
    var remoteEntries by mutableStateOf<List<Pair<String, Boolean>>>(emptyList())

    // 远程唤醒配置
    val wakeTargets = mutableStateListOf<WakeTarget>()
    var wakeBusy by mutableStateOf(false)
    var wakeMsg by mutableStateOf("")

    // 曲线历史（最多 300 点）
    val tempHist = mutableStateListOf<Pair<Float, Float>>()
    val loadHist = mutableStateListOf<Pair<Float, Float>>()
    val memHist = mutableStateListOf<Pair<Float, Float>>()
    val powerHist = mutableStateListOf<Pair<Float, Float>>()
    val logs = mutableStateListOf<String>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var session: com.jcraft.jsch.Session? = null
    private var startMs: Long = System.currentTimeMillis()

    fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logs.add("[$ts] $msg")
        while (logs.size > 40) logs.removeAt(0)
    }

    fun elapsedSec(): Float = (System.currentTimeMillis() - startMs) / 1000f

    fun clearCharts() {
        tempHist.clear(); loadHist.clear(); memHist.clear(); powerHist.clear()
    }

    fun hasLocationPermission(ctx: android.content.Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(ctx: android.content.Context): Boolean = runCatching {
        val lm = ctx.getSystemService(android.content.Context.LOCATION_SERVICE) as? LocationManager
        if (lm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return@runCatching lm.isLocationEnabled
        Settings.Secure.getInt(ctx.contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0
    }.getOrDefault(false)

    fun readSsid(ctx: android.content.Context): Pair<String?, String> = runCatching {
        if (!hasLocationPermission(ctx)) return@runCatching null to "Location permission not granted"
        if (!isLocationEnabled(ctx)) return@runCatching null to "Location services OFF — enable them to read the WiFi name"
        val wm = ctx.getSystemService(android.content.Context.WIFI_SERVICE) as? WifiManager
            ?: return@runCatching null to "WiFi service unavailable"
        val info = wm.connectionInfo ?: return@runCatching null to "Not connected to WiFi"
        val ssid = info.ssid.removeSurrounding("\"")
        if (ssid.isBlank() || ssid == "<unknown ssid>") {
            null to "System hides the WiFi name — turn on Location and WiFi scanning"
        } else ssid to ""
    }.getOrElse { e -> null to ("Failed: ${e.javaClass.simpleName}: ${e.message}") }

    fun refreshProfile(ctx: android.content.Context) {
        val (ssid, diag) = readSsid(ctx)
        currentSsid = ssid ?: "Unknown"
        ssidDiag = diag
        val atHome = autoSwitch && ssid != null && homeSsid.isNotBlank() && homeHost.isNotBlank() && ssid == homeSsid
        activeProfile = if (atHome) "Home" else "Away"
        host = if (atHome) homeHost else awayHost
        port = if (atHome) homePort else awayPort
    }

    fun setHostPort(ctx: android.content.Context, newHost: String, newPort: String) {
        if (autoSwitch && activeProfile == "Home") {
            homeHost = newHost; homePort = newPort
        } else {
            awayHost = newHost; awayPort = newPort
        }
        host = newHost; port = newPort
        saveProfile(ctx)
    }

    fun saveProfile(ctx: android.content.Context) {
        ctx.getSharedPreferences("config", android.content.Context.MODE_PRIVATE).edit()
            .putString("host", awayHost)
            .putString("port", awayPort)
            .putBoolean("auto_switch", autoSwitch)
            .putString("home_ssid", homeSsid)
            .putString("home_host", homeHost)
            .putString("home_port", homePort)
            .apply()
    }

    fun saveWakeTargets(ctx: android.content.Context) {
        val arr = JSONArray()
        wakeTargets.forEach { t ->
            arr.put(JSONObject().apply {
                put("name", t.name); put("mac", t.mac); put("broadcast", t.broadcast)
                put("ip", t.ip); put("iface", t.iface); put("method", t.method)
            })
        }
        ctx.getSharedPreferences("config", android.content.Context.MODE_PRIVATE).edit()
            .putString("wake_targets", arr.toString()).apply()
    }

    fun loadWakeTargets(ctx: android.content.Context) {
        val raw = ctx.getSharedPreferences("config", android.content.Context.MODE_PRIVATE)
            .getString("wake_targets", null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            wakeTargets.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                wakeTargets.add(WakeTarget(
                    o.optString("name", "PC"), o.optString("mac", ""),
                    o.optString("broadcast", ""), o.optString("ip", ""),
                    o.optString("iface", "eth0"), o.optString("method", "wakeonlan")))
            }
        }
    }

    private val macRe = Regex("^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$")
    private val ifaceRe = Regex("^[A-Za-z0-9_-]{1,16}$")
    private fun validIp(v: String): Boolean {
        if (!Regex("^(\\d{1,3}\\.){3}\\d{1,3}$").matches(v)) return false
        return v.split('.').all { it.toIntOrNull() in 0..255 }
    }

    fun wake(t: WakeTarget) {
        if (!connected) throw IllegalStateException("Not connected")
        if (!macRe.matches(t.mac)) throw IllegalArgumentException("Invalid MAC address")
        val mac = t.mac.replace('-', ':')
        val cmd = when (t.method) {
            "etherwake" -> {
                if (!ifaceRe.matches(t.iface)) throw IllegalArgumentException("Invalid interface")
                "sudo etherwake -i ${t.iface} $mac"
            }
            else -> if (t.broadcast.isBlank()) "wakeonlan $mac"
            else {
                if (!validIp(t.broadcast)) throw IllegalArgumentException("Invalid broadcast address")
                "wakeonlan -i ${t.broadcast} $mac"
            }
        }
        wakeBusy = true
        wakeMsg = "Sending magic packet to ${t.name}..."
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { execFull(cmd) }
                log("WoL ${t.name}: $cmd -> ${result.replace("\n", " ")}")
                if (t.ip.isNotBlank()) {
                    if (!validIp(t.ip)) throw IllegalArgumentException("Invalid target IP")
                    wakeMsg = "Packet sent. Waiting for ${t.name} to boot..."
                    var online = false
                    repeat(12) {
                        if (!isActive) return@repeat
                        val ping = withContext(Dispatchers.IO) { execFull("ping -c 1 -W 2 ${t.ip}") }
                        if (ping.contains("exit code: 0")) { online = true; return@repeat }
                        delay(5000)
                    }
                    wakeMsg = if (online) "${t.name} is online ✓" else "Packet sent, but ${t.name} did not respond within 60s"
                } else wakeMsg = "Magic packet sent to ${t.name}"
            } catch (e: Exception) {
                wakeMsg = "Wake failed: ${e.message ?: e.javaClass.simpleName}"
                log("WoL failed: ${e.message}")
            } finally { wakeBusy = false }
        }
    }

    private fun newSession(): com.jcraft.jsch.Session {
        if (host.isBlank() || user.isBlank()) throw IllegalStateException("Host / username required")
        val keyContent = keyText.trim()
        if (keyContent.isEmpty()) throw IllegalStateException("Paste a key or pick a key file")
        log("Key header: ${keyContent.lineSequence().firstOrNull()?.take(50) ?: "empty"}")
        val jsch = JSch()
        // 诊断日志：输出密钥解析与认证细节
        com.jcraft.jsch.JSch.setLogger(object : com.jcraft.jsch.Logger {
            override fun isEnabled(level: Int) = level <= com.jcraft.jsch.Logger.WARN
            override fun log(level: Int, message: String) = Store.log("jsch: $message")
        })
        jsch.addIdentity(
            "pi_key",
            keyContent.toByteArray(),
            null,
            if (passphrase.isEmpty()) null else passphrase.toByteArray()
        )
        val s = jsch.getSession(user.trim(), host.trim(), port.trim().toIntOrNull() ?: 22)
        // 现代树莓派 OS（OpenSSH 8.8+）默认禁用 ssh-rsa(SHA-1) 签名，需显式协商 rsa-sha2-256/512
        s.setConfig("PubkeyAcceptedAlgorithms",
            "ssh-ed25519,ssh-ed25519-cert-v01@openssh.com,rsa-sha2-512,rsa-sha2-256,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,ssh-rsa")
        s.setConfig("PreferredAuthentications", "publickey")
        s.setConfig("StrictHostKeyChecking", "no") // MVP：信任主机，正式版应校验指纹
        s.timeout = 10_000
        return s
    }

    fun exec(cmd: String): String {
        val s = session ?: throw IllegalStateException("Not connected")
        val ch = s.openChannel("exec") as ChannelExec
        ch.setCommand(cmd)
        ch.setInputStream(null)
        val input = ch.inputStream
        val err = ch.errStream
        ch.connect(5_000)
        val out = StringBuilder()
        val buf = ByteArray(4096)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.append(String(buf, 0, n, Charsets.UTF_8))
        }
        ch.disconnect()
        return out.toString()
    }

    /** 执行任意远端命令，返回 stdout + stderr + 退出码 */
    fun execFull(cmd: String): String {
        val s = session ?: throw IllegalStateException("Not connected")
        val ch = s.openChannel("exec") as ChannelExec
        ch.setCommand(cmd)
        ch.setInputStream(null)
        val input = ch.inputStream
        val err = ch.errStream
        ch.connect(10_000)
        val out = StringBuilder()
        val buf = ByteArray(4096)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.append(String(buf, 0, n, Charsets.UTF_8))
        }
        val errText = err.readBytes().toString(Charsets.UTF_8)
        var code = ch.exitStatus
        ch.disconnect()
        if (errText.isNotBlank()) out.append("\n[stderr]\n").append(errText)
        out.append("\n[exit code: $code]")
        return out.toString()
    }

    private fun shellClean(text: String): String = text
        .replace(Regex("\u001B\\[[0-?]*[ -/]*[@-~]"), "")
        .replace("\r", "")

    private fun shellAppend(text: String) {
        shellOutput = (shellOutput + text).takeLast(20000)
    }

    fun startShell(cols: Int = 100, rows: Int = 30) {
        if (shellActive) return
        val s = session ?: throw IllegalStateException("Not connected")
        val ch = s.openChannel("shell") as ChannelShell
        ch.setPty(true)
        ch.setPtyType("xterm-256color", cols, rows, 0, 0)
        ch.connect(10_000)
        shellChannel = ch
        shellActive = true
        shellOutput = "Interactive shell started (PTY: xterm-256color)\n"
        log("Interactive shell started")
        shellReadJob = scope.launch {
            val buf = ByteArray(8192)
            val input = ch.inputStream
            try {
                while (isActive) {
                    val n = input.read(buf)
                    if (n < 0) break
                    val text = shellClean(String(buf, 0, n, Charsets.UTF_8))
                    withContext(Dispatchers.Main) { shellAppend(text) }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { shellAppend("\n[shell error: ${e.message}]\n") }
            } finally {
                withContext(Dispatchers.Main) {
                    shellActive = false
                    shellAppend("\n[shell closed]\n")
                }
                runCatching { ch.disconnect() }
                if (shellChannel === ch) shellChannel = null
            }
        }
    }

    fun sendShell(text: String, newline: Boolean = true) {
        val ch = shellChannel ?: throw IllegalStateException("Shell not started")
        val payload = if (newline) "$text\n" else text
        scope.launch(Dispatchers.IO) {
            ch.outputStream.write(payload.toByteArray(Charsets.UTF_8))
            ch.outputStream.flush()
        }
    }

    fun stopShell() {
        shellReadJob?.cancel()
        shellReadJob = null
        runCatching { shellChannel?.disconnect() }
        shellChannel = null
        if (shellActive) {
            shellActive = false
            shellAppend("\n[shell stopped]\n")
        }
    }

    fun clearShell() { shellOutput = "" }

    fun runCommand(cmd: String) {
        if (cmd.isBlank()) return
        cmdBusy = true
        cmdOutput = "Running: $cmd\n"
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { execFull(cmd) }
                cmdOutput += result
                log("Command finished: $cmd")
            } catch (e: Exception) {
                cmdOutput += "Error: ${e.message ?: e.javaClass.simpleName}"
                log("Command failed: ${e.message}")
            } finally {
                cmdBusy = false
            }
        }
    }

    /** 在 SFTP channel 上执行操作，自动开关 channel */
    fun <T> withSftp(block: (ChannelSftp) -> T): T {
        val s = session ?: throw IllegalStateException("Not connected")
        val ch = s.openChannel("sftp") as ChannelSftp
        ch.connect(10_000)
        return try { block(ch) } finally { ch.disconnect() }
    }

    fun listRemote(path: String) {
        scope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    withSftp { ch ->
                        ch.ls(path).mapNotNull { e ->
                            (e as? ChannelSftp.LsEntry)?.let { it.filename to it.attrs.isDir }
                        }
                    }
                }
                remoteEntries = list.filter { (name, _) -> name != "." && name != ".." }
                browsePath = if (path.endsWith("/")) path else "$path/"
                fileMsg = "${remoteEntries.size} entries"
            } catch (e: Exception) {
                fileMsg = "List failed: ${e.message}"
            }
        }
    }

    fun goUp() {
        val p = browsePath.trimEnd('/')
        listRemote(if (p.contains('/')) p.substringBeforeLast('/').ifEmpty { "/" } else "/")
    }

    fun connect() {
        stopShell()
        if (job?.isActive == true) disconnect()
        startMs = System.currentTimeMillis()
        job = scope.launch {
            while (isActive) {
                try {
                    status = "Connecting ${host.trim()}:${port.trim()} ..."
                    log(status)
                    session = withContext(Dispatchers.IO) { newSession().apply { connect(10_000) } }
                    connected = true
                    status = "Connected"
                    log("Connected, polling every ${interval.toInt()}s")
                    while (isActive) {
                        val m = withContext(Dispatchers.IO) { exec(COLLECT_CMD) }
                        val metrics = parseOutput(m, elapsedSec())
                        latest = metrics
                        metrics.tempC?.let { push(tempHist, metrics.ts, it) }
                        metrics.load1?.let { push(loadHist, metrics.ts, it) }
                        metrics.memUsedPct?.let { push(memHist, metrics.ts, it) }
                        metrics.powerW?.let { push(powerHist, metrics.ts, it) }
                        lastUpdate = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                        delay((interval * 1000).toLong())
                    }
                } catch (e: Exception) {
                    if (!isActive) break
                    val detail = if (e is com.jcraft.jsch.JSchException) e.message ?: "JSchException" else (e.message ?: e.javaClass.simpleName)
                    log("Error: $detail")
                    if (detail.contains("Auth fail")) {
                        log("提示: 1)确认用户名是否正确(非pi用户请修改) 2)确认 ~/.ssh/authorized_keys 已包含对应公钥 3)确认选择的是私钥而非公钥文件")
                    }
                    status = "Error, retrying in 5s"
                    connected = false
                    runCatching { session?.disconnect() }
                    session = null
                    delay(5_000)
                }
            }
        }
    }

    fun disconnect() {
        stopShell()
        job?.cancel(); job = null
        runCatching { session?.disconnect() }
        session = null
        connected = false
        status = "Disconnected"
        log("Disconnected")
    }

    private fun push(list: SnapshotStateList<Pair<Float, Float>>, t: Float, v: Float) {
        list.add(t to v)
        while (list.size > 300) list.removeAt(0)
    }
}

// ───────────────────────────── UI ─────────────────────────────

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        Store.awayHost = prefs.getString("host", "") ?: ""
        Store.awayPort = prefs.getString("port", "22") ?: "22"
        Store.autoSwitch = prefs.getBoolean("auto_switch", false)
        Store.homeSsid = prefs.getString("home_ssid", "") ?: ""
        Store.homeHost = prefs.getString("home_host", "") ?: ""
        Store.homePort = prefs.getString("home_port", "22") ?: "22"
        Store.refreshProfile(this)
        Store.user = prefs.getString("user", "pi") ?: "pi"
        Store.interval = prefs.getFloat("interval", 2f)
        Store.loadWakeTargets(this)
        Store.keyText = prefs.getString("key", "") ?: ""
        Store.passphrase = prefs.getString("passphrase", "") ?: ""

        setContent { App() }
    }

    override fun onResume() {
        super.onResume()
        runCatching { Store.refreshProfile(this) }
    }
}

// 小工具：setContent 里发起保存的协程太绕，直接在按钮点击时保存（见 ConnectTab）

@Composable
fun App() {
    val dark = isSystemInDarkTheme()
    MaterialTheme(
        colorScheme = if (dark) darkColorScheme() else lightColorScheme()
    ) {
        var page by remember { mutableIntStateOf(0) }
        Scaffold(
            bottomBar = {
                NavigationBar {
                    val items = listOf(
                        Triple("Home", Icons.Filled.Dashboard, 0),
                        Triple("Charts", Icons.Filled.ShowChart, 1),
                        Triple("Connect", Icons.Filled.Link, 2),
                        Triple("Shell", Icons.Filled.Terminal, 3),
                        Triple("Files", Icons.Filled.FolderOpen, 4),
                        Triple("Wake", Icons.Filled.PowerSettingsNew, 5),
                        Triple("Settings", Icons.Filled.Settings, 6),
                    )
                    items.forEach { (label, icon, idx) ->
                        NavigationBarItem(
                            selected = page == idx,
                            onClick = { page = idx },
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(label, maxLines = 1, softWrap = false,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp)) },
                        )
                    }
                }
            }
        ) { padding ->
            Box(Modifier.padding(padding)) {
                when (page) {
                    0 -> OverviewTab()
                    1 -> ChartsTab()
                    2 -> ConnectTab()
                    3 -> ShellTab()
                    4 -> FilesTab()
                    5 -> WakeTab()
                    6 -> SettingsTab()
                }
            }
        }
    }
}

@Composable
fun statusColor(v: Float?, warn: Float, crit: Float): Color = when {
    v == null -> MaterialTheme.colorScheme.outline
    v < warn -> Color(0xFF30D158)
    v < crit -> Color(0xFFFF9F0A)
    else -> Color(0xFFFF453A)
}

@Composable
fun MetricCard(label: String, value: String, unit: String, note: String, color: Color, modifier: Modifier = Modifier) {
    Card(modifier = modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
        Column(Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(value, fontSize = 32.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = color)
                if (unit.isNotEmpty()) {
                    Spacer(Modifier.width(4.dp))
                    Text(unit, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (note.isNotEmpty()) {
                Text(note, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun OverviewTab() {
    val m = Store.latest
    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        // 节流告警横幅
        if (m?.throttled != null && m.throttled != "0x0") {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0x33FF9F0A))) {
                    Text(
                        "⚠ Throttled = ${m.throttled}: undervoltage or thermal throttling detected",
                        color = Color(0xFFFF9F0A),
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard("CPU Temp", m?.tempC?.let { "%.1f".format(it) } ?: "—", "°C",
                    m?.freqMhz?.let { "%.0f MHz".format(it) } ?: "",
                    statusColor(m?.tempC, 50f, 70f), Modifier.weight(1f))
                MetricCard("Load (1m)", m?.load1?.let { "%.2f".format(it) } ?: "—", "",
                    m?.let { "5m ${it.load5 ?: "—"} / 15m ${it.load15 ?: "—"}" } ?: "",
                    statusColor(m?.load1, 2f, 4f), Modifier.weight(1f))
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard("Memory", m?.memUsedPct?.let { "%.0f".format(it) } ?: "—", "%",
                    "Total − Available",
                    statusColor(m?.memUsedPct, 70f, 90f), Modifier.weight(1f))
                MetricCard("Power (PMIC est.)", m?.powerW?.let { "%.1f".format(it) } ?: "—", "W",
                    "Pi 5 only; Pi 4 needs INA219",
                    if (m?.powerW != null) Color(0xFFBF5AF2) else MaterialTheme.colorScheme.outline,
                    Modifier.weight(1f))
            }
        }
        item {
            Text(
                Store.lastUpdate.ifEmpty { "Waiting for data…" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        if (m == null) {
            item {
                Column(
                    Modifier.fillMaxWidth().padding(top = 60.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("📡 Not connected yet", style = MaterialTheme.typography.titleMedium)
                    Text("Go to Connect tab to configure host and key",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
fun LineChartCard(title: String, data: List<Pair<Float, Float>>, color: Color, unit: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.weight(1f))
                Text(unit, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Canvas(Modifier.fillMaxWidth().height(130.dp).padding(top = 8.dp)) {
                if (data.size < 2) return@Canvas
                val minX = data.first().first
                val maxX = data.last().first
                val minY = data.minOf { it.second }
                val maxY = data.maxOf { it.second }
                val spanY = (maxY - minY).takeIf { it > 1e-6 } ?: 1f
                val spanX = (maxX - minX).takeIf { it > 1e-6 } ?: 1f
                val path = Path()
                data.forEach { (t, v) ->
                    val x = (t - minX) / spanX * size.width
                    val y = size.height - (v - minY) / spanY * size.height
                    if (t == minX) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color, style = Stroke(width = 3f))
            }
            Text("${data.size} samples  ·  min ${if (data.isEmpty()) "—" else "%.2f".format(data.minOf { it.second })}  max ${if (data.isEmpty()) "—" else "%.2f".format(data.maxOf { it.second })}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun ChartsTab() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        LineChartCard("Temperature", Store.tempHist.toList(), Color(0xFFFF9F0A), "°C")
        LineChartCard("Load (1m)", Store.loadHist.toList(), Color(0xFF0A84FF), "load")
        LineChartCard("Memory Usage", Store.memHist.toList(), Color(0xFF30D158), "%")
        LineChartCard("Power (PMIC est.)", Store.powerHist.toList(), Color(0xFFBF5AF2), "W")
    }
}

@Composable
fun ConnectTab() {
    val ctx = LocalContext.current
    val requestLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) Store.refreshProfile(ctx)
    }
    // SAF 文件选择器：从手机任选私钥文件
    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.onSuccess { text ->
                if (!text.isNullOrBlank()) {
                    Store.keyText = text
                    // 立即持久化，下次启动无需重新选择
                    ctx.getSharedPreferences("config", android.content.Context.MODE_PRIVATE).edit()
                        .putString("key", text).apply()
                    Store.log("Key loaded from file (${text.length} chars), saved")
                }
            }.onFailure { Store.log("Failed to read key: ${it.message}") }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Connect to Raspberry Pi", style = MaterialTheme.typography.titleLarge)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-switch by WiFi", style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f))
                    Switch(checked = Store.autoSwitch, onCheckedChange = {
                        Store.autoSwitch = it
                        Store.saveProfile(ctx)
                        Store.refreshProfile(ctx)
                    })
                }
                Text("Current WiFi: ${Store.currentSsid}    Profile: ${Store.activeProfile}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                if (Store.ssidDiag.isNotBlank()) {
                    Text(Store.ssidDiag, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error)
                    if (!Store.hasLocationPermission(ctx)) {
                        OutlinedButton(onClick = { requestLocation.launch(Manifest.permission.ACCESS_FINE_LOCATION) },
                            modifier = Modifier.fillMaxWidth().height(40.dp)) {
                            Text("Grant location permission")
                        }
                    } else if (!Store.isLocationEnabled(ctx)) {
                        OutlinedButton(onClick = {
                            ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }, modifier = Modifier.fillMaxWidth().height(40.dp)) {
                            Text("Open location settings")
                        }
                    }
                }
                if (Store.autoSwitch) {
                    OutlinedTextField(
                        value = Store.homeSsid, onValueChange = {
                            Store.homeSsid = it; Store.saveProfile(ctx); Store.refreshProfile(ctx)
                        },
                        label = { Text("Home WiFi SSID") }, modifier = Modifier.fillMaxWidth(), singleLine = true
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = Store.homeHost, onValueChange = {
                                Store.homeHost = it; Store.saveProfile(ctx); Store.refreshProfile(ctx)
                            },
                            label = { Text("Home host (LAN IP)") }, modifier = Modifier.weight(1f), singleLine = true
                        )
                        OutlinedTextField(
                            value = Store.homePort, onValueChange = {
                                Store.homePort = it; Store.saveProfile(ctx); Store.refreshProfile(ctx)
                            },
                            label = { Text("Port") }, modifier = Modifier.weight(1f), singleLine = true
                        )
                    }
                    Text("Away host: ${Store.awayHost}:${Store.awayPort} — edit the fields below to change it",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        OutlinedTextField(
            value = Store.host, onValueChange = { Store.setHostPort(ctx, it, Store.port) },
            label = { Text("Host / domain (current profile: ${Store.activeProfile})") },
            modifier = Modifier.fillMaxWidth(), singleLine = true
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = Store.port, onValueChange = { Store.setHostPort(ctx, Store.host, it) },
                label = { Text("Port") }, modifier = Modifier.weight(1f), singleLine = true
            )
            OutlinedTextField(
                value = Store.user, onValueChange = { Store.user = it },
                label = { Text("Username") }, modifier = Modifier.weight(1f), singleLine = true
            )
        }
        OutlinedTextField(
            value = Store.passphrase, onValueChange = { Store.passphrase = it },
            label = { Text("Key passphrase (empty if none)") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation()
        )
        OutlinedTextField(
            value = Store.keyText, onValueChange = { Store.keyText = it },
            label = { Text("Private key (masked, paste or pick a file)") },
            placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
            modifier = Modifier.fillMaxWidth().height(120.dp),
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { keyPicker.launch(arrayOf("*/*")) },
                modifier = Modifier.weight(1f)
            ) { Text("📂 Pick key file") }
            if (Store.keyText.isNotEmpty()) {
                OutlinedButton(
                    onClick = { Store.keyText = ""; ctx.getSharedPreferences("config", android.content.Context.MODE_PRIVATE).edit().remove("key").apply() },
                    modifier = Modifier.weight(1f)
                ) { Text("Clear key") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    // 保存配置（不含私钥）
                    ctx.getSharedPreferences("config", android.content.Context.MODE_PRIVATE).edit()
                        .putString("host", Store.awayHost)
                        .putString("port", Store.awayPort)
                        .putString("user", Store.user)
                        .putString("key", Store.keyText)
                        .putString("passphrase", Store.passphrase)
                        .putFloat("interval", Store.interval)
                        .apply()
                    Store.connect()
                },
                enabled = !Store.connected,
                modifier = Modifier.weight(1f).height(50.dp)
            ) { Text(if (Store.connected) "Connected" else "Connect") }
            OutlinedButton(
                onClick = { Store.disconnect() },
                enabled = Store.connected,
                modifier = Modifier.weight(1f).height(50.dp)
            ) { Text("Disconnect") }
        }
        Text(Store.status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Log", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            val clipboard = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            OutlinedButton(onClick = {
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("pibutler-log", Store.logs.joinToString("\n"))
                )
                Store.log("Log copied to clipboard")
            }) { Text("📋 Copy") }
        }
        Card(Modifier.fillMaxWidth().height(180.dp)) {
            LazyColumn(Modifier.padding(8.dp)) {
                items(Store.logs.size) { i ->
                    Text(Store.logs[i], style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
fun ShellTab() {
    var mode by remember { mutableIntStateOf(0) } // 0 = interactive, 1 = one-shot
    val scroll = rememberScrollState()
    LaunchedEffect(Store.shellOutput) {
        if (mode == 0) scroll.animateScrollTo(scroll.maxValue)
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Remote Shell", style = MaterialTheme.typography.titleLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { mode = 0 }, modifier = Modifier.weight(1f)) { Text("Interactive") }
            OutlinedButton(onClick = { mode = 1 }, modifier = Modifier.weight(1f)) { Text("Single command") }
        }

        if (mode == 0) {
            Text("PTY shell — supports sudo and password prompts.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { runCatching { Store.startShell() }
                    .onFailure { Store.shellOutput = "Failed to start shell: ${it.message}" } },
                    enabled = Store.connected && !Store.shellActive,
                    modifier = Modifier.weight(1f)) { Text("Start shell") }
                OutlinedButton(onClick = { Store.stopShell() }, enabled = Store.shellActive,
                    modifier = Modifier.weight(1f)) { Text("Stop") }
                OutlinedButton(onClick = { Store.clearShell() }) { Text("Clear") }
            }
            Card(Modifier.fillMaxWidth().heightIn(min = 260.dp, max = 520.dp)) {
                Text(
                    Store.shellOutput.ifEmpty { "Press Start shell..." },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.verticalScroll(scroll).padding(12.dp)
                )
            }
            OutlinedTextField(
                value = Store.shellInput, onValueChange = { Store.shellInput = it },
                label = { Text("Command / password") },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = if (Store.shellHideTyping)
                    androidx.compose.ui.text.input.PasswordVisualTransformation()
                else androidx.compose.ui.text.input.VisualTransformation.None
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val line = Store.shellInput
                    runCatching { Store.sendShell(line) }.onFailure { Store.shellOutput = "Send failed: ${it.message}" }
                    Store.shellInput = ""
                }, enabled = Store.shellActive, modifier = Modifier.weight(1f)) { Text("Send ⏎") }
                OutlinedButton(onClick = { runCatching { Store.sendShell("\u0003", false) } },
                    enabled = Store.shellActive) { Text("Ctrl+C") }
                OutlinedButton(onClick = { runCatching { Store.sendShell("\u0004", false) } },
                    enabled = Store.shellActive) { Text("Ctrl+D") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = Store.shellHideTyping, onCheckedChange = { Store.shellHideTyping = it })
                Text("Hide typing (for passwords)", style = MaterialTheme.typography.labelSmall)
            }
        } else {
            Text("One-shot command: stdout + stderr + exit code.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                value = Store.cmdText, onValueChange = { Store.cmdText = it },
                label = { Text("Command") }, modifier = Modifier.fillMaxWidth(), singleLine = true
            )
            Button(onClick = { Store.runCommand(Store.cmdText) },
                enabled = Store.connected && !Store.cmdBusy,
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) { Text(if (Store.cmdBusy) "Running..." else "▶ Run command") }
            Card(Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 480.dp)) {
                Text(Store.cmdOutput.ifEmpty { "Output appears here..." },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(12.dp))
            }
        }
    }
}

@Composable
fun FilesTab() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pickUpload = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            Store.uploadUri = uri
            Store.uploadName = uri.lastPathSegment?.substringAfterLast(':') ?: "upload.bin"
            Store.fileMsg = "Ready to upload ${Store.uploadName} to ${Store.browsePath}"
        }
    }
    val pickDownload = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val remote = Store.downloadTarget
        if (uri != null && remote.isNotBlank()) {
            scope.launch {
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        Store.withSftp { ch ->
                            val bos = java.io.ByteArrayOutputStream()
                            ch.get(remote, bos)
                            bos.toByteArray()
                        }
                    }
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    }
                    Store.fileMsg = "Downloaded ${remote.substringAfterLast('/')} (${bytes.size} bytes)"
                } catch (e: Exception) {
                    Store.fileMsg = "Download failed: ${e.message}"
                }
            }
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("File Browser (SFTP)", style = MaterialTheme.typography.titleLarge)
        if (!Store.connected) {
            Text("Connect first on the Connect tab.", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(Store.browsePath, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            OutlinedButton(onClick = { Store.goUp() }, enabled = Store.connected) { Text("⬆ Up") }
        }
        OutlinedButton(onClick = { Store.listRemote(Store.browsePath) }, enabled = Store.connected,
            modifier = Modifier.fillMaxWidth().height(44.dp)) { Text("↻ Refresh") }
        Card(Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 320.dp)) {
            LazyColumn(Modifier.padding(8.dp)) {
                items(Store.remoteEntries.size) { i ->
                    val (name, isDir) = Store.remoteEntries[i]
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            if (isDir) Store.listRemote(Store.browsePath.trimEnd('/') + "/" + name)
                            else {
                                Store.downloadTarget = Store.browsePath.trimEnd('/') + "/" + name
                                pickDownload.launch(name)
                            }
                        }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(if (isDir) Icons.Filled.FolderOpen else Icons.Filled.Download,
                            contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(name, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Divider()
        Text("Upload to current folder", style = MaterialTheme.typography.titleSmall)
        Button(onClick = { pickUpload.launch(arrayOf("*/*")) }, enabled = Store.connected,
            modifier = Modifier.fillMaxWidth().height(44.dp)) { Text("📁 Pick local file") }
        if (Store.uploadUri != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("File: ${Store.uploadName}", modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Button(onClick = {
                    val uri = Store.uploadUri ?: return@Button
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                ctx.contentResolver.openInputStream(uri)?.use { input ->
                                    Store.withSftp { ch ->
                                        ch.put(input, Store.browsePath.trimEnd('/') + "/" + Store.uploadName)
                                    }
                                } ?: throw IllegalStateException("Cannot open local file")
                            }
                            Store.fileMsg = "Uploaded ${Store.uploadName} to ${Store.browsePath}"
                            Store.listRemote(Store.browsePath)
                        } catch (e: Exception) {
                            Store.fileMsg = "Upload failed: ${e.message}"
                        }
                    }
                }, enabled = Store.connected) { Text("⬆ Upload") }
            }
        }
        Text("Tap a folder to enter it; tap a file to download it.",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(Store.fileMsg, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary)
    }
}


@Composable
fun WakeTab() {
    val ctx = LocalContext.current
    var showEditor by remember { mutableStateOf(false) }
    var editIndex by remember { mutableIntStateOf(-1) }
    var confirmTarget by remember { mutableStateOf<WakeTarget?>(null) }
    var fName by remember { mutableStateOf("") }
    var fMac by remember { mutableStateOf("") }
    var fBroadcast by remember { mutableStateOf("") }
    var fIp by remember { mutableStateOf("") }
    var fIface by remember { mutableStateOf("eth0") }
    var fMethod by remember { mutableIntStateOf(0) }
    var formError by remember { mutableStateOf("") }

    fun openEditor(index: Int) {
        val t = if (index >= 0) Store.wakeTargets[index] else WakeTarget("PC", "")
        editIndex = index
        fName = t.name; fMac = t.mac; fBroadcast = t.broadcast
        fIp = t.ip; fIface = t.iface; fMethod = if (t.method == "etherwake") 1 else 0
        formError = ""; showEditor = true
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Wake on LAN", style = MaterialTheme.typography.titleLarge)
        Text("Send a magic packet from the connected Raspberry Pi to wake your PC on the home LAN.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!Store.connected) {
            Text("Connect to the Pi first on the Connect tab.", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
        Button(onClick = { openEditor(-1) }, modifier = Modifier.fillMaxWidth().height(44.dp)) {
            Text("＋ Add target")
        }
        if (Store.wakeTargets.isEmpty()) {
            Text("No targets yet. Add a PC with its MAC address.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Store.wakeTargets.forEachIndexed { index, t ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(t.name, style = MaterialTheme.typography.titleMedium)
                    Text("MAC: ${t.mac}", style = MaterialTheme.typography.labelSmall)
                    Text("Broadcast: ${t.broadcast.ifBlank { "default" }}    IP: ${t.ip.ifBlank { "—" }}",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { confirmTarget = t },
                            enabled = Store.connected && !Store.wakeBusy,
                            modifier = Modifier.weight(1f)) {
                            Text(if (Store.wakeBusy) "Working..." else "⚡ Wake")
                        }
                        OutlinedButton(onClick = { openEditor(index) }, modifier = Modifier.weight(1f)) { Text("Edit") }
                        OutlinedButton(onClick = {
                            Store.wakeTargets.removeAt(index)
                            Store.saveWakeTargets(ctx)
                        }) { Text("Delete") }
                    }
                }
            }
        }
        Text(Store.wakeMsg, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary)
        Divider()
        Text("Prerequisites", style = MaterialTheme.typography.titleSmall)
        Text("• Target PC must use wired Ethernet (Wi-Fi usually cannot wake)\n" +
             "• Enable Wake-on-LAN in BIOS/UEFI and disable deep ErP power saving\n" +
             "• Windows: enable wake in device manager, disable Fast Startup\n" +
             "• Pi and PC must be in the same LAN / broadcast domain\n" +
             "• Install sender: sudo apt install wakeonlan (or etherwake for the alternative method)",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    if (showEditor) {
        AlertDialog(
            onDismissRequest = { showEditor = false },
            title = { Text(if (editIndex >= 0) "Edit target" else "Add target") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(fName, { fName = it }, label = { Text("Name") }, singleLine = true)
                    OutlinedTextField(fMac, { fMac = it }, label = { Text("MAC address (AA:BB:CC:DD:EE:FF)") }, singleLine = true)
                    OutlinedTextField(fBroadcast, { fBroadcast = it }, label = { Text("Broadcast IP (optional, e.g. 192.168.1.255)") }, singleLine = true)
                    OutlinedTextField(fIp, { fIp = it }, label = { Text("PC IP for boot check (optional)") }, singleLine = true)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = fMethod == 0, onClick = { fMethod = 0 })
                        Text("wakeonlan", style = MaterialTheme.typography.bodySmall)
                        RadioButton(selected = fMethod == 1, onClick = { fMethod = 1 })
                        Text("etherwake", style = MaterialTheme.typography.bodySmall)
                    }
                    if (fMethod == 1) {
                        OutlinedTextField(fIface, { fIface = it }, label = { Text("Pi network interface") }, singleLine = true)
                    }
                    if (formError.isNotBlank()) {
                        Text(formError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (fName.isBlank() || !Regex("^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$").matches(fMac)) {
                        formError = "Name and a valid MAC address are required"
                    } else {
                        val t = WakeTarget(fName.trim(), fMac.trim(), fBroadcast.trim(), fIp.trim(),
                            fIface.trim().ifBlank { "eth0" }, if (fMethod == 0) "wakeonlan" else "etherwake")
                        if (editIndex >= 0) Store.wakeTargets[editIndex] = t else Store.wakeTargets.add(t)
                        Store.saveWakeTargets(ctx)
                        showEditor = false
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showEditor = false }) { Text("Cancel") } }
        )
    }

    confirmTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmTarget = null },
            title = { Text("Wake ${target.name}?") },
            text = { Text("A magic packet will be sent from the Raspberry Pi to ${target.mac}.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmTarget = null
                    try { Store.wake(target) } catch (e: Exception) { Store.wakeMsg = "Wake failed: ${e.message}" }
                }) { Text("Wake") }
            },
            dismissButton = { TextButton(onClick = { confirmTarget = null }) { Text("Cancel") } }
        )
    }
}

@Composable
fun SettingsTab() {
    val ctx = LocalContext.current
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.titleLarge)
        Text("Poll interval: ${Store.interval.toInt()} s", style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = Store.interval,
            onValueChange = {
                Store.interval = it
                // 立即持久化，重启后不再回退到默认 2 秒
                ctx.getSharedPreferences("config", android.content.Context.MODE_PRIVATE).edit()
                    .putFloat("interval", it).apply()
            },
            valueRange = 1f..10f, steps = 8
        )
        Text("Shorter interval = fresher data but more SSH traffic and battery drain",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(onClick = { Store.clearCharts() }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text("Clear chart data")
        }
        Spacer(Modifier.height(8.dp))
        Text("About", style = MaterialTheme.typography.titleSmall)
        Text(
            "Pi Butler v1.0.0 (Kotlin + Compose)\n" +
            "Monitor your Raspberry Pi over SSH: temperature, load, memory, power.\n" +
            "Native Android UI. Host supports domain names and custom ports.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
