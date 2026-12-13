package ai.sol.next.superapp

/** Export accepts only numbers, enums and version strings. No runtime text, logs, identifiers or paths. */
internal data class DeviceHealthReport(
    val appVersion: String, val build: Int, val sdk: Int, val width: Int, val height: Int,
    val helper: Boolean, val desktop: Boolean, val available: Int, val screens: List<Screen>,
    val microphone: Boolean, val accessibility: Boolean, val overlay: Boolean, val background: Boolean,
    val kernel: Int, val endpoint: Endpoint, val cli: String?, val cliMs: Long,
    val mcp: Int, val mcpEnabled: Int, val skills: Int, val plugins: Int, val pluginsEnabled: Int,
    val timings: Times?, val singleDisplay: Boolean,
) {
    data class Screen(val width:Int,val height:Int,val ready:Boolean,val secure:Boolean)
    data class Times(val count:Int,val p50:Long,val p95:Long,val max:Long)
    enum class Endpoint { MISSING, LOCAL, REMOTE, INVALID, UNKNOWN }
    companion object {
        private val version = Regex("""[0-9]{1,5}(?:\.[0-9]{1,5}){1,3}""")
        fun safeVersion(value:String?) = value?.takeIf { version.matches(it) } ?: "unknown"
        fun cliVersion(output:String):String? {
            val pattern = Regex("""^(?:codex-cli|codex)\s+([0-9.]+)(?:[-+][A-Za-z0-9.-]+)?$""", RegexOption.IGNORE_CASE)
            return output.lineSequence().mapNotNull { pattern.matchEntire(it.trim())?.groupValues?.get(1) }
                .firstOrNull { version.matches(it) }
        }
        fun times(values:List<Long>):Times? {
            val sorted=values.filter { it > 0 }.take(100).sorted()
            if(sorted.isEmpty()) return null
            fun p(n:Int) = sorted[(sorted.size*n+99)/100-1]
            return Times(sorted.size,p(50),p(95),sorted.last())
        }
    }
    fun export(language:String="en"):String = buildString {
        appendLine("Sol Next • local diagnostics v1")
        appendLine("app=${safeVersion(appVersion)} build=$build androidApi=$sdk windowPx=${width}x$height")
        appendLine("displayHelper=$helper singleDisplay=$singleDisplay desktopConnected=$desktop availableCapacity=$available")
        screens.forEachIndexed { i,s -> appendLine("screen${i+1}=${s.width}x${s.height} ready=${s.ready} protected=${s.secure}") }
        appendLine("microphone=$microphone accessibility=$accessibility overlay=$overlay batteryExempt=$background")
        appendLine("kernelVersion=$kernel endpointConfig=${endpoint.name} networkProbe=not_run")
        appendLine("cliVersion=${safeVersion(cli)} cliProbeMs=$cliMs")
        appendLine("mcpEnabled=$mcpEnabled/$mcp pluginsEnabled=$pluginsEnabled/$plugins localSkills=$skills")
        val t=timings
        appendLine(if (t==null) "taskSamples=0" else "taskSamples=${t.count} p50Ms=${t.p50} p95Ms=${t.p95} maxMs=${t.max}")
        appendLine(when(language) {
            "zh" -> "复查时请打开工具中的设备与工具体检，切屏前后分别重新检查并对比。"
            "ru" -> "В инструментах откройте диагностику устройства. Обновите до и после смены экрана и сравните."
            else -> "Open Tools > Device diagnostics, refresh and compare before and after switching screens."
        })
    }
}
