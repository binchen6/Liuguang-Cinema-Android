package cn.liuguang.cinema.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.*

@Composable
internal fun DriveCopyManagerForm(model: CinemaModel, account: Account, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val ledger = remember(model.store) { VaultCopyReceiptLedger(model.store) }
    var rows by remember(account.id) { mutableStateOf<List<ManagedDriveCopy>?>(null) }
    var loading by remember(account.id) { mutableStateOf(false) }
    var error by remember(account.id) { mutableStateOf("") }
    var notice by remember(account.id) { mutableStateOf("") }
    var noticeOk by remember(account.id) { mutableStateOf(true) }
    var confirmTarget by remember(account.id) { mutableStateOf<ManagedDriveCopy?>(null) }
    var deletingId by remember(account.id) { mutableStateOf("") }
    var reloadKey by remember(account.id) { mutableIntStateOf(0) }
    var job by remember(account.id) { mutableStateOf<Job?>(null) }

    fun currentSession(): Boolean = Account.read(model.store).any {
        it.id == account.id && it.type == account.type && it.sameIdentityAs(account)
    }
    fun currentlyPlaying(target: ManagedDriveCopy): Boolean =
        isDriveFilePlaying(model.playback, account, target) ||
            isDriveFilePlaying(PlaybackService.instance.value?.current, account, target)
    fun cleaner() = DriveCopyCleaner(account, ledger, current = ::currentSession,
        resolveAccount = { AliSession.active(it, model.store) },
        isPlaying = ::currentlyPlaying)

    fun close() {
        if (deletingId.isNotBlank()) model.alert("已停止等待删除结果；可在个人网盘核对结果，未确认成功不会清理转存记录")
        job?.cancel()
        confirmTarget = null
        onDismiss()
    }

    LaunchedEffect(account.id, account.secret, account.userId, reloadKey) {
        loading = true
        error = ""
        try {
            val fresh = withContext(Dispatchers.IO) { cleaner().list() }
            if (currentSession()) rows = fresh
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            if (currentSession()) error = ex.forUser()
        } finally {
            if (isActive) loading = false
        }
    }

    Form("已转存的视频文件", ::close) {
        Text("仅核对当前账号「${account.name}」个人网盘的「流光影院」目录，优先匹配本机转存记录。删除会将个人副本移入网盘回收站，不影响分享方文件；正在播放的文件已保护。",
            style = typography.bodySmall, color = palette.onSurfaceVariant)

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(rows?.let { "${it.size} 个可核对文件" } ?: "正在核对个人目录", Modifier.weight(1f),
                style = typography.titleSmall, color = palette.onSurface)
            Action("刷新", Icons.Outlined.Refresh, primary = false,
                enabled = !loading && deletingId.isBlank()) { reloadKey++ }
        }

        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (notice.isNotBlank()) {
            Text(notice, style = typography.bodyMedium,
                color = if (noticeOk) LocalPositive.current else palette.error)
        }
        if (error.isNotBlank()) {
            Hint(error, "重新核对") { reloadKey++ }
        }

        val list = rows
        if (list != null && list.isEmpty() && !loading && error.isBlank()) {
            Text("当前个人网盘的「流光影院」目录中没有可管理的已转存媒体文件。",
                style = typography.bodyMedium, color = palette.onSurfaceVariant)
        }
        if (list != null && list.isNotEmpty()) {
            Panel {
                list.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 8.dp),
                        color = palette.outlineVariant.copy(.45f))
                    val playing = item.playing || currentlyPlaying(item)
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(item.file.name, style = typography.titleSmall, fontWeight = FontWeight.SemiBold,
                                color = palette.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(buildList {
                                add(formatBytes(item.file.size))
                                add(item.location)
                                add(if (item.recorded) "已匹配转存记录" else "个人目录核对")
                            }.joinToString(" · "), style = typography.bodySmall, color = palette.onSurfaceVariant)
                            Text("编号 ${item.fileId}", style = typography.labelSmall,
                                color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (playing) Text("正在播放 · 已保护，停止播放后才能删除", style = typography.labelSmall,
                                color = LocalPositive.current)
                            if (deletingId == item.fileId) Text("正在删除并核对网盘结果…", style = typography.labelSmall,
                                color = palette.secondary)
                        }
                        TextButton(onClick = {
                            if (currentlyPlaying(item)) {
                                noticeOk = false
                                notice = "「${item.file.name}」正在播放，未执行删除。请先停止播放。"
                            } else {
                                notice = ""
                                confirmTarget = item
                            }
                        }, enabled = !playing && deletingId.isBlank() && !loading,
                            modifier = Modifier.focusRing()) {
                            Text("删除", color = if (playing || deletingId.isNotBlank()) palette.onSurfaceVariant else palette.error)
                        }
                    }
                }
            }
        }
    }

    confirmTarget?.let { target ->
        val playing = currentlyPlaying(target)
        Confirm("删除个人网盘中的这个文件？",
            "账号：${account.name}（${account.type.label}）\n" +
                "位置：个人网盘 ${target.location}\n" +
                "文件名：${target.file.name}\n" +
                "大小：${formatBytes(target.file.size)}\n" +
                "文件编号：${target.fileId}\n\n" +
                "文件将移入个人网盘回收站，不会操作分享方原文件。仅确认远端删除成功后才清除对应转存记录；失败会保留记录。" +
                if (playing) "\n\n注意：该文件当前正在播放，本次不会删除；请先停止播放。" else "",
            approve = "确认删除",
            dismiss = { confirmTarget = null },
            destructive = true) {
            confirmTarget = null
            if (deletingId.isNotBlank() || playing) {
                noticeOk = false
                notice = if (playing) "该文件正在播放，未执行删除，转存记录已保留。"
                    else "已有删除任务进行中，请稍候。"
            } else {
                notice = ""
                deletingId = target.fileId
                job = scope.launch {
                    try {
                        val removed = withContext(Dispatchers.IO) { cleaner().delete(target) }
                        if (currentSession()) {
                            rows = rows?.filterNot { it.fileId == target.fileId && it.driveId == target.driveId }
                            noticeOk = true
                            notice = "已删除「${target.file.name}」并移入网盘回收站" +
                                (if (removed > 0) "，已清理 $removed 条本地转存记录。" else "（无匹配本地转存记录需清理）。")
                            model.alert("已删除个人网盘文件「${target.file.name}」")
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        if (currentSession()) {
                            noticeOk = false
                            notice = "未删除「${target.file.name}」：${ex.forUser()}。本地转存记录已保留。"
                        }
                    } finally {
                        if (isActive) deletingId = ""
                    }
                }
            }
        }
    }
}
