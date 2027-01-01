package cn.liuguang.cinema.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.RepoSyncStage
import cn.liuguang.cinema.RepoSyncState

@Composable internal fun RepoSyncPanel(model: CinemaModel, sync: RepoSyncState, modifier: Modifier = Modifier) {
    Panel(modifier.testTag("repo-sync-panel")) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (sync.running) "正在整体同步 ${sync.repoName}" else "仓库同步结果 · ${sync.repoName}",
                style = typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2,
                overflow = TextOverflow.Ellipsis, color = palette.onSurface
            )
            if (sync.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                if (sync.summary.isNotBlank() && sync.finished) sync.summary
                else "站点进度 ${sync.done}/${sync.rows.size} · 成功 ${sync.successCount} · 失败 ${sync.failedCount}" +
                    (if (sync.repoDetail.isNotBlank()) " · ${sync.repoDetail}" else ""),
                style = typography.bodySmall, color = if (sync.finished && sync.failedCount > 0) palette.error
                    else palette.onSurfaceVariant
            )
            if (sync.rows.isNotEmpty()) {
                Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    sync.rows.forEach { row ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(row.name, Modifier.weight(1f), style = typography.bodySmall,
                                color = palette.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(when (row.stage) {
                                RepoSyncStage.Queued -> "等待中"
                                RepoSyncStage.Running -> "同步中"
                                RepoSyncStage.Success -> row.detail.ifBlank { "成功" }
                                RepoSyncStage.Failed -> "失败 · ${row.detail}"
                                RepoSyncStage.Cancelled -> "已取消"
                            }, style = typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = when (row.stage) {
                                    RepoSyncStage.Failed -> palette.error
                                    RepoSyncStage.Success -> LocalPositive.current
                                    else -> palette.onSurfaceVariant
                                }, modifier = Modifier.testTag("repo-sync-site-" + row.stage.name.lowercase()))
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (sync.running)
                    Action("取消同步", Icons.Outlined.Close, modifier = Modifier.testTag("repo-sync-cancel")) {
                        model.cancelRepoSync()
                    }
                else
                    Action("收起状态", Icons.Outlined.Check, primary = true,
                        modifier = Modifier.testTag("repo-sync-dismiss")) { model.dismissRepoSync() }
            }
        }
    }
}
