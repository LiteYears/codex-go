package ai.sol.next.swarm

import ai.sol.next.SolNextApp
import ai.sol.next.core.swarm.*
import ai.sol.next.i18n.solTr
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun SwarmWorkspace(app: SolNextApp, initial: String, close: () -> Unit, handoff: (String,String) -> Unit) {
    val team = remember(app) { SwarmController.bind(app) }
    val running by team.running.collectAsState()
    val snapshot by team.work.collectAsState()
    val notice by team.notice.collectAsState()
    val ready by team.ready.collectAsState()
    val paused by team.paused.collectAsState()
    val phone by team.phoneTurn.collectAsState()
    val work = snapshot
    val busy by team.busy.collectAsState()
    var raw by remember { mutableStateOf<String?>(initial.takeIf { it.isNotBlank() }) }
    var budget by remember { mutableStateOf<Limits?>(null) }
    val limits = budget ?: work?.limits ?: Limits()
    val text = raw ?: work?.input.orEmpty()
    val changed = work == null || text.trim() != work.input || limits != work.limits
    val history by team.history.collectAsState()
    var browsing by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    Dialog(onDismissRequest=close, properties=DialogProperties(usePlatformDefaultWidth=false)) {
        if (clearing && work != null) {
            AlertDialog(onDismissRequest={clearing=false}, title={Text(solTr("清空当前分工？", "Clear current plan?"))},
                text={Text(solTr("将删除此会话的协作记录。原会话和已归档的成果保留。", "Removes collaboration records for this chat. The original chat and archived results are kept."))},
                confirmButton={TextButton(onClick={ clearing=false; raw=""; budget=null; team.clear(work) }){Text(solTr("清空", "Clear"))}},
                dismissButton={TextButton(onClick={clearing=false}){Text(solTr("取消", "Cancel"))}})
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal=18.dp)) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    Text(solTr("协作工作区", "Team workspace"),style=MaterialTheme.typography.headlineSmall)
                    TextButton(onClick=close) { Text(if(running) solTr("回到会话", "Back to chat") else solTr("关闭", "Close")) }
                }
                if (notice.isNotBlank()) Text(solTr(notice),color=MaterialTheme.colorScheme.primary)
                if (!ready && !busy) TextButton(onClick={team.load()}) { Text(solTr("重新读取", "Reload")) }
                if (work != null) {
                    Text(solTr("v${work.revision}   ·   已核验 ${work.verified} / ${work.rows.size}   ·   执行中 ${work.active}", "v${work.revision}   ·   Verified ${work.verified} / ${work.rows.size}   ·   Running ${work.active}"))
                    LinearProgressIndicator(progress={ work.verified.toFloat()/work.rows.size },modifier=Modifier.fillMaxWidth())
                    if (running) Row {
                        OutlinedButton(onClick={ team.pause(!paused) }) { Text(if(paused) solTr("继续", "Resume") else solTr("暂停", "Pause")) }
                        TextButton(onClick={team.stop()}) { Text(solTr("停止", "Stop")) }
                        if(phone!=null) TextButton(onClick=close) { Text(solTr("查看手机任务", "View phone task")) }
                    }
                }
                LazyColumn(verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(vertical=14.dp)) {
                    item {
                        OutlinedTextField(text,{raw=it},Modifier.fillMaxWidth(),enabled=!busy,
                            label={Text(solTr("目标或任务清单", "Goal or task list"))},minLines=3,maxLines=7,
                            placeholder={Text(solTr("每行一项，例如：\n计算：120 × 3\n计算：80 + 5\n合计", "One item per line, e.g.:\nCalc: 120 × 3\nCalc: 80 + 5\nTotal"))})
                        Text(solTr("并发上限 ${limits.workers}   ·   模型步骤预算 ${limits.requests} 次", "Max parallel ${limits.workers}   ·   Model step budget ${limits.requests}"),style=MaterialTheme.typography.bodyMedium)
                        Slider(limits.workers.toFloat(),{budget=limits.copy(workers=it.toInt())},enabled=!busy,valueRange=1f..8f,steps=6)
                        Row {
                            listOf(0,6,32,128,256).forEach { n ->
                                TextButton(enabled=!busy,onClick={budget=limits.copy(requests=n)}) { Text("$n") }
                            }
                        }
                        Text(solTr("单次模型输出上限 ${limits.outputTokens} token", "Max output per step ${limits.outputTokens} tokens"),style=MaterialTheme.typography.bodySmall)
                        Slider(limits.outputTokens.toFloat(),{budget=limits.copy(outputTokens=it.toInt().coerceIn(256,4096))},
                            enabled=!busy,valueRange=256f..4096f,steps=14)
                        if (changed) Button(enabled=!busy && text.isNotBlank() && ready,onClick={team.plan(work,text,limits)}) {
                            Text(if(work==null) solTr("预览分工", "Preview plan") else solTr("更新分工", "Update plan"))
                        }
                        if (work!=null && changed) TextButton(enabled=!busy,onClick={raw=null;budget=null}) { Text(solTr("返回当前计划", "Back to current plan")) }
                        if (work==null) TextButton(enabled=!busy,onClick={raw="计算：120 × 3\n计算：80 + 5\n合计"}) { Text(solTr("试试离线合计", "Try offline sum")) }
                    }
                    if (history.isNotEmpty() && !busy) {
                        item {
                            TextButton(onClick={browsing=!browsing}) { Text(if(browsing) solTr("收起历史方案", "Hide history") else solTr("从历史方案分支", "Branch from history")) }
                            if (browsing) Text(solTr("选择后只填入草稿。更新时只沿用当前版本中步骤和依赖均未改变的结果。", "Selection only fills the draft. Updates reuse results only for unchanged steps and dependencies."))
                        }
                        if(browsing) items(history) { previous ->
                            OutlinedButton(onClick={raw=previous;browsing=false},modifier=Modifier.fillMaxWidth()) {
                                Text(previous.take(160),maxLines=3)
                            }
                        }
                    }
                    if (work!=null && !changed) {
                        if (!busy && !work.complete) item {
                            if(work.modelCount>0) Text(solTr("模型步骤已预留 ${work.reserved} / ${limits.requests} 次，还需 ${work.requiredCalls} 次。任务和引用的前置结果会发送给所选模型。", "Model steps reserved: ${work.reserved} / ${limits.requests} (${work.requiredCalls} more needed). Tasks and referenced prior results are sent to the selected model."))
                            if(work.rows.any { it.task.role==Role.PHONE }) Text(solTr("手机任务使用 Sol 会话，可能另有模型用量。请回到会话选择屏幕并处理确认。", "Phone tasks use the Sol chat and may consume extra model usage. Return to chat to select a screen and approve."))
                            if (work.canRun) Button(onClick={team.start(work)}) { Text(solTr("确认分工并执行就绪任务", "Confirm plan & run ready tasks")) }
                            else Text(solTr("请先核对下方结果或处理未完成项。", "Please review results below or resolve unfinished items first."))
                        }
                        items(work.rows,key={it.task.id}) { row ->
                            val task = row.task
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                    Text("#${task.id}  ${solTr(task.role.title)}  ·  ${solTr(row.phase.title)}",style=MaterialTheme.typography.titleMedium)
                                    Text(task.instruction)
                                    if(task.after.isNotEmpty()) Text(solTr("依赖", "Depends on") + " " + task.after.joinToString { "#$it" })
                                    if(row.source.isNotBlank()) Text(row.source + " · " + java.util.Date(row.at),style=MaterialTheme.typography.bodySmall)
                                    if(task.role.model && row.attempts>0) Text(solTr("尝试 ${row.attempts} 次 · 本次 token ", "Attempts: ${row.attempts} · Tokens: ") + (row.tokens?.toString() ?: solTr("未知", "unknown")))
                                    if(row.result.isNotBlank()) SelectionContainer { Text(row.result) }
                                    if(row.note.isNotBlank()) Text(solTr(row.note))
                                    if(!busy && row.phase==Phase.FAILED) TextButton(onClick={team.retry(work,task.id)}) { Text(solTr("重新加入计划", "Re-add to plan")) }
                                    if(!busy && row.phase==Phase.UNKNOWN) TextButton(onClick=close) { Text(solTr("回原会话核实", "Verify in chat")) }
                                    if(!busy && row.phase==Phase.REVIEW) Row {
                                        Button(onClick={team.review(work,task.id,true)}) { Text(solTr("核对通过", "Approve")) }
                                        TextButton(onClick={team.review(work,task.id,false)}) { Text(solTr("退回", "Reject")) }
                                    }
                                }
                            }
                        }
                        if(work.complete && !busy) item {
                            if(!work.delivered) Button(enabled=!work.archiving,onClick={team.archive(work)}) { Text(if(work.archiving) solTr("请至成果中心核对", "Check Results Center") else solTr("确认并归档", "Confirm & archive")) }
                            else {
                                Text(solTr("已归档 · ", "Archived · ") + work.archive)
                                val report=work.report()
                                Row {
                                    TextButton(onClick={handoff("chat",report)}) { Text(solTr("带回对话", "Send to chat")) }
                                    if(ai.sol.next.dsh.hasLocalHost) TextButton(onClick={handoff("dsh",report)}) { Text(solTr("交给 DSH Go", "Send to DSH Go")) }
                                }
                                Row {
                                    TextButton(onClick={handoff("codex",report)}) { Text("${ai.sol.next.agentDisplayName} " + solTr("规划", "Plan")) }
                                    TextButton(onClick={handoff("workbench",report)}) { Text(solTr("电脑工作台", "Desktop workbench")) }
                                }
                            }
                        }
                        if(!busy) item { TextButton(onClick={clearing=true}) { Text(solTr("清空当前分工", "Clear current plan")) } }
                    }
                }
            }
        }
    }
}
