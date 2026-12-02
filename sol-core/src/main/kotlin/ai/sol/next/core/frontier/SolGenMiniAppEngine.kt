/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.frontier

import ai.sol.next.core.net.SolMeshClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Generative Mini-App Studio (Claude Artifacts / Gemini Canvas / Android 17 Generative UI).
 *
 * Ships 4 zero-wait interactive HTML5 mobile mini-apps out of the box AND synthesizes brand-new
 * single-file interactive HTML5 + CSS3 + JS mini-apps from any natural-language prompt!
 */
object SolGenMiniAppEngine {

    data class MiniAppSpec(
        val id: String,
        val title: String,
        val subtitle: String,
        val category: String,
        val html: String,
        val generated: Boolean = true,
    )

    val BUILT_IN_APPS: List<MiniAppSpec> = listOf(
        MiniAppSpec(
            id = "mini_pomodoro",
            title = "极简专注番茄钟",
            subtitle = "25/5 分钟循环计时 · 进度环 · 本地记录完成次数",
            category = "效率工具",
            html = """<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Sol Next 专注番茄钟</title><style>body{margin:0;font-family:-apple-system,sans-serif;background:#F4F6FA;color:#1C222D;display:flex;justify-content:center;align-items:center;min-height:100vh}.card{background:#fff;border-radius:28px;padding:32px 24px;width:min(360px,90vw);text-align:center;box-shadow:0 12px 32px rgba(28,34,45,.08)}h1{font-size:20px;margin:0 0 8px}.time{font-size:64px;font-weight:700;font-variant-numeric:tabular-nums;color:#3E78E0;margin:20px 0}.row{display:flex;gap:10px;justify-content:center}button{border:none;border-radius:999px;padding:12px 22px;font-size:15px;font-weight:600;cursor:pointer}.pri{background:#3E78E0;color:#fff}.sec{background:#E8EEF8;color:#1C222D}.meta{margin-top:18px;color:#5D6778;font-size:13px}</style></head><body><div class="card"><h1>🍅 极简专注番茄钟</h1><div class="time" id="t">25:00</div><div class="row"><button class="pri" onclick="toggle()" id="btn">开始专注</button><button class="sec" onclick="reset(25)">25分</button><button class="sec" onclick="reset(5)">休息5分</button></div><div class="meta">已完成专注：<b id="cnt">0</b> 次 · Powered by Sol Next</div></div><script>let left=1500,iv=null,cnt=+localStorage.getItem('sol_pomo')||0;document.getElementById('cnt').textContent=cnt;function draw(){let m=String(Math.floor(left/60)).padStart(2,'0'),s=String(left%60).padStart(2,'0');document.getElementById('t').textContent=m+':'+s}function toggle(){if(iv){clearInterval(iv);iv=null;document.getElementById('btn').textContent='继续专注';return}document.getElementById('btn').textContent='暂停';iv=setInterval(()=>{left--;draw();if(left<=0){clearInterval(iv);iv=null;cnt++;localStorage.setItem('sol_pomo',cnt);document.getElementById('cnt').textContent=cnt;alert('🎉 本轮专注完成！');reset(5)}},1000)}function reset(m){if(iv){clearInterval(iv);iv=null}left=m*60;document.getElementById('btn').textContent='开始专注';draw()}</script></body></html>""",
        ),
        MiniAppSpec(
            id = "mini_finance",
            title = "复利与房贷实时测算器",
            subtitle = "等额本息月供 / 复利终值动态计算 · 离线即开即用",
            category = "金融计算",
            html = """<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>复利与房贷测算器</title><style>body{margin:0;font-family:-apple-system,sans-serif;background:#F4F6FA;color:#1C222D;padding:20px}.card{max-width:420px;margin:0 auto;background:#fff;border-radius:24px;padding:22px;box-shadow:0 10px 28px rgba(28,34,45,.08)}label{display:block;font-size:13px;color:#5D6778;margin-top:12px}input{width:100%;box-sizing:border-box;margin-top:4px;padding:10px 12px;border:1px solid #D8E0EE;border-radius:12px;font-size:15px}.res{margin-top:18px;padding:14px;border-radius:16px;background:#EEF4FF;color:#1C222D;line-height:1.8;font-size:14px}b{color:#3E78E0}</style></head><body><div class="card"><h2 style="margin:0 0 6px">💰 房贷 & 复利测算器</h2><label>本金 / 贷款总额（万元）</label><input id="p" type="number" value="100" oninput="calc()"><label>年利率（%）</label><input id="r" type="number" step="0.1" value="3.2" oninput="calc()"><label>年限（年）</label><input id="y" type="number" value="30" oninput="calc()"><div class="res" id="out"></div></div><script>function calc(){const pEl=document.getElementById('p'),rEl=document.getElementById('r'),yEl=document.getElementById('y'),outEl=document.getElementById('out');const P=(+pEl.value||0)*10000,annualRate=(+rEl.value||0)/100,years=Math.max(1,+yEl.value||1),monthlyRate=annualRate/12,n=years*12;const m=monthlyRate>0?P*monthlyRate*Math.pow(1+monthlyRate,n)/(Math.pow(1+monthlyRate,n)-1):P/n;const tot=m*n,ci=P*Math.pow(1+annualRate,years);outEl.innerHTML='等额本息月供：<b>¥'+m.toFixed(2)+'</b><br>还款总额：<b>¥'+(tot/10000).toFixed(2)+' 万</b>（利息 ¥'+((tot-P)/10000).toFixed(2)+' 万）<br>同利率复利终值：<b>¥'+(ci/10000).toFixed(2)+' 万</b>'}calc()</script></body></html>""",
        ),
        MiniAppSpec(
            id = "mini_bill_split",
            title = "多人聚餐 AA 账单分摊器",
            subtitle = "自动算人均与结余 · 零心算误差",
            category = "生活神器",
            html = """<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>AA 账单分摊器</title><style>body{margin:0;font-family:-apple-system,sans-serif;background:#F4F6FA;padding:20px;color:#1C222D}.card{max-width:420px;margin:0 auto;background:#fff;border-radius:24px;padding:22px;box-shadow:0 10px 28px rgba(28,34,45,.08)}textarea{width:100%;height:110px;box-sizing:border-box;border:1px solid #D8E0EE;border-radius:12px;padding:10px;font-size:14px}button{margin-top:10px;width:100%;border:none;border-radius:999px;padding:12px;background:#3E78E0;color:#fff;font-weight:600;font-size:15px}.out{margin-top:14px;background:#F6F8FC;border-radius:14px;padding:12px;font-size:14px;line-height:1.8}</style></head><body><div class="card"><h2 style="margin:0 0 8px">🧾 聚餐 AA 自动分摊器</h2><p style="font-size:12px;color:#5D6778">每行输入「姓名 垫付金额」，未垫付填 0：</p><textarea id="inp">张三 360&#10;李四 120&#10;王五 0&#10;赵六 80</textarea><button onclick="run()">计算最优转账方案</button><div class="out" id="out"></div></div><script>function run(){let rows=inp.value.trim().split('\n').map(l=>{let p=l.trim().split(/\s+/);return{n:p[0],v:parseFloat(p[1])||0}}).filter(x=>x.n);let sum=rows.reduce((a,b)=>a+b.v,0),avg=sum/Math.max(1,rows.length);let lines=['总消费：<b>¥'+sum.toFixed(2)+'</b> · 人均：<b>¥'+avg.toFixed(2)+'</b><hr>'];rows.forEach(x=>{let d=x.v-avg;lines.push(x.n+'：'+(d>=0?'应收 <b style="color:#3DA862">+¥'+d.toFixed(2)+'</b>':'应付 <b style="color:#DC483E">-¥'+Math.abs(d).toFixed(2)+'</b>'))});out.innerHTML=lines.join('<br>')}run()</script></body></html>""",
        ),
        MiniAppSpec(
            id = "mini_habit",
            title = "21 天微习惯打卡板",
            subtitle = "本地持久化打卡热力网格 · 随时添加目标",
            category = "效率工具",
            html = """<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>21天微习惯打卡板</title><style>body{margin:0;font-family:-apple-system,sans-serif;background:#F4F6FA;padding:20px;color:#1C222D}.card{max-width:420px;margin:0 auto;background:#fff;border-radius:24px;padding:22px;box-shadow:0 10px 28px rgba(28,34,45,.08)}.grid{display:grid;grid-template-columns:repeat(7,1fr);gap:8px;margin-top:14px}.cell{aspect-ratio:1;border-radius:10px;background:#EEF2F8;display:flex;align-items:center;justify-content:center;font-weight:600;cursor:pointer}.on{background:#3DA862;color:#fff}</style></head><body><div class="card"><h2 style="margin:0 0 6px">✅ 21 天微习惯打卡板</h2><div style="font-size:13px;color:#5D6778">轻点格子打卡 / 取消，进度自动保存在本地：</div><div class="grid" id="g"></div><p id="st" style="margin-top:14px;font-size:13px;color:#3E78E0;font-weight:600"></p></div><script>let st=JSON.parse(localStorage.getItem('sol_h21')||'[]');function draw(){g.innerHTML='';for(let i=1;i<=21;i++){let d=document.createElement('div');d.className='cell'+(st.includes(i)?' on':'');d.textContent=i;d.onclick=()=>{st=st.includes(i)?st.filter(x=>x!==i):[...st,i];localStorage.setItem('sol_h21',JSON.stringify(st));draw()};g.appendChild(d)}document.getElementById('st').textContent='已完成 '+st.length+' / 21 天 ('+Math.round(st.length/21*100)+'%)'}draw()</script></body></html>""",
        ),
    )

    /** Synthesizes a brand-new standalone interactive mobile HTML5 mini-app from a user description. */
    suspend fun generateMiniApp(
        mesh: SolMeshClient,
        idea: String,
        modelAlias: String = SolMeshClient.DEFAULT_MODEL,
    ): MiniAppSpec = withContext(Dispatchers.IO) {
        val clean = idea.trim()
        val resp = try {
            withTimeoutOrNull(45_000L) {
                mesh.chatDirect(
                    modelAlias = modelAlias,
                    messages = listOf(
                        SolMeshClient.ChatMessage(
                            "system",
                            "你是世界顶级的移动端单文件 HTML5 交互小应用设计师。请直接输出一份完整可独立运行的 <!DOCTYPE html> 单文件代码（内联现代极简浅色 CSS + 原生 JS，零外部 CDN 依赖，移动端完美适配），不要输出多余解释文字。",
                        ),
                        SolMeshClient.ChatMessage("user", "请为我生成一个精美实用的手机交互小应用：$clean"),
                    ),
                    maxTokens = 2_400,
                    reasoningEffort = "low",
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }?.text.orEmpty()

        val safeTitle = escapeHtml(clean.ifBlank { "AI 生成小应用" })
        val extracted = extractHtmlDocument(resp)
        val isCompleteHtml = extracted.length >= 64 && extracted.contains("</html>", ignoreCase = true)
        val html = if (isCompleteHtml) {
            extracted
        } else {
            "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>$safeTitle</title></head><body style=\"font-family:sans-serif;padding:24px\"><h2>$safeTitle</h2><p>请配置模型 API 后即可生成完整交互小应用。</p></body></html>"
        }
        MiniAppSpec(
            id = "mini_ai_" + System.currentTimeMillis().toString().takeLast(6),
            title = clean.take(22).ifBlank { "AI 生成小应用" },
            subtitle = if (isCompleteHtml) "由 Sol Next Generative Studio 一句话生成" else "生成失败：模型未返回完整有效的 HTML5 页面，请检查模型配置后重试",
            category = "AI 生成",
            html = html,
            generated = isCompleteHtml,
        )
    }

    private fun escapeHtml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    internal fun extractHtmlDocument(raw: String): String {
        val trimmed = raw.trim()
        val fenced = Regex("""```(?:html)?\s*([\s\S]*?)```""", RegexOption.IGNORE_CASE).find(trimmed)?.groupValues?.get(1)?.trim()
        val candidate = fenced ?: trimmed
        val idx = candidate.indexOf("<!DOCTYPE html", ignoreCase = true).takeIf { it >= 0 }
            ?: candidate.indexOf("<html", ignoreCase = true)
        return if (idx >= 0) candidate.substring(idx).trim() else ""
    }
}
