/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.i18n

/** One-message choice shared by the composer and voice input. */
internal data class SubmissionCopy(
    val title: String,
    val chatHint: String,
    val taskHint: String,
    val execute: String,
    val chat: String,
    val cancel: String,
    val withAttachment: String,
    val running: String,
) {
    companion object {
        fun forCode(code: String): SubmissionCopy =
            forLanguage(SolLanguage.fromCodeOrNull(code) ?: SolLanguage.EN)

        fun forLanguage(language: SolLanguage): SubmissionCopy = when (language) {
            SolLanguage.ZH_CN -> SubmissionCopy(
                "这条消息怎么处理？",
                "给出分析和建议，不操作手机",
                "调用工具，按需操作 App 并核对结果",
                "用任务模式执行这一次", "用对话模式回答", "取消，保留草稿",
                "含附件", "选择对话不会打断正在执行的任务。",
            )
            SolLanguage.ZH_TW -> SubmissionCopy(
                "這則訊息要怎麼處理？",
                "提供分析和建議，不操作手機",
                "使用工具，視需要操作 App 並確認結果",
                "這次用任務模式執行", "用對話模式回答", "取消並保留草稿",
                "含附件", "選擇對話不會中斷執行中的任務。",
            )
            SolLanguage.EN -> SubmissionCopy(
                "How should I handle this message?",
                "Analyze and advise without controlling your phone",
                "Use tools and apps as needed, then verify the result",
                "Run once in Task mode", "Reply in Chat mode", "Cancel and keep draft",
                "Attachment included", "Your current task will keep running while we chat.",
            )
            SolLanguage.JA -> SubmissionCopy(
                "このメッセージをどう処理しますか？",
                "スマホを操作せず、分析して提案します",
                "ツールを使い、必要に応じてアプリを操作して結果を確認します",
                "今回だけタスクモードで実行", "会話モードで回答", "下書きを残してキャンセル",
                "添付あり", "会話を選んでも実行中のタスクは続きます。",
            )
            SolLanguage.KO -> SubmissionCopy(
                "이 메시지를 어떻게 처리할까요?",
                "휴대폰을 조작하지 않고 분석과 조언을 제공해요",
                "도구를 쓰고 필요하면 앱을 조작한 뒤 결과를 확인해요",
                "이번만 작업 모드로 실행", "대화 모드로 답변", "취소하고 초안 유지",
                "첨부 파일 있음", "대화를 선택해도 진행 중인 작업은 계속돼요.",
            )
            SolLanguage.ES -> SubmissionCopy(
                "¿Qué hago con este mensaje?",
                "Analizar y aconsejar sin controlar tu teléfono",
                "Usar herramientas y apps según haga falta y verificar el resultado",
                "Ejecutar como tarea solo esta vez", "Responder en el chat", "Cancelar y conservar el borrador",
                "Con adjunto", "Elegir el chat no interrumpe la tarea en curso.",
            )
            SolLanguage.FR -> SubmissionCopy(
                "Comment traiter ce message ?",
                "Analyser et conseiller sans contrôler le téléphone",
                "Utiliser les outils et applis nécessaires, puis vérifier le résultat",
                "Exécuter en mode Tâche cette fois", "Répondre en mode Discussion", "Annuler et garder le brouillon",
                "Avec pièce jointe", "La discussion n’interrompt pas la tâche en cours.",
            )
            SolLanguage.DE -> SubmissionCopy(
                "Wie soll ich diese Nachricht bearbeiten?",
                "Analysieren und beraten, ohne dein Handy zu bedienen",
                "Bei Bedarf Tools und Apps nutzen und das Ergebnis prüfen",
                "Nur diesmal als Aufgabe ausführen", "Im Chat antworten", "Abbrechen und Entwurf behalten",
                "Mit Anhang", "Die aktuelle Aufgabe läuft beim Chatten weiter.",
            )
            SolLanguage.PT -> SubmissionCopy(
                "Como devo tratar esta mensagem?",
                "Analisar e orientar sem controlar seu celular",
                "Usar ferramentas e apps conforme necessário e conferir o resultado",
                "Executar como tarefa só desta vez", "Responder na conversa", "Cancelar e manter o rascunho",
                "Com anexo", "A conversa não interrompe a tarefa em andamento.",
            )
            SolLanguage.RU -> SubmissionCopy(
                "Как обработать это сообщение?",
                "Разобрать запрос и дать совет, не управляя телефоном",
                "Использовать инструменты и нужные приложения, проверить результат",
                "Выполнить один раз как задачу", "Ответить в чате", "Отменить и сохранить черновик",
                "С вложением", "Если выбрать чат, текущая задача продолжится.",
            )
            SolLanguage.AR -> SubmissionCopy(
                "كيف أتعامل مع هذه الرسالة؟",
                "تحليل الطلب وتقديم المشورة دون التحكم في الهاتف",
                "استخدام الأدوات والتطبيقات عند الحاجة والتحقق من النتيجة",
                "تنفيذها كمهمة هذه المرة فقط", "الرد في المحادثة", "إلغاء والاحتفاظ بالمسودة",
                "مع مرفق", "اختيار المحادثة لن يوقف المهمة الجارية.",
            )
            SolLanguage.HI -> SubmissionCopy(
                "इस संदेश का क्या करूँ?",
                "फ़ोन चलाए बिना विश्लेषण और सलाह दें",
                "ज़रूरत के अनुसार टूल और ऐप इस्तेमाल करके नतीजा जाँचें",
                "सिर्फ़ इस बार कार्य मोड में चलाएँ", "चैट में जवाब दें", "रद्द करें और ड्राफ़्ट रखें",
                "फ़ाइल संलग्न है", "चैट चुनने पर भी चल रहा कार्य जारी रहेगा।",
            )
            SolLanguage.ID -> SubmissionCopy(
                "Bagaimana pesan ini diproses?",
                "Beri analisis dan saran tanpa mengendalikan ponsel",
                "Gunakan alat dan aplikasi sesuai kebutuhan, lalu periksa hasilnya",
                "Jalankan sebagai tugas kali ini saja", "Jawab di obrolan", "Batalkan dan simpan draf",
                "Ada lampiran", "Memilih obrolan tidak akan menghentikan tugas yang berjalan.",
            )
            SolLanguage.VI -> SubmissionCopy(
                "Xử lý tin nhắn này thế nào?",
                "Phân tích và tư vấn mà không điều khiển điện thoại",
                "Dùng công cụ và ứng dụng khi cần, rồi kiểm tra kết quả",
                "Chỉ chạy lần này ở chế độ tác vụ", "Trả lời trong cuộc trò chuyện", "Hủy và giữ bản nháp",
                "Có tệp đính kèm", "Chọn trò chuyện sẽ không làm gián đoạn tác vụ đang chạy.",
            )
            SolLanguage.TH -> SubmissionCopy(
                "ให้จัดการข้อความนี้อย่างไร?",
                "วิเคราะห์และให้คำแนะนำโดยไม่ควบคุมโทรศัพท์",
                "ใช้เครื่องมือและแอปตามจำเป็น แล้วตรวจสอบผล",
                "ใช้โหมดงานเฉพาะครั้งนี้", "ตอบในแชท", "ยกเลิกและเก็บฉบับร่างไว้",
                "มีไฟล์แนบ", "การเลือกแชทจะไม่รบกวนงานที่กำลังทำอยู่",
            )
            SolLanguage.TR -> SubmissionCopy(
                "Bu mesajı nasıl işleyeyim?",
                "Telefonu kontrol etmeden analiz et ve öneri sun",
                "Gereken araçları ve uygulamaları kullanıp sonucu doğrula",
                "Yalnızca bu kez görev olarak çalıştır", "Sohbette yanıtla", "İptal et ve taslağı sakla",
                "Ek var", "Sohbeti seçmek devam eden görevi kesintiye uğratmaz.",
            )
            SolLanguage.IT -> SubmissionCopy(
                "Come gestisco questo messaggio?",
                "Analizza e consiglia senza controllare il telefono",
                "Usa gli strumenti e le app necessari, poi verifica il risultato",
                "Esegui come attività solo stavolta", "Rispondi in chat", "Annulla e conserva la bozza",
                "Con allegato", "La chat non interrompe l’attività in corso.",
            )
            SolLanguage.NL -> SubmissionCopy(
                "Hoe zal ik dit bericht behandelen?",
                "Analyse en advies zonder je telefoon te bedienen",
                "Gebruik zo nodig tools en apps en controleer het resultaat",
                "Alleen nu als taak uitvoeren", "In de chat antwoorden", "Annuleren en concept bewaren",
                "Met bijlage", "De huidige taak loopt door als je voor de chat kiest.",
            )
            SolLanguage.PL -> SubmissionCopy(
                "Co zrobić z tą wiadomością?",
                "Przeanalizuj i doradź bez sterowania telefonem",
                "Użyj potrzebnych narzędzi i aplikacji, a potem sprawdź wynik",
                "Tylko tym razem wykonaj jako zadanie", "Odpowiedz na czacie", "Anuluj i zachowaj szkic",
                "Z załącznikiem", "Wybór czatu nie przerwie bieżącego zadania.",
            )
            SolLanguage.MS -> SubmissionCopy(
                "Bagaimana mesej ini patut diproses?",
                "Beri analisis dan cadangan tanpa mengawal telefon",
                "Gunakan alat dan aplikasi yang perlu, kemudian semak hasilnya",
                "Jalankan sebagai tugas kali ini sahaja", "Jawab dalam sembang", "Batal dan simpan draf",
                "Ada lampiran", "Memilih sembang tidak mengganggu tugas yang sedang berjalan.",
            )
            SolLanguage.UK -> SubmissionCopy(
                "Як обробити це повідомлення?",
                "Проаналізувати й порадити без керування телефоном",
                "Використати потрібні інструменти й застосунки, перевірити результат",
                "Лише цього разу виконати як завдання", "Відповісти в чаті", "Скасувати й зберегти чернетку",
                "Із вкладенням", "Якщо вибрати чат, поточне завдання не перерветься.",
            )
            SolLanguage.SV -> SubmissionCopy(
                "Hur ska jag hantera meddelandet?",
                "Analysera och ge råd utan att styra mobilen",
                "Använd verktyg och appar vid behov och kontrollera resultatet",
                "Kör som uppgift bara den här gången", "Svara i chatten", "Avbryt och behåll utkastet",
                "Med bilaga", "Den pågående uppgiften fortsätter om du väljer chatten.",
            )
            SolLanguage.NB -> SubmissionCopy(
                "Hvordan skal jeg håndtere meldingen?",
                "Analyser og gi råd uten å styre telefonen",
                "Bruk verktøy og apper ved behov og sjekk resultatet",
                "Kjør som oppgave bare denne gangen", "Svar i samtalen", "Avbryt og behold utkastet",
                "Med vedlegg", "Oppgaven fortsetter selv om du velger samtale.",
            )
            SolLanguage.DA -> SubmissionCopy(
                "Hvordan skal jeg håndtere beskeden?",
                "Analysér og giv råd uden at styre telefonen",
                "Brug værktøjer og apps efter behov, og tjek resultatet",
                "Kør som opgave kun denne gang", "Svar i chatten", "Annuller og behold kladden",
                "Med bilag", "Den igangværende opgave fortsætter, hvis du vælger chat.",
            )
            SolLanguage.FI -> SubmissionCopy(
                "Miten käsittelen tämän viestin?",
                "Analysoi ja neuvo ohjaamatta puhelinta",
                "Käytä tarvittavia työkaluja ja sovelluksia ja tarkista tulos",
                "Suorita tehtävänä vain tällä kertaa", "Vastaa keskustelussa", "Peruuta ja säilytä luonnos",
                "Sisältää liitteen", "Keskustelun valitseminen ei keskeytä käynnissä olevaa tehtävää.",
            )
            SolLanguage.CS -> SubmissionCopy(
                "Jak mám tuto zprávu zpracovat?",
                "Rozebrat dotaz a poradit bez ovládání telefonu",
                "Použít potřebné nástroje a aplikace a ověřit výsledek",
                "Jen tentokrát spustit jako úkol", "Odpovědět v chatu", "Zrušit a ponechat koncept",
                "S přílohou", "Volba chatu nepřeruší probíhající úkol.",
            )
            SolLanguage.HU -> SubmissionCopy(
                "Mit tegyek ezzel az üzenettel?",
                "Elemzés és tanácsadás a telefon vezérlése nélkül",
                "A szükséges eszközök és appok használata, az eredmény ellenőrzése",
                "Futtatás feladatként csak most", "Válasz a csevegésben", "Mégse, a piszkozat megtartása",
                "Melléklettel", "A csevegés nem szakítja meg a futó feladatot.",
            )
            SolLanguage.RO -> SubmissionCopy(
                "Cum să tratez acest mesaj?",
                "Analiză și sfaturi fără a controla telefonul",
                "Folosește instrumentele și aplicațiile necesare și verifică rezultatul",
                "Rulează ca sarcină doar de data asta", "Răspunde în chat", "Anulează și păstrează ciorna",
                "Cu atașament", "Alegerea chatului nu întrerupe sarcina în curs.",
            )
            SolLanguage.EL -> SubmissionCopy(
                "Πώς να χειριστώ αυτό το μήνυμα;",
                "Ανάλυση και συμβουλές χωρίς χειρισμό του κινητού",
                "Χρήση εργαλείων και εφαρμογών όπου χρειάζεται και έλεγχος αποτελέσματος",
                "Εκτέλεση ως εργασία μόνο αυτή τη φορά", "Απάντηση στη συνομιλία", "Ακύρωση και διατήρηση προχείρου",
                "Με συνημμένο", "Η συνομιλία δεν διακόπτει την εργασία που εκτελείται.",
            )
            SolLanguage.HE -> SubmissionCopy(
                "איך לטפל בהודעה הזו?",
                "ניתוח והמלצות בלי לשלוט בטלפון",
                "שימוש בכלים ובאפליקציות לפי הצורך ובדיקת התוצאה",
                "הפעלה כמשימה רק הפעם", "מענה בשיחה", "ביטול ושמירת הטיוטה",
                "עם קובץ מצורף", "בחירה בשיחה לא תעצור את המשימה הפעילה.",
            )
            SolLanguage.FA -> SubmissionCopy(
                "با این پیام چه کار کنم؟",
                "تحلیل و پیشنهاد بدون کنترل گوشی",
                "استفاده از ابزارها و برنامه‌های لازم و بررسی نتیجه",
                "فقط این بار به‌صورت وظیفه اجرا شود", "پاسخ در گفت‌وگو", "لغو و نگه داشتن پیش‌نویس",
                "دارای پیوست", "انتخاب گفت‌وگو وظیفهٔ در حال اجرا را متوقف نمی‌کند.",
            )
            SolLanguage.UR -> SubmissionCopy(
                "اس پیغام کے ساتھ کیا کروں؟",
                "فون کنٹرول کیے بغیر تجزیہ اور مشورہ دیں",
                "ضرورت کے مطابق ٹولز اور ایپس استعمال کریں اور نتیجہ جانچیں",
                "صرف اس بار کام کے طور پر چلائیں", "چیٹ میں جواب دیں", "منسوخ کریں اور مسودہ رکھیں",
                "فائل منسلک ہے", "چیٹ منتخب کرنے سے جاری کام نہیں رکے گا۔",
            )
            SolLanguage.BN -> SubmissionCopy(
                "এই বার্তাটি নিয়ে কী করব?",
                "ফোন নিয়ন্ত্রণ না করে বিশ্লেষণ ও পরামর্শ দিন",
                "প্রয়োজনমতো টুল ও অ্যাপ ব্যবহার করে ফল যাচাই করুন",
                "শুধু এবার কাজ হিসেবে চালান", "চ্যাটে উত্তর দিন", "বাতিল করে খসড়া রাখুন",
                "ফাইল সংযুক্ত", "চ্যাট বেছে নিলেও চলমান কাজ থামবে না।",
            )
            SolLanguage.TA -> SubmissionCopy(
                "இந்தச் செய்தியை எப்படிக் கையாள்வது?",
                "தொலைபேசியை இயக்காமல் ஆய்வு செய்து ஆலோசனை வழங்கவும்",
                "தேவையான கருவிகளையும் செயலிகளையும் பயன்படுத்தி முடிவைச் சரிபார்க்கவும்",
                "இம்முறை மட்டும் பணியாக இயக்கவும்", "உரையாடலில் பதிலளிக்கவும்", "ரத்துசெய்து வரைவை வைத்திருக்கவும்",
                "இணைப்பு உள்ளது", "உரையாடலைத் தேர்ந்தெடுத்தாலும் நடப்புப் பணி தொடரும்.",
            )
            SolLanguage.TL -> SubmissionCopy(
                "Ano ang gagawin ko sa mensaheng ito?",
                "Suriin at magpayo nang hindi kinokontrol ang telepono",
                "Gamitin ang kailangang tool at app, saka suriin ang resulta",
                "Gamitin ang Gawain ngayon lang", "Sumagot sa usapan", "Kanselahin at itabi ang draft",
                "May kalakip", "Tuloy ang kasalukuyang gawain kahit piliin ang usapan.",
            )
            SolLanguage.SW -> SubmissionCopy(
                "Nifanye nini na ujumbe huu?",
                "Changanua na utoe ushauri bila kudhibiti simu",
                "Tumia zana na programu zinazohitajika, kisha hakiki matokeo",
                "Tekeleza kama kazi mara hii tu", "Jibu kwenye gumzo", "Ghairi na uhifadhi rasimu",
                "Kuna kiambatisho", "Ukichagua gumzo, kazi inayoendelea haitasitishwa.",
            )
        }
    }
}
