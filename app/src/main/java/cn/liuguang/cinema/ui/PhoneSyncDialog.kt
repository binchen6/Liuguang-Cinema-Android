package cn.liuguang.cinema.ui

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.ScanContract
import kotlinx.coroutines.*
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

private fun phoneSyncFailureText(error: Throwable): String = when (error) {
    is CancellationException -> "已取消本次同步"
    is SocketTimeoutException, is InterruptedIOException -> "同步超时，请确认两台手机在同一 Wi-Fi 且屏幕保持常亮后重试"
    is SSLException -> "证书或加密连接校验失败，请扫描对方刚生成的新二维码"
    is ConnectException -> "无法连接对方手机，请确认两台设备在同一局域网且对方二维码仍在有效期内"
    is SecurityException -> error.message ?: "手机双向认证未通过"
    is UserProblem -> error.message ?: "同步未完成"
    is IOException -> "网络连接中断；已合并的数据不会丢失，可重新配对继续合并"
    else -> "同步未完成（${error.javaClass.simpleName}），可重新配对后重试"
}

private fun PhoneSyncReport.summary(): String {
    val head = if (deferred > 0) "数据已合并（$deferred 项待补齐）" else "已同步"
    return "$head：本机新增/更新 $applied 项" +
        (if (sent > 0) "，发送 $sent 条" else "") +
        (if (received > 0) "，接收 $received 条" else "") +
        (if (deferred > 0) "。待补齐项可稍后重试或手动导入对应公开仓库" else "")
}

private tailrec fun Context.mainActivity(): MainActivity? = when (this) {
    is MainActivity -> this
    is ContextWrapper -> baseContext.mainActivity()
    else -> null
}

@Composable internal fun PhoneSyncDialog(model: CinemaModel, dismiss: () -> Unit) {
    val context = LocalContext.current
    val contextScope = rememberCoroutineScope()
    val manager = remember { PhoneSyncSessionManager() }
    val backend = remember { VaultPhoneSyncBackend(model.store, model.catalog) }
    val cursors = remember { vaultPhoneSyncCursors(model.store) }
    val activeSid = remember { AtomicReference<String>("") }
    val clipboard = LocalClipboardManager.current

    var role by remember { mutableStateOf(PhoneSyncRole.HOST) }
    var include by remember { mutableIntStateOf(ALL) }
    var directionMode by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var hostInvite by remember { mutableStateOf<PhoneSyncInvite?>(null) }
    var guestInvite by remember { mutableStateOf<PhoneSyncInvite?>(null) }
    var pasted by remember { mutableStateOf("") }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var lanHosts by remember { mutableStateOf(PhoneSyncTls.lanAddresses()) }
    var hostIndex by remember { mutableIntStateOf(0) }
    var nowTick by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var hostHandle by remember { mutableStateOf<PhoneSyncHostHandle?>(null) }
    var guestJob by remember { mutableStateOf<Job?>(null) }
    var promotableRepos by remember { mutableStateOf<List<Repository>>(emptyList()) }

    fun stopResources() {
        activeSid.set("")
        manager.cancel()
        hostHandle?.close()
        hostHandle = null
        guestJob?.cancel()
        guestJob = null
    }

    fun cancelCurrent(message: String = "已取消本次配对") {
        stopResources()
        busy = false
        hostInvite = null
        qrBitmap = null
        promotableRepos = emptyList()
        status = message
        error = ""
    }

    DisposableEffect(Unit) {
        val activity = context.mainActivity()
        val window = activity?.window
        activity?.phoneSyncKeepScreenOn = true
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.phoneSyncKeepScreenOn = false
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            stopResources()
        }
    }

    LaunchedEffect(hostInvite?.uri()) {
        val uri = hostInvite?.uri()
        qrBitmap = if (uri == null) null else withContext(Dispatchers.Default) {
            runCatching { BarcodeEncoderHolder.encode(uri) }.getOrNull()
        }
    }

    LaunchedEffect(hostInvite?.sid, guestInvite?.sid, busy) {
        if (hostInvite == null && guestInvite == null) return@LaunchedEffect
        while (isActive) {
            nowTick = System.currentTimeMillis()
            delay(1_000)
        }
    }

    fun reviewGuestInput(raw: String) {
        try {
            val parsed = PhoneSyncInvite.parse(raw)
            guestInvite = parsed
            pasted = raw.trim()
            error = ""
            status = "已读取「${parsed.name}」的配对信息，核对下方 6 位核对码后开始"
        } catch (e: Exception) {
            guestInvite = null
            error = phoneSyncFailureText(e)
        }
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let(::reviewGuestInput)
    }
    val camera = rememberCameraAccess()
    val scanOrigin = rememberScanAnchor()
    val lanAllowed = localAccess("手机之间通过局域网进行一次性加密同步，需要本地网络权限。")
    val privateMode = model.store.flag("private")

    fun localDirection() = when (directionMode) {
        0 -> PhoneSyncDirection.BOTH
        1 -> PhoneSyncDirection.forLocal(role, localSends = true, localReceives = false)
        else -> PhoneSyncDirection.forLocal(role, localSends = false, localReceives = true)
    }

    fun beginHost() {
        val address = lanHosts.getOrNull(hostIndex.coerceIn(0, (lanHosts.size - 1).coerceAtLeast(0)))
        if (address == null) { error = "未检测到局域网 IPv4 地址，请连接 Wi-Fi 后点「刷新网卡」"; return }
        if (include == 0) { error = "请至少选择一类要同步的数据"; return }
        if (privateMode) { error = "请先退出隐私模式再进行手机同步"; return }
        stopResources()
        val options = PhoneSyncOptions(include, localDirection())
        val sidRef = AtomicReference<String>("")
        busy = true
        error = ""
        status = "正在生成一次性证书并开启局域网加密监听…"
        val job = contextScope.launch {
            try {
                val handle = withContext(Dispatchers.IO) {
                    startPhoneSyncHost(
                        scope = contextScope, options = options, deviceName = android.os.Build.MODEL,
                        advertiseHost = address, backend = backend, manager = manager, cursors = cursors,
                        bindHost = "0.0.0.0", port = 0, candidateHosts = lanHosts.filter { it != address },
                        onProgress = { progress ->
                            contextScope.launch(Dispatchers.Main) {
                                val sid = sidRef.get()
                                if (sid.isNotEmpty() && activeSid.get() == sid) status = progress
                            }
                        },
                        onFinished = { report, failure ->
                            contextScope.launch(Dispatchers.Main) {
                                val sid = sidRef.get()
                                if (sid.isNotEmpty() && activeSid.get() == sid) {
                                    busy = false
                                    hostInvite = null
                                    qrBitmap = null
                                    activeSid.set("")
                                    hostHandle = null
                                    if (report != null && failure == null) {
                                        model.reloadPreferences()
                                        promotableRepos = backend.importedRepositories().filter { it.fromPeer }
                                        status = (if (report.deferred > 0) "部分完成 · " else "同步完成 · ") + report.summary()
                                        model.alert(status)
                                    } else if (failure is CancellationException) {
                                        status = "已取消本次同步"
                                        error = ""
                                    } else {
                                        status = "本次同步未完成"
                                        error = phoneSyncFailureText(failure ?: UserProblem("同步未完成"))
                                    }
                                }
                            }
                        }
                    )
                }
                if (activeSid.get() == "" && busy) {
                    hostHandle = handle
                    hostInvite = handle.invite
                    sidRef.set(handle.invite.sid)
                    activeSid.set(handle.invite.sid)
                    status = "二维码已就绪，有效期内等待配对或断线重连"
                } else {
                    handle.close()
                }
            } catch (e: CancellationException) {
                if (busy) { busy = false; status = "已取消本次配对" }
            } catch (e: Exception) {
                busy = false
                status = "未能开启配对监听"
                error = phoneSyncFailureText(e)
            }
        }
        job.invokeOnCompletion { if (job.isCancelled) stopResources() }
    }

    fun beginGuest(invite: PhoneSyncInvite) {
        if (privateMode) { error = "请先退出隐私模式再进行手机同步"; return }
        if (invite.expiresAt + PHONE_SYNC_CLOCK_TOLERANCE_MS <= System.currentTimeMillis()) {
            error = "二维码已过期，请让对方重新生成"; return
        }
        stopResources()
        val options = PhoneSyncOptions(include, localDirection())
        busy = true
        error = ""
        status = "正在连接 ${invite.host}:${invite.port} 并验证证书…"
        val sid = invite.sid
        val job = contextScope.launch(Dispatchers.IO) {
            val timing = PhoneSyncTiming()
            val initialWindow = PhoneSyncTiming.MAX_INVITE_TTL_MS + PHONE_SYNC_CLOCK_TOLERANCE_MS + timing.sessionWindowMs
            val guard = manager.start(sid, System.currentTimeMillis() + initialWindow)
            guard.boundRemaining(initialWindow)
            try {
                val report = PhoneSyncWire.runGuest(invite, options, android.os.Build.MODEL, backend, guard, cursors,
                    onProgress = { progress ->
                        contextScope.launch(Dispatchers.Main) {
                            if (activeSid.get() == sid && guard.isOpen()) status = progress
                        }
                    })
                withContext(Dispatchers.Main) {
                    if (activeSid.get() == sid) {
                        activeSid.set("")
                        busy = false
                        guestInvite = null
                        model.reloadPreferences()
                        promotableRepos = backend.importedRepositories().filter { it.fromPeer }
                        status = (if (report.deferred > 0) "部分完成 · " else "同步完成 · ") + report.summary()
                        model.alert(status)
                    }
                }
            } catch (e: CancellationException) {
                withContext(Dispatchers.Main) {
                    if (activeSid.get() == sid) { busy = false; status = "已取消本次同步" }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (activeSid.get() == sid) {
                        busy = false
                        status = "本次同步未完成"
                        error = phoneSyncFailureText(e)
                    }
                }
            } finally {
                manager.finish(guard)
            }
        }
        guestJob = job
    }

    fun switchRole(next: PhoneSyncRole) {
        if (next == role) return
        cancelCurrent("已切换角色，请重新发起配对")
        role = next
        guestInvite = null
    }

    val activePreview = if (role == PhoneSyncRole.HOST) hostInvite else guestInvite
    val remainingSeconds = activePreview?.let { ((it.expiresAt - nowTick).coerceAtLeast(0L)) / 1_000L } ?: 0L

    Form(if (role == PhoneSyncRole.HOST) "手机互传 · 本机出示二维码" else "手机互传 · 扫码或粘贴配对",
        dismiss = { cancelCurrent(""); dismiss() }) {
        Text("两台 Android 手机通过局域网 TLS 加密与一次性密钥双向认证直接合并数据；使用独立的 phonesync 会话与游标，不修改电脑联动的配对、开关或方向。账号、密钥、组件代码和本机文件不会发送。",
            style = typography.bodySmall, color = palette.onSurfaceVariant)

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            FilterChip(selected = role == PhoneSyncRole.HOST, enabled = !busy,
                onClick = { switchRole(PhoneSyncRole.HOST) }, label = { Text("本机出示二维码") })
            FilterChip(selected = role == PhoneSyncRole.GUEST, enabled = !busy,
                onClick = { switchRole(PhoneSyncRole.GUEST) }, label = { Text("扫码 / 粘贴") })
        }

        Panel {
            Toggle("个性偏好", "仅限安全白名单内的外观与播放偏好", include and PREFERENCES != 0) {
                if (!busy) include = if (include and PREFERENCES != 0) include xor PREFERENCES else include or PREFERENCES
            }
            Toggle("观看进度", "排除隐私与凭据相关内容，最多 300 条，较新时间优先", include and HISTORY != 0) {
                if (!busy) include = if (include and HISTORY != 0) include xor HISTORY else include or HISTORY
            }
            Toggle("我的收藏", "按站点标识合并，保留已有收藏", include and FAVORITES != 0) {
                if (!busy) include = if (include and FAVORITES != 0) include xor FAVORITES else include or FAVORITES
            }
            Toggle("公开订阅仓库", "不含带 token 或本机地址的订阅；接收端需联网获取尚未导入的公开仓库", include and REPOS != 0) {
                if (!busy) include = if (include and REPOS != 0) include xor REPOS else include or REPOS
            }
        }

        Text("方向偏好（两端取交集；若方向互斥则不会写入任何数据）", style = typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            FilterChip(selected = directionMode == 0, enabled = !busy, onClick = { directionMode = 0 },
                label = { Text("双向同步") })
            FilterChip(selected = directionMode == 1, enabled = !busy, onClick = { directionMode = 1 },
                label = { Text("本机 → 对方") })
            FilterChip(selected = directionMode == 2, enabled = !busy, onClick = { directionMode = 2 },
                label = { Text("对方 → 本机") })
        }

        if (privateMode) {
            Text("当前处于隐私模式，已暂停一切本地数据同步。退出隐私模式后可发起配对。",
                style = typography.bodySmall, color = palette.error)
        }

        if (role == PhoneSyncRole.HOST) {
            if (!lanAllowed) {
                // localAccess 已渲染权限申请入口。
            }
            if (hostInvite == null) {
                Text("1. 两台手机连接同一个 Wi-Fi。2. 点下方按钮生成一次性二维码。3. 用另一台手机「扫码 / 粘贴」扫描。",
                    style = typography.bodyMedium, color = palette.onSurfaceVariant)
                Text(if (lanHosts.isEmpty()) "未检测到局域网 IPv4 地址" else "本机局域网地址：${lanHosts.joinToString("  ·  ")}",
                    style = typography.bodySmall, color = palette.onSurfaceVariant)
                if (lanHosts.size > 1) {
                    TextButton(onClick = { hostIndex = (hostIndex + 1) % lanHosts.size; if (!busy) lanHosts = PhoneSyncTls.lanAddresses() }) {
                        Text("切换用于二维码的网卡（当前 ${lanHosts.getOrNull(hostIndex).orEmpty()}）", color = palette.secondary)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(onClick = { lanHosts = PhoneSyncTls.lanAddresses(); hostIndex = 0 }, enabled = !busy) {
                        Text("刷新网卡", color = palette.secondary)
                    }
                }
                Action("生成二维码并开始等待配对", Icons.Outlined.QrCode2, primary = true,
                    enabled = lanAllowed && !busy && !privateMode && include != 0 && lanHosts.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()) { beginHost() }
            } else {
                val invite = hostInvite!!
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(232.dp).clip(RoundedCornerShape(18.dp)).background(Color.White).padding(12.dp),
                        contentAlignment = Alignment.Center) {
                        qrBitmap?.let { Image(it.asImageBitmap(), "手机一次性同步二维码", Modifier.fillMaxSize()) }
                            ?: CircularProgressIndicator()
                    }
                    Text("6 位核对码：${invite.sas.take(3)} ${invite.sas.takeLast(3)}", style = typography.titleMedium)
                    Text("地址 ${invite.host}:${invite.port} · 有效期剩余 ${remainingSeconds} 秒 · 有效期内可重连",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Action("复制链接给对方粘贴", Icons.Outlined.ContentCopy, enabled = !busy) {
                            clipboard.setText(AnnotatedString(invite.uri()))
                            model.alert("一次性配对链接已复制，对方可在「扫码 / 粘贴」中粘贴")
                        }
                        Action("取消配对", Icons.Outlined.Close, enabled = true) { cancelCurrent("已取消本次配对，二维码立即失效") }
                    }
                }
            }
        } else {
            val invite = guestInvite
            if (invite == null) {
                Action("打开相机扫描二维码", Icons.Outlined.QrCodeScanner, primary = true,
                    enabled = !busy && lanAllowed, modifier = Modifier.fillMaxWidth()) {
                    camera {
                        runCatching { scanner.openScanner("扫描对方手机的同步二维码", scanOrigin) }
                            .onFailure { model.alert("未能打开相机，可直接粘贴对方复制的配对链接") }
                    }
                }
                Field("或粘贴对方发来的配对链接", pasted, lines = 3, limit = 768) { pasted = it; error = "" }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Action("解析配对链接", Icons.Outlined.Link, enabled = !busy && pasted.isNotBlank()) {
                        reviewGuestInput(pasted)
                    }
                    TextButton(onClick = { pasted = ""; guestInvite = null; error = "" }, enabled = !busy) {
                        Text("清空", color = palette.secondary)
                    }
                }
            } else {
                val expired = invite.isExpired(nowTick)
                Panel(Modifier.padding(12.dp)) {
                    Text("对方设备：${invite.name}", style = typography.titleMedium)
                    Text("连接地址：${invite.host}:${invite.port} · 剩余 ${remainingSeconds} 秒")
                    Text("6 位核对码：${invite.sas.take(3)} ${invite.sas.takeLast(3)}（请与对方屏幕核对）",
                        style = typography.bodyMedium, color = palette.primary)
                    if (expired) Text("该二维码已过期，请让对方重新生成", color = palette.error, style = typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    Action("确认核对无误并开始加密同步", Icons.Outlined.Sync, primary = true,
                        enabled = lanAllowed && !busy && !expired && !privateMode && include != 0,
                        modifier = Modifier.fillMaxWidth()) { beginGuest(invite) }
                    TextButton(onClick = { guestInvite = null; status = "" }, enabled = !busy) {
                        Text("放弃此配对码", color = palette.secondary)
                    }
                }
            }
        }

        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            if (role == PhoneSyncRole.GUEST || hostInvite == null) {
                TextButton(onClick = { cancelCurrent("已取消本次同步") }) { Text("取消", color = palette.secondary) }
            }
        }
        if (status.isNotEmpty()) Text(status, style = typography.bodyMedium)
        if (promotableRepos.isNotEmpty()) {
            Action("将本次同步仓库转为本机并启用（${promotableRepos.size} 个）", Icons.Outlined.CheckCircle,
                primary = true, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                val targets = promotableRepos
                model.promoteSyncedRepositories(targets) { promoted ->
                    val doneOrigins = promoted.mapTo(mutableSetOf()) { it.origin }
                    promotableRepos = promotableRepos.filter { it.origin !in doneOrigins }
                }
            }
            Text("转换后目录组件可自动启用并立即加载片源；转换会更新本地目录共享状态。",
                style = typography.bodySmall, color = palette.onSurfaceVariant)
        }
        if (error.isNotEmpty()) Text(error, style = typography.bodySmall, color = palette.error)
    }
}

private object BarcodeEncoderHolder {
    fun encode(content: String): Bitmap =
        com.journeyapps.barcodescanner.BarcodeEncoder().encodeBitmap(content, BarcodeFormat.QR_CODE, 520, 520)
}
