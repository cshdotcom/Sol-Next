package ai.sol.next.i18n

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Only strings from the public, build-time UI catalogue enter this queue. No conversation data. */
object SolLanguagePacks {
    data class Status(val code:String="",val phase:String="idle",val count:Int=0)
    private val state=MutableStateFlow(Status())
    val progress=state.asStateFlow()
    private val main=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val translated=mutableStateMapOf<String,String>()
    private val scheduled=ConcurrentHashMap.newKeySet<String>()
    private val work=Channel<String>(Channel.UNLIMITED)
    @Volatile private var catalog=emptySet<String>()
    @Volatile private var owner=""
    @Volatile private var installed=false
    private var active:Job?=null
    private val basics=mapOf(
        "ja" to "タスク管理|成果とバージョン|タスク|アシスタント|ツール|スキル|タッチ|実行中|完了|キャンセル|送信|設定|手順|計画|再試行",
        "ko" to "작업 센터|결과 및 버전|작업|도우미|도구|스킬|터치|실행 중|완료|취소|보내기|설정|단계|계획|다시 시도",
        "es" to "Centro de tareas|Resultados y versiones|Tareas|Asistente|Herramientas|Habilidades|Toque|En curso|Completado|Cancelar|Enviar|Ajustes|Pasos|Plan|Reintentar",
        "fr" to "Centre de tâches|Résultats et versions|Tâches|Assistant|Outils|Compétences|Tactile|En cours|Terminé|Annuler|Envoyer|Réglages|Étapes|Plan|Réessayer",
        "de" to "Aufgabenzentrale|Ergebnisse und Versionen|Aufgaben|Assistent|Werkzeuge|Fähigkeiten|Touch|Läuft|Erledigt|Abbrechen|Senden|Einstellungen|Schritte|Plan|Erneut versuchen",
        "pt" to "Central de tarefas|Resultados e versões|Tarefas|Assistente|Ferramentas|Habilidades|Toque|Em andamento|Concluído|Cancelar|Enviar|Configurações|Etapas|Plano|Tentar novamente",
        "ar" to "مركز المهام|النتائج والإصدارات|المهام|المساعد|الأدوات|المهارات|اللمس|قيد التنفيذ|مكتمل|إلغاء|إرسال|الإعدادات|الخطوات|الخطة|إعادة المحاولة",
        "hi" to "कार्य केंद्र|नतीजे और संस्करण|कार्य|सहायक|टूल|कौशल|स्पर्श|चल रहा है|पूरा हुआ|रद्द करें|भेजें|सेटिंग|चरण|योजना|फिर कोशिश करें",
        "id" to "Pusat tugas|Hasil dan versi|Tugas|Asisten|Alat|Keahlian|Sentuhan|Berjalan|Selesai|Batal|Kirim|Pengaturan|Langkah|Rencana|Coba lagi",
        "vi" to "Trung tâm tác vụ|Kết quả và phiên bản|Tác vụ|Trợ lý|Công cụ|Kỹ năng|Cảm ứng|Đang chạy|Hoàn tất|Hủy|Gửi|Cài đặt|Các bước|Kế hoạch|Thử lại",
        "th" to "ศูนย์งาน|ผลลัพธ์และเวอร์ชัน|งาน|ผู้ช่วย|เครื่องมือ|ทักษะ|สัมผัส|กำลังทำงาน|เสร็จแล้ว|ยกเลิก|ส่ง|การตั้งค่า|ขั้นตอน|แผน|ลองอีกครั้ง",
        "tr" to "Görev merkezi|Sonuçlar ve sürümler|Görevler|Asistan|Araçlar|Beceriler|Dokunma|Çalışıyor|Tamamlandı|İptal|Gönder|Ayarlar|Adımlar|Plan|Yeniden dene",
        "it" to "Centro attività|Risultati e versioni|Attività|Assistente|Strumenti|Abilità|Tocco|In corso|Completato|Annulla|Invia|Impostazioni|Passaggi|Piano|Riprova",
        "nl" to "Takencentrum|Resultaten en versies|Taken|Assistent|Hulpmiddelen|Vaardigheden|Aanraking|Bezig|Voltooid|Annuleren|Verzenden|Instellingen|Stappen|Plan|Opnieuw",
        "pl" to "Centrum zadań|Wyniki i wersje|Zadania|Asystent|Narzędzia|Umiejętności|Dotyk|W toku|Ukończono|Anuluj|Wyślij|Ustawienia|Kroki|Plan|Ponów",
        "ms" to "Pusat tugas|Hasil dan versi|Tugas|Pembantu|Alat|Kemahiran|Sentuhan|Sedang berjalan|Selesai|Batal|Hantar|Tetapan|Langkah|Pelan|Cuba lagi",
        "uk" to "Центр завдань|Результати та версії|Завдання|Помічник|Інструменти|Навички|Дотик|Виконується|Виконано|Скасувати|Надіслати|Налаштування|Кроки|План|Повторити",
        "sv" to "Uppgiftscenter|Resultat och versioner|Uppgifter|Assistent|Verktyg|Färdigheter|Tryck|Pågår|Klart|Avbryt|Skicka|Inställningar|Steg|Plan|Försök igen",
        "nb" to "Oppgavesenter|Resultater og versjoner|Oppgaver|Assistent|Verktøy|Ferdigheter|Berøring|Pågår|Fullført|Avbryt|Send|Innstillinger|Trinn|Plan|Prøv igjen",
        "da" to "Opgavecenter|Resultater og versioner|Opgaver|Assistent|Værktøjer|Færdigheder|Berøring|I gang|Fuldført|Annuller|Send|Indstillinger|Trin|Plan|Prøv igen",
        "fi" to "Tehtäväkeskus|Tulokset ja versiot|Tehtävät|Avustaja|Työkalut|Taidot|Kosketus|Käynnissä|Valmis|Peruuta|Lähetä|Asetukset|Vaiheet|Suunnitelma|Yritä uudelleen",
        "cs" to "Centrum úloh|Výsledky a verze|Úlohy|Asistent|Nástroje|Dovednosti|Dotyk|Probíhá|Dokončeno|Zrušit|Odeslat|Nastavení|Kroky|Plán|Zkusit znovu",
        "hu" to "Feladatközpont|Eredmények és verziók|Feladatok|Asszisztens|Eszközök|Készségek|Érintés|Folyamatban|Kész|Mégse|Küldés|Beállítások|Lépések|Terv|Újra",
        "ro" to "Centru de activități|Rezultate și versiuni|Sarcini|Asistent|Instrumente|Abilități|Atingere|În curs|Finalizat|Anulează|Trimite|Setări|Pași|Plan|Reîncearcă",
        "el" to "Κέντρο εργασιών|Αποτελέσματα και εκδόσεις|Εργασίες|Βοηθός|Εργαλεία|Δεξιότητες|Αφή|Σε εξέλιξη|Ολοκληρώθηκε|Ακύρωση|Αποστολή|Ρυθμίσεις|Βήματα|Σχέδιο|Επανάληψη",
        "he" to "מרכז המשימות|תוצאות וגרסאות|משימות|עוזר|כלים|מיומנויות|מגע|בביצוע|הושלם|ביטול|שליחה|הגדרות|שלבים|תוכנית|ניסיון חוזר",
        "fa" to "مرکز کارها|نتایج و نسخه‌ها|کارها|دستیار|ابزارها|مهارت‌ها|لمس|در حال اجرا|انجام شد|لغو|ارسال|تنظیمات|مراحل|برنامه|تلاش دوباره",
        "ur" to "کام کا مرکز|نتائج اور نسخے|کام|معاون|اوزار|مہارتیں|ٹچ|جاری ہے|مکمل|منسوخ کریں|بھیجیں|ترتیبات|مراحل|منصوبہ|دوبارہ کوشش کریں",
        "bn" to "কাজের কেন্দ্র|ফলাফল ও সংস্করণ|কাজ|সহকারী|সরঞ্জাম|দক্ষতা|স্পর্শ|চলছে|সম্পন্ন|বাতিল|পাঠান|সেটিংস|ধাপ|পরিকল্পনা|আবার চেষ্টা করুন",
        "ta" to "பணி மையம்|முடிவுகளும் பதிப்புகளும்|பணிகள்|உதவியாளர்|கருவிகள்|திறன்கள்|தொடுதல்|இயங்குகிறது|முடிந்தது|ரத்துசெய்|அனுப்பு|அமைப்புகள்|படிகள்|திட்டம்|மீண்டும் முயல்க",
        "tl" to "Sentro ng gawain|Mga resulta at bersyon|Mga gawain|Katulong|Mga tool|Mga kasanayan|Pindot|Isinasagawa|Tapos na|Kanselahin|Ipadala|Mga setting|Mga hakbang|Plano|Subukang muli",
        "sw" to "Kituo cha kazi|Matokeo na matoleo|Kazi|Msaidizi|Zana|Ujuzi|Mguso|Inaendelea|Imekamilika|Ghairi|Tuma|Mipangilio|Hatua|Mpango|Jaribu tena"
    ).mapValues { "任务中心|成果与版本|任务|助理|工具|技能|触控|执行中|已完成|取消|发送|设置|步骤|计划|重试".split('|').zip(it.value.split('|')).toMap() }

    fun lookup(code:String,zh:String):String? {
        basics[code]?.get(zh)?.let {return it}
        if(code!=owner || zh.length>320) return null
        val id="$code:$zh"
        translated[id]?.let {return it}
        if(installed && zh in catalog && scheduled.add(id)) work.trySend(id)
        return null
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Synchronized fun activate(ctx:Context,lang:SolLanguage,allowMobile:Boolean=false) {
        val code=lang.code
        SolLabels.select(lang)
        if(owner==code && active?.isActive==true && !allowMobile) return
        active?.cancel()
        owner=code;installed=false
        scheduled.clear()
        state.value=Status(code)
        if(code.startsWith("zh"))return
        val target=TranslateLanguage.fromLanguageTag(if(code=="nb") "no" else code) ?: return
        val app=ctx.applicationContext
        active=main.launch {
            val file=app.getSharedPreferences("sol_ui_pack_035_$code",Context.MODE_PRIVATE)
            if(catalog.isEmpty()) catalog=app.assets.open("sol_ui_catalog.txt").bufferedReader().use { it.readLines().toCollection(LinkedHashSet()) }
            val cached=file.all.mapNotNull { (key,v)-> (v as? String)?.let { "$code:$key" to it } }.toMap()
            withContext(Dispatchers.Main) { translated.clear();translated.putAll(cached) }
            val translator=Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.CHINESE)
                .setTargetLanguage(target).build())
            try {
                state.value=Status(code,"preparing",cached.size)
                val conditions=DownloadConditions.Builder().apply { if(!allowMobile)requireWifi() }.build()
                translator.downloadModelIfNeeded(conditions).awaitResult()
                ensureActive()
                installed=true
                state.value=Status(code,"ready",cached.size)
                val priority=catalog.take(420).filter { translated["$code:$it"]==null }
                for (key in priority) if(scheduled.add("$code:$key")) work.trySend("$code:$key")
                val pending=linkedMapOf<String,String>()
                for(id in work) {
                    if(!id.startsWith("$code:"))continue
                    val key=id.substringAfter(':')
                    val result=try { translator.translate(key).awaitResult() } catch(c:CancellationException){throw c}
                    catch(_:Exception){scheduled.remove(id);continue}
                    if(result.isBlank() || result==key) continue
                    pending[id]=result
                    if(pending.size>=16 || state.value.count<5 || work.isEmpty) {
                        val batch=pending.toMap();pending.clear()
                        withContext(Dispatchers.Main) {
                            translated.putAll(batch)
                            state.value=Status(code,"ready",translated.size)
                        }
                        file.edit().apply {batch.forEach { (k,v)-> putString(k.substringAfter(':'),v) }}.apply()
                    }
                    delay(8)
                }
            } catch(cancel:CancellationException){throw cancel}
              catch(_:Exception){if(owner==code)state.value=Status(code,"unavailable",cached.size)}
              finally { translator.close() }
        }
    }

    private suspend fun <T> com.google.android.gms.tasks.Task<T>.awaitResult():T = suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { if(continuation.isActive)continuation.resume(it) }
        addOnFailureListener { if(continuation.isActive)continuation.resumeWithException(it) }
        addOnCanceledListener { continuation.cancel() }
    }
}

@Composable fun solUi(raw:String):String {
    val lang=LocalSolLanguage.current
    return if(lang==SolLanguage.ZH_CN) raw else SolZeroBlindspotLocalizer.tr(lang,raw,strings=LocalSolStrings.current)
}
fun Context.solLabel(raw:String):String {
    val app=applicationContext as? ai.sol.next.SolNextApp ?: return raw
    val lang=SolI18n.resolveForContext(app,app.settings.appLanguage.value)
    return SolZeroBlindspotLocalizer.translateDynamicUiText(raw,lang)
}

/** Labels from views, notifications and Compose use exactly the same resolved preference. */
object SolLabels {
    @Volatile private var fallback=SolLanguage.ZH_CN
    private val current=androidx.compose.runtime.mutableStateOf(SolLanguage.ZH_CN)
    fun select(language:SolLanguage) {
        fallback=language
        if(current.value!=language) current.value=language
    }
    fun show(value:String):String {
        val lang=current.value
        if (lang==SolLanguage.ZH_CN || value.isBlank()) return value
        return SolZeroBlindspotLocalizer.tr(lang,value)
    }
    fun choice(question:String,count:Int,additional:Boolean):String {
        if(fallback!=SolLanguage.RU) return show(question)
        val rows=question.lines().mapNotNull { line ->
            Regex("""^(?:屏 )?(\d+) · (.*)$""").matchEntire(line)?.let { m->
                "Экран "+m.groupValues[1]+" · "+m.groupValues[2]
            }
        }
        val n=rows.size.coerceAtLeast(count)
        return buildString {
            appendLine(if(additional) "Новая задача не зависит от текущей. Для неё можно открыть отдельный экран."
                else "Эти задачи не зависят друг от друга. Можно использовать несколько экранов ($n), чтобы сократить ожидание.")
            rows.forEach { appendLine(it) }
            append(if(additional) "Если не ответить за 30 секунд, задача останется в очереди."
                else "Без ответа через 30 секунд все шаги будут выполнены на одном экране.")
        }
    }
}
