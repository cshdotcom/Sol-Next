// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.io.File
import kotlinx.coroutines.delay
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.bg.VirtualScreenFeed.Frame

/** A turn-based feedback loop. The rules process has no device interface.
 * Only a unique, observed legal reply advances the position. */
internal class OfflineMatch(
    private val binary:File,
    private val request:OfflineBoardRequest,
    private val cpuFirst:Boolean,
    private val active:()->Boolean,
    private val frame:()->GridImage?,
    private val tap:suspend (OfflineGrid,GridImage,Int)->Boolean,
    private val producer:()->Frame,
    private val outcome:suspend ()->ScreenRead?,
) {
    companion object {
        // Verified positions with no legal reply are terminal even when the
        // result is drawn as a short animation. No assumptions about scoring.
        internal fun terminalByRules(positionObserved: Boolean, legal: Set<String>, plies: Int) =
            positionObserved && plies > 0 && legal.isEmpty()
    }

    private val history=mutableListOf<String>()
    private var issued=0
    private var stage="初始化"
    data class Result(val finished:Boolean,val detail:String)
    private fun result(reason:String,finished:Boolean=false)=Result(finished,
        "离线对局"+(if(finished) "结束" else "暂停，禁止补点或重开")+"。$reason。已核对 ${history.size} 个半回合，已送出 $issued 次单击。记录 "+history.joinToString(" "))
    private fun now()=System.nanoTime()/1_000_000
    private suspend fun waitFrame(ms:Long, accept:(GridImage)->Boolean):GridImage? {
        val deadline=now()+ms
        while (active() && now()<deadline) {
            val f=frame()
            if (f!=null && accept(f)) return f
            delay(48)
        }
        return null
    }
    private suspend fun stable(grid:OfflineGrid,first:GridImage):GridImage? {
        var prior=first
        repeat(9) {
            delay(68)
            if (!active()) return null
            val next=frame() ?: return@repeat
            if (grid.same(prior,next)) return next
            prior=next
        }
        return null
    }
    // A lifting animation can produce a plausible highlight for just one
    // sample. Wait for two agreeing, stationary observations without input.
    private suspend fun selection(grid: OfflineGrid, base: GridImage, source: Int, expected: String): GridImage? {
        var previous: GridImage? = null
        return waitFrame(2300) { current ->
            val valid = grid.selected(base, current, source, expected)
            val prior = previous
            previous = if (valid) current else null
            valid && prior != null && grid.same(prior, current, source)
        }
    }

    /** A title is supplementary evidence only after an observed move. A button,
     * generic outcome word, or a second OCR pass over the same frame cannot end a task. */
    internal class EndSheetProof {
        private class Sample(val page: ScreenRead, val title: UiItem, val last: Frame)
        private var previous: Sample? = null

        private fun UiItem.interactive() = clickable || editable || checkable || scrollable ||
            focused || isPassword || isWebView || visual != null || role !in setOf("txt", "ocr")

        private fun title(page: ScreenRead): UiItem? {
            if (page.translatedRoot || page.displayId <= 0 || page.pkg.isBlank() ||
                page.width <= 0 || page.height <= 0 || page.stateId.isBlank() ||
                page.items.any { it.isPassword || warning.containsMatchIn(compact(it.label + " " + it.hint)) })
                return null
            val t = page.items.singleOrNull { finished.matches(compact(it.label)) } ?: return null
            if (!t.enabled || t.interactive() || t.nx !in 240..760 || t.ny !in 120..810 ||
                t.nl >= t.nr || t.nt >= t.nb || t.nx !in t.nl..t.nr || t.ny !in t.nt..t.nb) return null
            if (page.items.any { it !== t && it.interactive() && it.nl < t.nr && t.nl < it.nr &&
                    it.nt < t.nb && t.nt < it.nb }) return null
            return t
        }

        fun observe(page: ScreenRead?, before: Frame, after: Frame): Boolean {
            val prior = previous
            previous = null
            if (page == null || before.epoch <= 0 || before.atMs <= 0 ||
                after.epoch < before.epoch || after.atMs < before.atMs || !samePixels(before, after)) return false
            val t = title(page) ?: return false
            previous = Sample(page, t, after)
            if (prior == null || before.epoch <= prior.last.epoch || before.atMs <= prior.last.atMs ||
                !samePixels(prior.last, before)) return false
            val old = prior.page
            return old.stateId != page.stateId && old.displayId == page.displayId && old.pkg == page.pkg &&
                old.shellWindowId == page.shellWindowId && old.width == page.width && old.height == page.height &&
                prior.title.copy(id = t.id) == t
        }

        private companion object {
            fun compact(text: String) = text.filterNot(Char::isWhitespace).lowercase().trimEnd('!', '！', '。', '.')
            val finished = Regex("(?:(?:本局|对局|比赛|游戏)(?:已经|已)?结束|(?:game|match)(?:over|hasended|ended))")
            val warning = Regex("网络|连接|重试|断开|重连|错误|失败|超时|异常|登录|付费|支付|充值|验证码|" +
                "network|connect|tryagain|retry|error|fail|timeout|timedout|login|signin|payment|purchase")
            fun samePixels(a: Frame, b: Frame) = a.grid?.size == SkydiveFrameGrid.GRID_SIZE &&
                b.grid?.size == SkydiveFrameGrid.GRID_SIZE && SkydiveFrameGrid.gridDiff(a.grid, b.grid) == 0
        }
    }

    private suspend fun endSheet(): String? {
        if (history.isEmpty()) return null
        val until=now()+3500
        val proof = EndSheetProof()
        while(active() && now()<until) {
            val before = producer()
            val page = outcome()
            if (!active() || now() >= until) return null
            if (proof.observe(page, before, producer())) return "已核实结束提示"
            delay(185)
        }
        return null
    }

    suspend fun play():Result = try {
        OfflineUci(binary,request.variant).use { execute(it) }
    } catch(e:kotlinx.coroutines.CancellationException) {
        throw e
    } catch(e:Exception) {
        result("$stage 无法核实 (${e.javaClass.simpleName})")
    }
    private suspend fun execute(engine:OfflineUci):Result {
        // Stop starting a move early enough to settle any in-flight input.
        val latestStart=now()+255_000L
        val start=GridPosition.parse(engine.start()) ?: return result("未知规则")
        stage="校准"
        val first=waitFrame(2300) { OfflineGrid.fit(it,start,request.firstColor,request.secondColor,cpuFirst)!=null }
            ?: return result("未能确认网格")
        val grid=OfflineGrid.fit(first,start,request.firstColor,request.secondColor,cpuFirst) ?: return result("布局变化")
        var pos=start
        var pending:GridPosition.Move?=null
        while(active() && history.size<256) {
            if (pos.first==cpuFirst) {
                stage="核对回应"
                val legal=engine.legal()
                val until=now()+if(legal.isEmpty()) 2200 else 7200
                var changed=false
                var reply:GridPosition.Move?=null
                while (now()<until && active()) {
                    delay(76)
                    val current=frame() ?: continue
                    val read=grid.read(current) ?: continue
                    if (read==pos.sides) {
                        if (pending!=null && !changed) {
                            val settled=stable(grid,current)
                            if(settled!=null && grid.read(settled)==pos.sides) changed=true
                            if(settled!=null && !changed) {
                                val fast=grid.read(settled)?.let { pos.match(it,legal) }
                                if(fast!=null) { reply=fast;break }
                            }
                        }
                        if (legal.isEmpty() && changed) break
                        continue
                    }
                    val move=pos.match(read,legal) ?: continue
                    val steady=stable(grid,current) ?: continue
                    if (grid.read(steady)!=read) continue
                    reply=move
                    break
                }
                if(!active()) return result("会话或窗口已变化")
                if (pending!=null && (changed || reply!=null)) {
                    history.add(pending.code)
                    pending=null
                }
                if (reply==null) {
                    if (terminalByRules(changed, legal, history.size))
                        return result("已核实终局，对手已无合法走法",true)
                    // A predicted position and a delivered touch are not proof of a move.
                    if (changed) endSheet()?.let { return result(it,true) }
                    return result(if(changed) "已落子，未确认对手回应或终局" else "未确认盘面变化或终局")
                }
                val expected=pos.after(reply)
                pos=GridPosition.parse(engine.advance(reply.code)) ?: return result("回应无法确认")
                if (pos.sides!=expected) return result("复合着法未验证")
                history.add(reply.code)
                if(pos.first==cpuFirst) return result("回合未切换")
            }
            if (history.size>=256 || now()>=latestStart || !active())
                return result("已核实当前局面，达到操作边界")
            stage="确认己方"
            val code=engine.best()
            if (code==null) {
                // Reaching our turn requires a unique, stationary legal reply.
                if (active() && terminalByRules(history.isNotEmpty(), engine.legal(), history.size))
                    return result("已核实终局，己方已无合法走法",true)
                delay(800)
                val end=if(active()) endSheet() else null
                return if (end!=null) result(end,true) else result("无可用走法，待核实结果")
            }
            val move=pos.move(code) ?: return result("走法需要额外选择")
            val next=GridPosition.parse(engine.advance(code)) ?: return result("着法无法核实")
            if(next.first==pos.first || pos.after(move)!=next.sides) return result("复合着法未验证")
            val live=waitFrame(1800) { grid.read(it)==pos.sides } ?: return result("当前布局与预期不一致")
            val base=stable(grid,live) ?: return result("盘面仍在变化")
            if (grid.read(base)!=pos.sides) return result("回应已变化")
            if (!active() || !tap(grid,base,move.from)) return result("未确认选子投递")
            issued++
            stage="选中"
            val selected=selection(grid,base,move.from,pos.sides)
                ?: return result(if (active()) "未连续确认唯一选中状态" else "选中后会话或窗口已变化")
            if (!active()) return result("落子前会话或窗口已变化")
            stage="目标"
            if (!tap(grid,selected,move.to)) return result("未确认落子投递")
            issued++
            pending=move
            pos=next
        }
        return result("会话中断或达到回合上限")
    }
}
