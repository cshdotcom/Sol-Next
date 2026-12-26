/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.i18n

import androidx.compose.runtime.Composable
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Zero-network offline 67-language UI dictionary loader backed by classpath JSON packs
 * (`sol_i18n/ui_<resourceKey>.json`). Loads each active language lazily once (~2 ms) and
 * works identically in Android runtime, Jetpack Compose, Views, notifications, and JVM unit tests.
 */
object SolCodexLocalePacks {
    private val cache = ConcurrentHashMap<String, Map<String, String>>()

    private fun parentResourceKey(lang: SolLanguage): String? = when (lang) {
        SolLanguage.ZH_HK -> SolLanguage.ZH_TW.resourceKey()
        SolLanguage.ES_419 -> SolLanguage.ES.resourceKey()
        SolLanguage.FR_CA -> SolLanguage.FR.resourceKey()
        SolLanguage.PT_PT -> SolLanguage.PT.resourceKey()
        else -> null
    }

    private fun loadPack(resourceKey: String): Map<String, String> = cache.computeIfAbsent(resourceKey) { key ->
        val raw = runCatching {
            SolCodexLocalePacks::class.java.classLoader
                ?.getResourceAsStream("sol_i18n/ui_$key.json")
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
        }.getOrNull() ?: return@computeIfAbsent emptyMap()
        runCatching {
            val obj = JSONObject(raw)
            val out = HashMap<String, String>(obj.length() * 2)
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = obj.optString(k, "")
                if (v.isNotEmpty()) out[k] = v
            }
            out
        }.getOrDefault(emptyMap())
    }

    fun lookup(lang: SolLanguage, zhKey: String): String? {
        if (lang == SolLanguage.ZH_CN || zhKey.isEmpty() || zhKey.length > 4096) return null
        loadPack(lang.resourceKey())[zhKey]?.let { return it }
        parentResourceKey(lang)?.let { parent ->
            loadPack(parent)[zhKey]?.let { return it }
        }
        return null
    }

    internal fun loadedKeysFor(lang: SolLanguage): Map<String, String> {
        val parent = parentResourceKey(lang)?.let(::loadPack).orEmpty()
        val own = loadPack(lang.resourceKey())
        if (parent.isEmpty()) return own
        if (own.isEmpty()) return parent
        return LinkedHashMap<String, String>(parent.size + own.size).apply {
            putAll(parent)
            putAll(own)
        }
    }
}

/**
 * **Zero-Blindspot Full-App 67-Language Localization Engine (`全应用 67 语种无死角切换引擎`)**.
 *
 * Bridges every screen, modal sheet, drawer, pet interaction, plugin plaza, social square, model studio,
 * account center, appearance sheet, and toolbox label reactively to [LocalSolLanguage] + [LocalSolStrings]:
 *  1. Exact 67-language offline packs ([SolCodexLocalePacks]) with regional variants taking precedence.
 *  2. Native (non-English-inherited) [SolStrings] core action terms + curated [PHRASE_MAP].
 *  3. Strictly anchored full-string regex translators (`^...$`) backed by localized templates across all 67 locales.
 *  4. Clean Simplified->Traditional converter for `ZH_TW` / `ZH_HK` when a dynamic string isn't explicitly listed.
 */
object SolZeroBlindspotLocalizer {

    private val PHRASE_MAP by lazy { buildPhraseMap() }
    private fun buildPhraseMap(): Map<String, Map<String, String>> = mapOf(
        // ---------- Settings & Top Navigation ----------
        "设置" to mapOf("zh-tw" to "設定", "en" to "Settings", "ja" to "設定", "ko" to "설정", "es" to "Ajustes", "fr" to "Paramètres", "de" to "Einstellungen", "pt" to "Configurações", "ru" to "Настройки", "ar" to "الإعدادات", "id" to "Pengaturan", "vi" to "Cài đặt", "th" to "การตั้งค่า", "hi" to "सेटिंग्स", "tr" to "Ayarlar", "it" to "Impostazioni"),
        "账号与模型服务" to mapOf("zh-tw" to "帳號與模型服務", "en" to "Account & AI Models", "ja" to "アカウントとAIモデル", "ko" to "계정 및 AI 모델", "es" to "Cuenta y Modelos IA", "fr" to "Compte et Modèles IA", "de" to "Konto & KI-Modelle", "pt" to "Conta e Modelos IA", "ru" to "Аккаунт и AI-модели", "ar" to "الحساب ونماذج الذكاء الاصطناعي", "id" to "Akun & Model AI", "vi" to "Tài khoản & Mô hình AI", "th" to "บัญชีและโมเดล AI", "hi" to "खाता और AI मॉडल", "tr" to "Hesap ve Yapay Zeka Modelleri", "it" to "Account e Modelli IA"),
        "开发者与效率扩展" to mapOf("zh-tw" to "開發者與效率擴展", "en" to "Developer & Productivity", "ja" to "開発者・生産性ツール", "ko" to "개발자 및 생산성", "es" to "Desarrollador y Productividad", "fr" to "Développeur et Productivité", "de" to "Entwickler & Produktivität", "pt" to "Desenvolvedor e Produtividade", "ru" to "Разработка и продуктивность", "ar" to "المطور والإنتاجية", "id" to "Pengembang & Produktivitas", "vi" to "Nhà phát triển & Năng suất", "th" to "นักพัฒนาและประสิทธิภาพ", "hi" to "डेवलपर और उत्पादकता", "tr" to "Geliştirici ve Verimlilik", "it" to "Sviluppatore e Produttività"),
        "开源插件生态与全球广场" to mapOf("zh-tw" to "開源外掛生態與全球廣場", "en" to "Open Plugins, Global Square & Toolbox", "ja" to "オープンプラグイン・広場・ツール", "ko" to "오픈 플러그인 · 글로벌 광장 · 도구", "es" to "Plugins, Plaza Global y Herramientas", "fr" to "Plugins, Place Globale et Outils", "de" to "Plugins, Global Plaza & Tools", "pt" to "Plugins, Praça Global e Ferramentas", "ru" to "Плагины, Глобальная площадь и Инструменты", "ar" to "الإضافات والساحة العالمية والأدوات", "id" to "Plugin Terbuka, Alun-Alun Global & Alat", "vi" to "Plugin mở, Quảng trường & Công cụ", "th" to "ปลั๊กอิน ลานสากล และเครื่องมือ", "hi" to "ओपन प्लगइन्स, ग्लोबल स्क्वायर और टूलबॉक्स", "tr" to "Eklentiler, Küresel Meydan ve Araçlar", "it" to "Plugin, Piazza Globale e Strumenti"),
        "语音识别与实时语音" to mapOf("zh-tw" to "語音辨識與即時語音", "en" to "Voice Recognition & Live Speech", "ja" to "音声認識・リアルタイム通話", "ko" to "음성 인식 및 실시간 음성", "es" to "Reconocimiento y Voz en Vivo", "fr" to "Reconnaissance et Voix en Direct", "de" to "Spracherkennung & Live-Stimme", "pt" to "Reconhecimento e Voz ao Vivo", "ru" to "Распознавание и живая речь", "ar" to "التعرف على الصوت والمحادثة الحية", "id" to "Pengenalan Suara & Suara Langsung", "vi" to "Nhận diện giọng nói & Trò chuyện trực tiếp", "th" to "การรู้จำเสียงและเสียงสด", "hi" to "आवाज पहचान और लाइव वॉयस", "tr" to "Ses Tanıma ve Canlı Konuşma", "it" to "Riconoscimento e Voce Live"),
        "3D 活体伴生伙伴与默认助手" to mapOf("zh-tw" to "3D 活體伴生夥伴與預設助手", "en" to "3D Living Pet & Default Assistant", "ja" to "3Dペット・デフォルトアシスタント", "ko" to "3D 반려 펫 및 기본 어시스턴트", "es" to "Mascota 3D y Asistente", "fr" to "Compagnon 3D et Assistant", "de" to "3D-Haustier & Assistent", "pt" to "Pet 3D e Assistente Padrão", "ru" to "3D-питомец и ассистент", "ar" to "الرفيق ثلاثي الأبعاد والمساعد", "id" to "Hewan 3D & Asisten Default", "vi" to "Thú cưng 3D & Trợ lý mặc định", "th" to "สัตว์เลี้ยง 3D และผู้ช่วยเริ่มต้น", "hi" to "3D पेट और डिफ़ॉल्ट सहायक", "tr" to "3D Evcil Hayvan ve Varsayılan Asistan", "it" to "Compagno 3D e Assistente Predefinito"),
        "自动化、记忆隐私与通用设置" to mapOf("zh-tw" to "自動化、記憶隱私與一般設定", "en" to "Automation, Privacy & General", "ja" to "自動化・プライバシー・一般", "ko" to "자동화 · 개인정보 · 일반", "es" to "Automatización, Privacidad y General", "fr" to "Automatisation, Confidentialité et Général", "de" to "Automatisierung, Datenschutz & Allgemein", "pt" to "Automação, Privacidade e Geral", "ru" to "Автоматизация, приватность и общие", "ar" to "الأتمتة والخصوصية والعامة", "id" to "Otomatisasi, Privasi & Umum", "vi" to "Tự động hóa, Quyền riêng tư & Chung", "th" to "อัตโนมัติ ความเป็นส่วนตัว และทั่วไป", "hi" to "ऑटोमेशन, गोपनीयता और सामान्य", "tr" to "Otomasyon, Gizlilik ve Genel", "it" to "Automazione, Privacy e Generali"),

        // ---------- Model States & Routing ----------
        "未配置模型" to mapOf("zh-tw" to "未設定模型", "en" to "No Model Configured", "ja" to "モデル未設定", "ko" to "모델 미설정", "es" to "Sin modelo", "fr" to "Aucun modèle", "de" to "Kein Modell", "pt" to "Sem modelo", "ru" to "Модель не задана", "ar" to "لم يُعدّ نموذج", "id" to "Model Belum Diatur", "vi" to "Chưa có mô hình", "th" to "ยังไม่ตั้งค่าโมเดล", "hi" to "कोई मॉडल सेट नहीं", "tr" to "Model Ayarlanmadı", "it" to "Nessun modello"),
        "请配置自有模型 API Key 或本地模型" to mapOf("zh-tw" to "請設定自有模型 API Key 或本機模型", "en" to "Please configure your own model API key or local model", "ja" to "APIキーまたはローカルモデルを設定してください", "ko" to "API 키 또는 로컬 모델을 설정해 주세요", "es" to "Configura tu clave API o modelo local", "fr" to "Configurez votre clé API ou un modèle local", "de" to "Bitte API-Schlüssel oder lokales Modell konfigurieren", "pt" to "Configure sua chave API ou modelo local", "ru" to "Настройте API-ключ или локальную модель", "ar" to "يرجى إعداد مفتاح API أو نموذج محلي", "id" to "Atur kunci API atau model lokal Anda"),
        "模型与多路路由中心" to mapOf("zh-tw" to "模型與多路路由中心", "en" to "Models & Multi-Route Hub", "ja" to "モデル・マルチ経路ハブ", "ko" to "모델 및 멀티 라우팅 허브", "es" to "Modelos y Enrutamiento", "fr" to "Modèles et Routage", "de" to "Modelle & Routing", "pt" to "Modelos e Roteamento", "ru" to "Модели и маршрутизация", "ar" to "النماذج والتوجيه الذكي", "id" to "Model & Hub Rute", "vi" to "Mô hình & Định tuyến", "th" to "โมเดลและการกำหนดเส้นทาง", "hi" to "मॉडल और मल्टी-रूट हब", "tr" to "Modeller ve Yönlendirme", "it" to "Modelli e Routing"),
        "内置服务接入与官方授权" to mapOf("zh-tw" to "內建服務接入與官方授權", "en" to "Built-in Services & Official OAuth", "ja" to "公式サービス連携 (OAuth)", "ko" to "내장 서비스 및 공식 OAuth", "es" to "Servicios Integrados y OAuth", "fr" to "Services Intégrés & OAuth", "de" to "Dienste & Offizielles OAuth", "pt" to "Serviços e OAuth Oficial", "ru" to "Сервисы и OAuth", "ar" to "الخدمات المدمجة وتفويض OAuth", "id" to "Layanan Bawaan & OAuth Resmi"),
        "生图与生视频模型配置" to mapOf("zh-tw" to "生圖與生影片模型設定", "en" to "Image & Video Generation Models", "ja" to "画像・動画生成モデル", "ko" to "이미지 및 비디오 생성 모델", "es" to "Modelos de Imagen y Video", "fr" to "Modèles Image & Vidéo", "de" to "Bild- & Videomodelle", "pt" to "Modelos de Imagem e Vídeo", "ru" to "Генерация фото и видео", "ar" to "نماذج توليد الصور والفيديو", "id" to "Model Gambar & Video"),
        "模型与聚合网关" to mapOf("zh-tw" to "模型與聚合閘道", "en" to "Models & Multi-Route Gateways", "ja" to "モデル・ゲートウェイ設定", "ko" to "모델 및 게이트웨이", "es" to "Modelos y Pasarelas", "fr" to "Modèles et Passerelles", "de" to "Modelle & Gateways", "pt" to "Modelos e Gateways", "ru" to "Модели и шлюзы", "ar" to "النماذج والبوابات", "id" to "Model & Gateway"),
        "测速查余额" to mapOf("zh-tw" to "測速查餘額", "en" to "Test & Balance", "ja" to "テスト・残高", "ko" to "테스트·잔액", "es" to "Probar y Saldo", "fr" to "Test & Solde", "de" to "Test & Guthaben", "pt" to "Testar e Saldo", "ru" to "Тест и баланс", "ar" to "اختبار ورصيد", "id" to "Tes & Saldo"),
        "测试并查余额" to mapOf("zh-tw" to "測試並查餘額", "en" to "Test & Check Balance", "ja" to "接続テスト・残高確認", "ko" to "연결 테스트 및 잔액 조회", "es" to "Probar y Consultar Saldo", "fr" to "Tester et Voir le Solde", "de" to "Testen & Guthaben prüfen", "pt" to "Testar e Ver Saldo", "ru" to "Тест и баланс", "ar" to "اختبار الاتصال والرصيد", "id" to "Tes Koneksi & Cek Saldo"),
        "只换模型名" to mapOf("zh-tw" to "只換模型名", "en" to "Swap Model ID", "ja" to "モデル名変更", "ko" to "모델명만 변경", "es" to "Cambiar Modelo", "fr" to "Changer Modèle", "de" to "Modell tauschen", "pt" to "Trocar Modelo", "ru" to "Сменить модель", "ar" to "تبديل النموذج", "id" to "Ganti Model"),
        "订阅 + API 混合掺用模式" to mapOf("zh-tw" to "訂閱 + API 混合摻用模式", "en" to "Hybrid Subscription + API Co-Routing", "ja" to "サブスク＋APIハイブリッド併用", "ko" to "구독 + API 하이브리드 혼합 모드", "es" to "Modo Híbrido Suscripción + API", "fr" to "Routage Hybride Abonnement + API", "de" to "Hybrid-Modus: Abo + API", "pt" to "Modo Híbrido Assinatura + API", "ru" to "Гибрид: Подписка + API", "ar" to "الوضع الهجين: اشتراك + API", "id" to "Mode Hibrida Langganan + API"),
        "关闭（单路）" to mapOf("zh-tw" to "關閉（單路）", "en" to "Off (Single)", "ja" to "オフ（単一）", "ko" to "끄기 (단일)", "es" to "Desactivado", "fr" to "Désactivé", "de" to "Aus", "pt" to "Desativado", "ru" to "Выкл", "ar" to "إيقاف", "id" to "Mati"),
        "订阅优先 · API 兜底" to mapOf("zh-tw" to "訂閱優先 · API 兜底", "en" to "Sub First · API Fallback", "ja" to "サブスク優先・API予備", "ko" to "구독 우선 · API 백업", "es" to "Suscripción + Respaldo API", "fr" to "Abo d'abord · API Secours", "de" to "Abo zuerst · API-Backup", "pt" to "Assinatura + Backup API", "ru" to "Подписка + API резерв", "ar" to "الاشتراك أولاً + احتياط API", "id" to "Langganan Utama · API Cadangan"),
        "智能分流（深度订阅/极速API）" to mapOf("zh-tw" to "智慧分流（深度訂閱/極速API）", "en" to "Smart Split (Deep=Sub / Fast=API)", "ja" to "スマート振分(深考サブスク/高速API)", "ko" to "스마트 분배 (심층=구독 / 고속=API)", "es" to "División Inteligente (Sub/API)", "fr" to "Répartition Intelligente", "de" to "Smart-Split (Abo/API)", "pt" to "Divisão Inteligente", "ru" to "Умное разделение (Подписка/API)", "ar" to "توزيع ذكي (اشتراك/API)", "id" to "Bagi Cerdas (Langganan/API)"),
        "API 优先 · 订阅兜底" to mapOf("zh-tw" to "API 優先 · 訂閱兜底", "en" to "API First · Sub Fallback", "ja" to "API優先・サブスク予備", "ko" to "API 우선 · 구독 백업", "es" to "API Primero · Respaldo Sub", "fr" to "API d'abord · Abo Secours", "de" to "API zuerst · Abo-Backup", "pt" to "API Primeiro · Backup Assinatura", "ru" to "API + резерв подписки", "ar" to "API أولاً + احتياط الاشتراك", "id" to "API Utama · Langganan Cadangan"),
        "添加模型服务商" to mapOf("zh-tw" to "新增模型服務商", "en" to "Add AI Provider", "ja" to "AIプロバイダーを追加", "ko" to "AI 제공자 추가", "es" to "Añadir Proveedor IA", "fr" to "Ajouter un Fournisseur IA", "de" to "KI-Anbieter hinzufügen", "pt" to "Adicionar Provedor IA", "ru" to "Добавить провайдера ИИ", "ar" to "إضافة مزود ذكاء اصطناعي", "id" to "Tambah Penyedia AI"),
        "编辑模型服务商" to mapOf("zh-tw" to "編輯模型服務商", "en" to "Edit AI Provider", "ja" to "AIプロバイダーを編集", "ko" to "AI 제공자 편집", "es" to "Editar Proveedor IA", "fr" to "Modifier le Fournisseur IA", "de" to "KI-Anbieter bearbeiten", "pt" to "Editar Provedor IA", "ru" to "Редактировать провайдера", "ar" to "تعديل مزود الذكاء الاصطناعي", "id" to "Edit Penyedia AI"),
        "极速模式" to mapOf("zh-tw" to "極速模式", "en" to "Fast", "ja" to "高速", "ko" to "고속", "es" to "Rápido", "fr" to "Rapide", "de" to "Schnell", "pt" to "Rápido", "ru" to "Быстро", "ar" to "سريع", "id" to "Cepat"),
        "标准模式" to mapOf("zh-tw" to "標準模式", "en" to "Balanced", "ja" to "標準", "ko" to "표준", "es" to "Equilibrado", "fr" to "Équilibré", "de" to "Ausgewogen", "pt" to "Equilibrado", "ru" to "Баланс", "ar" to "متوازن", "id" to "Seimbang"),
        "深度模式" to mapOf("zh-tw" to "深度模式", "en" to "Deep", "ja" to "深考", "ko" to "심층", "es" to "Profundo", "fr" to "Approfondi", "de" to "Tiefgehend", "pt" to "Profundo", "ru" to "Глубокий", "ar" to "عميق", "id" to "Mendalam"),

        // ---------- Account Center & Passwords ----------
        "Sol Next 账号中心" to mapOf("zh-tw" to "Sol Next 帳號中心", "en" to "Sol Next Account Center", "ja" to "Sol Next アカウントセンター", "ko" to "Sol Next 계정 센터", "es" to "Centro de Cuenta Sol Next", "fr" to "Centre de Compte Sol Next", "de" to "Sol Next Kontocenter", "pt" to "Central da Conta Sol Next", "ru" to "Центр аккаунта Sol Next", "ar" to "مركز حساب Sol Next", "id" to "Pusat Akun Sol Next", "vi" to "Trung tâm tài khoản Sol Next", "th" to "ศูนย์บัญชี Sol Next", "hi" to "Sol Next खाता केंद्र", "tr" to "Sol Next Hesap Merkezi", "it" to "Centro Account Sol Next"),
        "修改昵称" to mapOf("zh-tw" to "修改暱稱", "en" to "Edit Display Name", "ja" to "ニックネーム変更", "ko" to "닉네임 변경", "es" to "Cambiar Nombre", "fr" to "Modifier le Pseudo", "de" to "Namen ändern", "pt" to "Alterar Nome", "ru" to "Изменить имя", "ar" to "تعديل الاسم", "id" to "Ubah Nama", "vi" to "Đổi tên hiển thị", "th" to "เปลี่ยนชื่อเล่น", "hi" to "नाम बदलें", "tr" to "Takma Adı Düzenle", "it" to "Modifica Nome"),
        "修改密码" to mapOf("zh-tw" to "修改密碼", "en" to "Change Password", "ja" to "パスワード変更", "ko" to "비밀번호 변경", "es" to "Cambiar Contraseña", "fr" to "Changer le Mot de Passe", "de" to "Passwort ändern", "pt" to "Alterar Senha", "ru" to "Сменить пароль", "ar" to "تغيير كلمة المرور", "id" to "Ubah Kata Sandi", "vi" to "Đổi mật khẩu", "th" to "เปลี่ยนรหัสผ่าน", "hi" to "पासवर्ड बदलें", "tr" to "Şifre Değiştir", "it" to "Cambia Password"),
        "模型与订阅" to mapOf("zh-tw" to "模型與訂閱", "en" to "Models & Subscriptions", "ja" to "モデルとサブスク", "ko" to "모델 및 구독", "es" to "Modelos y Suscripciones", "fr" to "Modèles et Abonnements", "de" to "Modelle & Abos", "pt" to "Modelos e Assinaturas", "ru" to "Модели и подписки", "ar" to "النماذج والاشتراكات", "id" to "Model & Langganan", "vi" to "Mô hình & Gói đăng ký", "th" to "โมเดลและการสมัครสมาชิก", "hi" to "मॉडल और सदस्यता", "tr" to "Modeller ve Abonelikler", "it" to "Modelli e Abbonamenti"),
        "应用设置" to mapOf("zh-tw" to "應用程式設定", "en" to "Settings", "ja" to "設定", "ko" to "설정", "es" to "Ajustes", "fr" to "Paramètres", "de" to "Einstellungen", "pt" to "Configurações", "ru" to "Настройки", "ar" to "الإعدادات", "id" to "Pengaturan", "vi" to "Cài đặt", "th" to "การตั้งค่า", "hi" to "सेटिंग्स", "tr" to "Ayarlar", "it" to "Impostazioni"),
        "退出登录" to mapOf("zh-tw" to "登出", "en" to "Sign Out", "ja" to "ログアウト", "ko" to "로그아웃", "es" to "Cerrar Sesión", "fr" to "Déconnexion", "de" to "Abmelden", "pt" to "Sair", "ru" to "Выйти", "ar" to "تسجيل الخروج", "id" to "Keluar", "vi" to "Đăng xuất", "th" to "ออกจากระบบ", "hi" to "साइन आउट", "tr" to "Çıkış Yap", "it" to "Esci"),
        "完成" to mapOf("zh-tw" to "完成", "en" to "Done", "ja" to "完了", "ko" to "완료", "es" to "Listo", "fr" to "Terminé", "de" to "Fertig", "pt" to "Concluído", "ru" to "Готово", "ar" to "تم", "id" to "Selesai", "vi" to "Xong", "th" to "เสร็จสิ้น", "hi" to "पूर्ण", "tr" to "Tamam", "it" to "Fine"),
        "永久注销此账号" to mapOf("zh-tw" to "永久註銷此帳號", "en" to "Permanently Delete Account", "ja" to "アカウントを完全削除", "ko" to "계정 영구 삭제", "es" to "Eliminar Cuenta Permanentemente", "fr" to "Supprimer Définitivement le Compte", "de" to "Konto dauerhaft löschen", "pt" to "Excluir Conta Permanentemente", "ru" to "Удалить аккаунт навсегда", "ar" to "حذف الحساب نهائياً", "id" to "Hapus Akun Permanen", "vi" to "Xóa tài khoản vĩnh viễn", "th" to "ลบบัญชีอย่างถาวร", "hi" to "खाता स्थायी रूप से हटाएं", "tr" to "Hesabı Kalıcı Olarak Sil", "it" to "Elimina Account Definitivamente"),
        "邮箱账号" to mapOf("zh-tw" to "電子郵件", "en" to "Email", "ja" to "メール", "ko" to "이메일", "es" to "Correo", "fr" to "E-mail", "de" to "E-Mail", "pt" to "E-mail", "ru" to "Почта", "ar" to "البريد الإلكتروني", "id" to "Email", "vi" to "Email", "th" to "อีเมล", "hi" to "ईमेल", "tr" to "E-posta", "it" to "Email"),
        "已登录 · 可在模型设置中自由接入自有模型或本地模型" to mapOf("zh-tw" to "已登入 · 可在模型設定中自由接入自有模型或本機模型", "en" to "Signed in · Connect your own API or local models anytime in Model Settings", "ja" to "ログイン済 · モデル設定から独自APIやローカルモデルを自由に連携できます", "ko" to "로그인됨 · 모델 설정에서 자체 API 또는 로컬 모델을 자유롭게 연결하세요", "es" to "Sesión iniciada · Conecta tus propios modelos API o locales en Ajustes", "fr" to "Connecté · Ajoutez vos propres modèles API ou locaux dans les Paramètres", "de" to "Angemeldet · Eigene API- oder lokale Modelle jederzeit in den Einstellungen verbinden", "pt" to "Conectado · Conecte seus próprios modelos API ou locais em Configurações", "ru" to "Вход выполнен · Подключите свои API или локальные модели в настройках", "ar" to "تم تسجيل الدخول · اربط نماذج API أو النماذج المحلية بحرية من الإعدادات", "id" to "Masuk · Hubungkan model API atau lokal Anda di Pengaturan Model"),
        "登录或注册账号" to mapOf("zh-tw" to "登入或註冊帳號", "en" to "Sign In or Register", "ja" to "ログインまたは登録", "ko" to "로그인 또는 가입", "es" to "Iniciar Sesión o Registrarse", "fr" to "Se Connecter ou S'inscrire", "de" to "Anmelden oder Registrieren", "pt" to "Entrar ou Cadastrar", "ru" to "Войти или зарегистрироваться", "ar" to "تسجيل الدخول أو إنشاء حساب", "id" to "Masuk atau Daftar"),
        "登录" to mapOf("zh-tw" to "登入", "en" to "Sign In", "ja" to "ログイン", "ko" to "로그인", "es" to "Iniciar Sesión", "fr" to "Connexion", "de" to "Anmelden", "pt" to "Entrar", "ru" to "Войти", "ar" to "تسجيل الدخول", "id" to "Masuk", "vi" to "Đăng nhập", "th" to "เข้าสู่ระบบ", "hi" to "साइन इन", "tr" to "Giriş Yap", "it" to "Accedi"),
        "账号中心" to mapOf("zh-tw" to "帳號中心", "en" to "Account", "ja" to "アカウント", "ko" to "계정", "es" to "Cuenta", "fr" to "Compte", "de" to "Konto", "pt" to "Conta", "ru" to "Аккаунт", "ar" to "الحساب", "id" to "Akun", "vi" to "Tài khoản", "th" to "บัญชี", "hi" to "खाता", "tr" to "Hesap", "it" to "Account"),
        "显示密码" to mapOf("zh-tw" to "顯示密碼", "en" to "Show password", "ja" to "パスワードを表示", "ko" to "비밀번호 표시", "es" to "Mostrar contraseña", "fr" to "Afficher le mot de passe", "de" to "Passwort anzeigen", "pt" to "Mostrar senha", "ru" to "Показать пароль", "ar" to "إظهار كلمة المرور", "id" to "Tampilkan sandi", "vi" to "Hiện mật khẩu", "th" to "แสดงรหัสผ่าน", "hi" to "पासवर्ड दिखाएं", "tr" to "Şifreyi göster", "it" to "Mostra password"),
        "隐藏密码" to mapOf("zh-tw" to "隱藏密碼", "en" to "Hide password", "ja" to "パスワードを隠す", "ko" to "비밀번호 숨기기", "es" to "Ocultar contraseña", "fr" to "Masquer le mot de passe", "de" to "Passwort verbergen", "pt" to "Ocultar senha", "ru" to "Скрыть пароль", "ar" to "إخفاء كلمة المرور", "id" to "Sembunyikan sandi", "vi" to "Ẩn mật khẩu", "th" to "ซ่อนรหัสผ่าน", "hi" to "पासवर्ड छिपाएं", "tr" to "Şifreyi gizle", "it" to "Nascondi password"),
        "密码强度：强（安全性高）" to mapOf("zh-tw" to "密碼強度：強（安全性高）", "en" to "Password strength: Strong", "ja" to "パスワード強度：強（高い安全性）", "ko" to "비밀번호 강도: 강함", "es" to "Seguridad de contraseña: Alta", "fr" to "Force du mot de passe : Forte", "de" to "Passwortstärke: Stark", "pt" to "Força da senha: Forte", "ru" to "Надежность пароля: Высокая", "ar" to "قوة كلمة المرور: قوية", "id" to "Kekuatan sandi: Kuat", "vi" to "Độ mạnh mật khẩu: Mạnh", "th" to "ความแข็งแรงรหัสผ่าน: แข็งแรง", "hi" to "पासवर्ड शक्ति: मजबूत", "tr" to "Şifre gücü: Güçlü", "it" to "Sicurezza password: Alta"),
        "密码强度：中（可进一步加入大小写或符号）" to mapOf("zh-tw" to "密碼強度：中（可進一步加入大小寫或符號）", "en" to "Password strength: Medium (add mixed case or symbols)", "ja" to "パスワード強度：中（大文字・記号の追加を推奨）", "ko" to "비밀번호 강도: 보통 (대소문자/기호 추가 권장)", "es" to "Seguridad: Media (añade mayúsculas o símbolos)", "fr" to "Force : Moyenne (ajoutez majuscules ou symboles)", "de" to "Passwortstärke: Mittel (Großbuchstaben/Symbole ergänzen)", "pt" to "Força: Média (adicione maiúsculas ou símbolos)", "ru" to "Надежность: Средняя (добавьте символы)", "ar" to "قوة كلمة المرور: متوسطة", "id" to "Kekuatan sandi: Sedang", "vi" to "Độ mạnh mật khẩu: Trung bình", "th" to "ความแข็งแรงรหัสผ่าน: ปานกลาง", "hi" to "पासवर्ड शक्ति: मध्यम", "tr" to "Şifre gücü: Orta", "it" to "Sicurezza password: Media"),
        "密码强度：弱（建议至少 8 位并包含字母与数字）" to mapOf("zh-tw" to "密碼強度：弱（建議至少 8 位並包含字母與數字）", "en" to "Password strength: Weak (use 8+ letters & numbers)", "ja" to "パスワード強度：弱（8文字以上の英数字を推奨）", "ko" to "비밀번호 강도: 약함 (8자 이상 영문+숫자 권장)", "es" to "Seguridad: Débil (mín. 8 letras y números)", "fr" to "Force : Faible (8+ lettres et chiffres conseillés)", "de" to "Passwortstärke: Schwach (mind. 8 Zeichen)", "pt" to "Força: Fraca (use 8+ letras e números)", "ru" to "Надежность: Слабая (минимум 8 символов)", "ar" to "قوة كلمة المرور: ضعيفة", "id" to "Kekuatan sandi: Lemah", "vi" to "Độ mạnh mật khẩu: Yếu", "th" to "ความแข็งแรงรหัสผ่าน: อ่อน", "hi" to "पासवर्ड शक्ति: कमजोर", "tr" to "Şifre gücü: Zayıf", "it" to "Sicurezza password: Debole"),
        "密码强度：强" to mapOf("zh-tw" to "密碼強度：強", "en" to "Strength: Strong", "ja" to "強度：強", "ko" to "강도: 강함", "es" to "Fuerza: Alta", "fr" to "Force : Forte", "de" to "Stärke: Stark", "ru" to "Надежность: Высокая", "ar" to "القوة: قوية"),
        "密码强度：中" to mapOf("zh-tw" to "密碼強度：中", "en" to "Strength: Medium", "ja" to "強度：中", "ko" to "강도: 보통", "es" to "Fuerza: Media", "fr" to "Force : Moyenne", "de" to "Stärke: Mittel", "ru" to "Надежность: Средняя", "ar" to "القوة: متوسطة"),
        "密码强度：弱" to mapOf("zh-tw" to "密碼強度：弱", "en" to "Strength: Weak", "ja" to "強度：弱", "ko" to "강도: 약함", "es" to "Fuerza: Débil", "fr" to "Force : Faible", "de" to "Stärke: Schwach", "ru" to "Надежность: Слабая", "ar" to "القوة: ضعيفة"),

        // ---------- Appearance, Language & About ----------
        "外观、多语言与关于" to mapOf("zh-tw" to "外觀、多語言與關於", "en" to "Appearance, Language & About", "ja" to "外観・言語・アプリについて", "ko" to "화면 · 언어 · 정보", "es" to "Apariencia, Idioma y Acerca de", "fr" to "Apparence, Langue et À propos", "de" to "Darstellung, Sprache & Über", "pt" to "Aparência, Idioma e Sobre", "ru" to "Внешний вид, язык и о приложении", "ar" to "المظهر واللغة وحول التطبيق", "id" to "Tampilan, Bahasa & Tentang", "vi" to "Giao diện, Ngôn ngữ & Giới thiệu", "th" to "รูปลักษณ์ ภาษา และเกี่ยวกับ", "hi" to "रूप, भाषा और परिचय", "tr" to "Görünüm, Dil ve Hakkında", "it" to "Aspetto, Lingua e Info"),
        "浅色" to mapOf("zh-tw" to "淺色", "en" to "Light", "ja" to "ライト", "ko" to "라이트", "es" to "Claro", "fr" to "Clair", "de" to "Hell", "pt" to "Claro", "ru" to "Светлая", "ar" to "فاتح", "id" to "Terang", "vi" to "Sáng", "th" to "สว่าง", "hi" to "हल्का", "tr" to "Açık", "it" to "Chiaro"),
        "深色" to mapOf("zh-tw" to "深色", "en" to "Dark", "ja" to "ダーク", "ko" to "다크", "es" to "Oscuro", "fr" to "Sombre", "de" to "Dunkel", "pt" to "Escuro", "ru" to "Тёмная", "ar" to "داكن", "id" to "Gelap", "vi" to "Tối", "th" to "มืด", "hi" to "गहरा", "tr" to "Koyu", "it" to "Scuro"),
        "跟随系统" to mapOf("zh-tw" to "跟隨系統", "en" to "System", "ja" to "システムに合わせる", "ko" to "시스템 설정", "es" to "Sistema", "fr" to "Système", "de" to "System", "pt" to "Sistema", "ru" to "Системная", "ar" to "تلقائي (النظام)", "id" to "Sistem", "vi" to "Theo hệ thống", "th" to "ตามระบบ", "hi" to "सिस्टम डिफ़ॉल्ट", "tr" to "Sistem", "it" to "Sistema"),
        "版本与软件更新" to mapOf("zh-tw" to "版本與軟體更新", "en" to "Version & Software Updates", "ja" to "バージョンと更新", "ko" to "버전 및 소프트웨어 업데이트", "es" to "Versión y Actualizaciones", "fr" to "Version et Mises à Jour", "de" to "Version & Updates", "pt" to "Versão e Atualizações", "ru" to "Версия и обновления", "ar" to "الإصدار وتحديثات التطبيق", "id" to "Versi & Pembaruan", "vi" to "Phiên bản & Cập nhật", "th" to "เวอร์ชันและการอัปเดต", "hi" to "संस्करण और अपडेट", "tr" to "Sürüm ve Güncellemeler", "it" to "Versione e Aggiornamenti"),
        "检查更新" to mapOf("zh-tw" to "檢查更新", "en" to "Check for Updates", "ja" to "更新を確認", "ko" to "업데이트 확인", "es" to "Buscar Actualizaciones", "fr" to "Vérifier les Mises à Jour", "de" to "Nach Updates suchen", "pt" to "Verificar Atualizações", "ru" to "Проверить обновления", "ar" to "التحقق من التحديثات", "id" to "Periksa Pembaruan", "vi" to "Kiểm tra cập nhật", "th" to "ตรวจสอบอัปเดต", "hi" to "अपडेट जांचें", "tr" to "Güncellemeleri Denetle", "it" to "Verifica Aggiornamenti"),
        "检查更新中" to mapOf("zh-tw" to "檢查更新中", "en" to "Checking…", "ja" to "確認中…", "ko" to "확인 중…", "es" to "Buscando…", "fr" to "Vérification…", "de" to "Prüfe…", "pt" to "Verificando…", "ru" to "Проверка…", "ar" to "جارٍ التحقق…", "id" to "Memeriksa…"),
        "检查中…" to mapOf("zh-tw" to "檢查中…", "en" to "Checking…", "ja" to "確認中…", "ko" to "확인 중…", "es" to "Buscando…", "fr" to "Vérification…", "de" to "Prüfe…", "pt" to "Verificando…", "ru" to "Проверка…", "ar" to "جارٍ التحقق…", "id" to "Memeriksa…"),
        "立即更新" to mapOf("zh-tw" to "立即更新", "en" to "Update Now", "ja" to "今すぐ更新", "ko" to "지금 업데이트", "es" to "Actualizar Ahora", "fr" to "Mettre à Jour", "de" to "Jetzt aktualisieren", "pt" to "Atualizar Agora", "ru" to "Обновить сейчас", "ar" to "تحديث الآن", "id" to "Perbarui Sekarang"),
        "关于与联系作者" to mapOf("zh-tw" to "關於與聯絡作者", "en" to "About & Contact Author", "ja" to "アプリ情報・開発者連絡先", "ko" to "정보 및 개발자 문의", "es" to "Acerca de y Contacto", "fr" to "À propos et Contact", "de" to "Über & Kontakt", "pt" to "Sobre e Contato", "ru" to "О приложении и автор", "ar" to "حول التطبيق والتواصل", "id" to "Tentang & Kontak", "vi" to "Giới thiệu & Liên hệ", "th" to "เกี่ยวกับและติดต่อผู้พัฒนา", "hi" to "परिचय और संपर्क", "tr" to "Hakkında ve İletişim", "it" to "Info e Contatti"),
        "本机加速自检" to mapOf("zh-tw" to "本機加速自檢", "en" to "Hardware Acceleration Check", "ja" to "ハードウェア加速診断", "ko" to "하드웨어 가속 자가진단", "es" to "Diagnóstico de Aceleración", "fr" to "Diagnostic d'Accélération", "de" to "Hardware-Selbsttest", "pt" to "Diagnóstico de Aceleração", "ru" to "Диагностика ускорения", "ar" to "فحص تسريع العتاد", "id" to "Cek Akselerasi Perangkat"),
        "收起本机自检" to mapOf("zh-tw" to "收合本機自檢", "en" to "Hide Diagnostics", "ja" to "診断を閉じる", "ko" to "진단 접기", "es" to "Ocultar Diagnóstico", "fr" to "Masquer le Diagnostic", "de" to "Diagnose ausblenden", "pt" to "Ocultar Diagnóstico", "ru" to "Скрыть диагностику", "ar" to "إخفاء الفحص", "id" to "Tutup Diagnostik"),

        // ---------- All Settings Rows, Subtitles & Status Badges ----------
        "扩展连接与工具" to mapOf("zh-tw" to "擴展連接與工具", "en" to "Connectors & Messaging Bridges", "ja" to "連携・メッセージブリッジ", "ko" to "확장 연결 및 도구", "es" to "Conectores y Herramientas", "fr" to "Connecteurs et Outils", "de" to "Konnektoren & Werkzeuge", "pt" to "Conectores e Ferramentas", "ru" to "Коннекторы и инструменты", "ar" to "الموصلات والأدوات", "id" to "Konektor & Alat"),
        "外部软件调用接口" to mapOf("zh-tw" to "外部軟體呼叫介面", "en" to "External App API Bridge", "ja" to "外部アプリ連携API", "ko" to "외부 앱 호출 API", "es" to "API para Apps Externas", "fr" to "API d'Apps Externes", "de" to "Externe App-API", "ru" to "API для внешних приложений", "ar" to "واجهة ربط التطبيقات الخارجية", "id" to "API Aplikasi Eksternal"),
        "做软件专用模型与工作台" to mapOf("zh-tw" to "做軟體專用模型與工作台", "en" to "Coding Models & Dev Workbench", "ja" to "開発専用モデル・ワークベンチ", "ko" to "개발 전용 모델 및 워크벤치", "es" to "Modelos de Código y Taller", "fr" to "Modèles Code & Atelier", "de" to "Coding-Modelle & Workbench", "ru" to "Модели для разработки", "ar" to "نماذج البرمجة وبيئة العمل", "id" to "Model Coding & Workbench"),
        "电脑远程编程中枢" to mapOf("zh-tw" to "電腦遠端程式設計中樞", "en" to "Remote Desktop Coding Hub", "ja" to "PCリモート開発ハブ", "ko" to "PC 원격 코딩 허브", "es" to "Hub de Código Remoto PC", "fr" to "Hub de Codage PC Distant", "de" to "Remote-PC Coding-Hub", "ru" to "Удалённая разработка на ПК", "ar" to "مركز البرمجة عن بُعد", "id" to "Hub Coding PC Jarak Jauh"),
        "GitHub 仓库协作" to mapOf("zh-tw" to "GitHub 倉庫協作", "en" to "GitHub Repositories", "ja" to "GitHubリポジトリ連携", "ko" to "GitHub 저장소 협업", "es" to "Repositorios GitHub", "fr" to "Dépôts GitHub", "de" to "GitHub-Repositories", "ru" to "Репозитории GitHub", "ar" to "مستودعات GitHub", "id" to "Repositori GitHub"),
        "个人知识库与技能" to mapOf("zh-tw" to "個人知識庫與技能", "en" to "Knowledge Vault & Skills", "ja" to "ナレッジベース・スキル", "ko" to "개인 지식 창고 및 스킬", "es" to "Bóveda de Conocimiento y Skills", "fr" to "Base de Connaissances & Skills", "de" to "Wissensdatenbank & Skills", "ru" to "База знаний и навыки", "ar" to "خزنة المعرفة والمهارات", "id" to "Brankas Pengetahuan & Skill"),
        "Sol 效率工坊" to mapOf("zh-tw" to "Sol 效率工坊", "en" to "Sol Productivity Studio", "ja" to "Sol 生産性スタジオ", "ko" to "Sol 생산성 스튜디오", "es" to "Estudio de Productividad Sol", "fr" to "Studio de Productivité Sol", "de" to "Sol Produktivitäts-Studio", "ru" to "Студия продуктивности Sol", "ar" to "استوديو إنتاجية Sol", "id" to "Studio Produktivitas Sol"),
        "开源插件广场" to mapOf("zh-tw" to "開源外掛廣場", "en" to "Open-Source Plugin Plaza", "ja" to "オープンソース・プラグイン広場", "ko" to "오픈소스 플러그인 광장", "es" to "Plaza de Plugins Abiertos", "fr" to "Place des Plugins Open-Source", "de" to "Open-Source Plugin-Plaza", "pt" to "Praça de Plugins Open-Source", "ru" to "Магазин открытых плагинов", "ar" to "ساحة الإضافات مفتوحة المصدر", "id" to "Plaza Plugin Open-Source"),
        "Sol 全球广场 & 碰一碰交友" to mapOf("zh-tw" to "Sol 全球廣場 & 碰一碰交友", "en" to "Sol Global Square & Bump-to-Friend", "ja" to "Sol グローバル広場・タッチ友達追加", "ko" to "Sol 글로벌 광장 & 터치 친구 추가", "es" to "Plaza Global Sol y Amigos NFC", "fr" to "Place Globale Sol & Rencontre NFC", "de" to "Sol Global Plaza & NFC-Freunde", "pt" to "Praça Global Sol e Amigos NFC", "ru" to "Глобальная площадь Sol и друзья NFC", "ar" to "ساحة Sol العالمية والتعارف باللمس", "id" to "Alun-Alun Global Sol & Teman Sentuh"),
        "AI 迁移 · Token 检测 · 隐私卫士" to mapOf("zh-tw" to "AI 遷移 · Token 檢測 · 隱私衛士", "en" to "AI Migration · Token Auditor · Privacy Guard", "ja" to "AI移行・トークン監査・プライバシー保護", "ko" to "AI 마이그레이션 · 토큰 감사 · 개인정보 보호", "es" to "Migración IA · Auditor Tokens · Privacidad", "fr" to "Migration IA · Audit Tokens · Vie Privée", "de" to "KI-Migration · Token-Audit · Datenschutz", "pt" to "Migração IA · Auditor Tokens · Privacidade", "ru" to "Миграция ИИ · Аудит токенов · Приватность", "ar" to "نقل المحادثات · مدقق التوكن · حارس الخصوصية", "id" to "Migrasi AI · Audit Token · Penjaga Privasi"),
        "语音识别与实时语音工坊" to mapOf("zh-tw" to "語音辨識與即時語音工坊", "en" to "ASR & Realtime Voice Studio", "ja" to "音声認識・ライブ音声スタジオ", "ko" to "음성 인식 및 실시간 음성 스튜디오", "es" to "Estudio de Voz en Vivo y ASR", "fr" to "Studio ASR & Voix en Direct", "de" to "Spracherkennung & Live-Voice", "ru" to "Студия распознавания и живой речи", "ar" to "استوديو الصوت المباشر", "id" to "Studio ASR & Suara Langsung"),
        "任务播报与 AI 智能电话" to mapOf("zh-tw" to "任務播報與 AI 智慧電話", "en" to "Voice Narration & AI Phone Calls", "ja" to "音声ガイド・AIスマート通話", "ko" to "작업 안내 및 AI 스마트 통화", "es" to "Narración y Llamadas IA", "fr" to "Annonce Vocale & Appels IA", "de" to "Sprachausgabe & KI-Anrufe", "ru" to "Озвучка задач и AI-звонки", "ar" to "السرد الصوتي ومكالمات الذكاء الاصطناعي", "id" to "Narasi Tugas & Panggilan AI"),
        "通知语音朗读" to mapOf("zh-tw" to "通知語音朗讀", "en" to "Notification Voice Readout", "ja" to "通知の音声読み上げ", "ko" to "알림 음성 읽기", "es" to "Lectura de Notificaciones", "fr" to "Lecture Vocale des Notifications", "de" to "Benachrichtigungen vorlesen", "ru" to "Озвучка уведомлений", "ar" to "قراءة الإشعارات صوتياً", "id" to "Pembacaan Notifikasi Suara"),
        "GKD 智能跳过广告" to mapOf("zh-tw" to "GKD 智慧跳過廣告", "en" to "GKD Smart Ad Skip", "ja" to "GKD スマート広告スキップ", "ko" to "GKD 스마트 광고 건너뛰기", "es" to "GKD Saltar Anuncios", "fr" to "GKD Ignorer les Pubs", "de" to "GKD Werbe-Überspringer", "ru" to "GKD Умный пропуск рекламы", "ar" to "GKD تخطي الإعلانات الذكي", "id" to "GKD Lewati Iklan Cerdas"),
        "全局 3D 宠物悬浮窗（可随时关闭）" to mapOf("zh-tw" to "全域 3D 寵物懸浮窗（可隨時關閉）", "en" to "Global 3D Floating Pet Overlay (Toggle Anytime)", "ja" to "グローバル3Dペット常駐（いつでもオフ可）", "ko" to "전역 3D 플로팅 펫 (언제든 끄기 가능)", "es" to "Mascota Flotante 3D Global (Opcional)", "fr" to "Compagnon 3D Flottant Global (Désactivable)", "de" to "Globales 3D-Haustier-Overlay (Jederzeit aus)", "pt" to "Pet Flutuante 3D Global (Desativável)", "ru" to "Плавающий 3D-питомец (можно отключить)", "ar" to "الرفيق ثلاثي الأبعاد العائم (قابل للإيقاف)", "id" to "Overlay Hewan 3D Global (Dapat Dimatikan)"),
        "系统默认数字助手设置" to mapOf("zh-tw" to "系統預設數位助手設定", "en" to "System Default Digital Assistant", "ja" to "システム標準デジタルアシスタント", "ko" to "시스템 기본 디지털 어시스턴트", "es" to "Asistente Digital Predeterminado", "fr" to "Assistant Numérique par Défaut", "de" to "Standard-Digitalassistent", "ru" to "Системный ассистент по умолчанию", "ar" to "المساعد الرقمي الافتراضي للنظام", "id" to "Asisten Digital Default Sistem"),
        "虚拟屏与执行加速" to mapOf("zh-tw" to "虛擬屏與執行加速", "en" to "Virtual Display & Speed Boost", "ja" to "仮想ディスプレイ・高速実行", "ko" to "가상 화면 및 실행 가속", "es" to "Pantalla Virtual y Aceleración", "fr" to "Écran Virtuel & Accélération", "de" to "Virtuelles Display & Turbo", "ru" to "Виртуальный экран и ускорение", "ar" to "الشاشة الافتراضية وتسريع التنفيذ", "id" to "Layar Virtual & Akselerasi"),
        "定时自动化与长期 Goal 模式" to mapOf("zh-tw" to "定時自動化與長期 Goal 模式", "en" to "Scheduled Routines & Goal Mode", "ja" to "スケジュール自動化・Goalモード", "ko" to "예약 자동화 및 Goal 모드", "es" to "Rutinas y Modo Objetivo", "fr" to "Routines & Mode Objectif", "de" to "Zeitpläne & Ziel-Modus", "ru" to "Расписание и режим целей", "ar" to "الأتمتة المجدولة ووضع الأهداف", "id" to "Rutinitas Terjadwal & Mode Tujuan"),
        "系统权限与无线调试" to mapOf("zh-tw" to "系統權限與無線除錯", "en" to "Permissions & Wireless Debugging", "ja" to "システム権限・ワイヤレスデバッグ", "ko" to "시스템 권한 및 무선 디버깅", "es" to "Permisos y Depuración Inalámbrica", "fr" to "Permissions & Débogage Sans Fil", "de" to "Berechtigungen & WLAN-Debugging", "ru" to "Разрешения и беспроводная отладка", "ar" to "الأذونات والتصحيح اللاسلكي", "id" to "Izin Sistem & Debug Nirkabel"),
        "个人记忆与知识图谱" to mapOf("zh-tw" to "個人記憶與知識圖譜", "en" to "Personal Memory & Knowledge Graph", "ja" to "パーソナル記憶・ナレッジグラフ", "ko" to "개인 메모리 및 지식 그래프", "es" to "Memoria y Grafo de Conocimiento", "fr" to "Mémoire & Graphe de Connaissances", "de" to "Gedächtnis & Wissensgraph", "ru" to "Память и граф знаний", "ar" to "الذاكرة الشخصية ومخطط المعرفة", "id" to "Memori Pribadi & Grafik Pengetahuan"),
        "隐私防火墙与支付护盾" to mapOf("zh-tw" to "隱私防火牆與支付護盾", "en" to "Privacy Firewall & Payment Shield", "ja" to "プライバシー保護・決済シールド", "ko" to "개인정보 방화벽 및 결제 보호", "es" to "Cortafuegos de Privacidad y Pagos", "fr" to "Pare-feu Vie Privée & Paiements", "de" to "Datenschutz-Firewall & Zahlungsschutz", "ru" to "Защита приватности и платежей", "ar" to "جدار الخصوصية ودرع الدفع", "id" to "Firewall Privasi & Perisai Pembayaran"),
        "对话与任务报告归档" to mapOf("zh-tw" to "對話與任務報告歸檔", "en" to "Chat & Task Report Archive", "ja" to "会話・タスクレポート履歴", "ko" to "대화 및 작업 보고서 보관함", "es" to "Archivo de Informes y Chats", "fr" to "Archive des Rapports", "de" to "Berichtsarchiv", "ru" to "Архив отчётов и чатов", "ar" to "أرشيف التقارير والمحادثات", "id" to "Arsip Laporan & Obrolan"),
        "美学与光学主题工坊" to mapOf("zh-tw" to "美學與光學主題工坊", "en" to "Optical Theme Studio", "ja" to "光学テーマスタジオ", "ko" to "옵티컬 테마 스튜디오", "es" to "Estudio de Temas Ópticos", "fr" to "Studio de Thèmes Optiques", "de" to "Optisches Theme-Studio", "ru" to "Студия оптических тем", "ar" to "استوديو السمات البصرية", "id" to "Studio Tema Optik"),
        "多协议车机投屏与驾驶舱" to mapOf("zh-tw" to "多協議車機投屏與駕駛艙", "en" to "Car Projection & Driving Cockpit", "ja" to "車載投影・ドライビングモード", "ko" to "차량 미러링 및 드라이빙 모드", "es" to "Proyección en Coche y Conducción", "fr" to "Projection Auto & Conduite", "de" to "Auto-Projektion & Cockpit", "ru" to "Проекция в авто и вождение", "ar" to "عرض السيارة ووضع القيادة", "id" to "Proyeksi Mobil & Kokpit"),
        "蓝牙耳机中心（Hi-Res 编码与调音）" to mapOf("zh-tw" to "藍牙耳機中心（Hi-Res 編碼與調音）", "en" to "Bluetooth Headset Hub (Hi-Res & EQ)", "ja" to "Bluetoothイヤホン（Hi-Res・EQ）", "ko" to "블루투스 이어폰 허브 (Hi-Res · EQ)", "es" to "Centro Bluetooth (Hi-Res y EQ)", "fr" to "Centre Casque Bluetooth (Hi-Res & EQ)", "de" to "Bluetooth-Kopfhörer (Hi-Res & EQ)", "ru" to "Bluetooth-наушники (Hi-Res и EQ)", "ar" to "مركز سماعات البلوتوث (Hi-Res)", "id" to "Pusat Headset Bluetooth (Hi-Res)"),
        "电池健康与充放电诊断" to mapOf("zh-tw" to "電池健康與充放電診斷", "en" to "Battery Health & Charging Diagnostics", "ja" to "バッテリー健康診断", "ko" to "배터리 건강 및 충전 진단", "es" to "Salud de Batería y Diagnóstico", "fr" to "Santé de la Batterie", "de" to "Akkuzustand & Diagnose", "ru" to "Здоровье аккумулятора", "ar" to "صحة البطارية وتشخيص الشحن", "id" to "Kesehatan Baterai & Diagnostik"),

        // ---------- Settings Subtitles ----------
        "跨应用悬浮伴生宠物，关闭后立即收起且零后台占用" to mapOf("zh-tw" to "跨應用懸浮伴生寵物，關閉後立即收起且零後台佔用", "en" to "Cross-app floating 3D companion; disables cleanly with zero background CPU", "ja" to "アプリ横断の3D常駐ペット。オフにすると即非表示・負荷ゼロ", "ko" to "앱 위를 떠다니는 3D 반려 펫 · 끄면 즉시 숨겨지며 백그라운드 부하 0%"),
        "管理微信 / 飞书 / Telegram / WhatsApp 推送与自研工作台扩展" to mapOf("zh-tw" to "管理微信 / 飛書 / Telegram / WhatsApp 推送與自研工作台擴展", "en" to "Manage WeChat, Feishu, Telegram, WhatsApp bridges & workbench tools"),
        "12 项一键行动场景 · 离线灵感闪念盒 · 长期目标追踪 · 智能剪贴板" to mapOf("zh-tw" to "12 項一鍵行動場景 · 離線靈感閃念盒 · 長期目標追蹤 · 智慧剪貼簿", "en" to "12 instant actions · Offline quick notes · Goal tracker · Smart clipboard"),
        "主流 AI 历史记录一键迁移 · 本机代理实测真实 Token 消耗 · 全机 App 隐私与 30+ 追踪器监测拦截" to mapOf("zh-tw" to "主流 AI 歷史紀錄一鍵遷移 · 本機代理實測真實 Token 消耗 · 全機 App 隱私與 30+ 追蹤器監測攔截", "en" to "1-tap AI chat migration · Local token meter · App privacy & 30+ tracker shield"),
        "已开启 · 摇晃手机 / 挥手 / 音量键秒停，自动隐藏验证码" to mapOf("zh-tw" to "已開啟 · 搖晃手機 / 揮手 / 音量鍵秒停，自動隱藏驗證碼", "en" to "Enabled · Shake, wave, or press volume to stop; OTP codes auto-masked"),
        "开车、运动或忙碌时自动语音朗读重要消息通知" to mapOf("zh-tw" to "開車、運動或忙碌時自動語音朗讀重要訊息通知", "en" to "Automatically read important notifications aloud while driving or busy"),
        "查看、编辑或清空 Sol Next 记住的个人习惯与长期偏好" to mapOf("zh-tw" to "檢視、編輯或清空 Sol Next 記住的個人習慣與長期偏好", "en" to "View, edit, or clear personal preferences and long-term memory"),
        "本机加密保护 · 敏感信息外发自动脱敏，支付操作由你二次确认" to mapOf("zh-tw" to "本機加密保護 · 敏感資訊外發自動去敏，支付操作由你二次確認", "en" to "Encrypted on-device · Auto-redacts secrets; payment actions require your approval"),
        "12 套 Sol 原创 OKLCH 光学主题 × 4 种质感 · APCA 对比度校准与护眼色温" to mapOf("zh-tw" to "12 套 Sol 原創 OKLCH 光學主題 × 4 種質感 · APCA 對比度校準與護眼色溫", "en" to "12 original OKLCH themes × 4 surfaces · APCA contrast & eye-care warmth"),
        "支持 Android Auto · 无线局域网车机 · 有线双 Type-C 副屏 · 多协议互联" to mapOf("zh-tw" to "支援 Android Auto · 無線區域網路車機 · 有線雙 Type-C 副屏 · 多協議互聯", "en" to "Android Auto · Wireless LAN car display · Wired USB-C secondary display"),
        "LDAC / LHDC / aptX 真编码监测 · 续航预测 · 硬件均衡器 · 寻物" to mapOf("zh-tw" to "LDAC / LHDC / aptX 真編碼監測 · 續航預測 · 硬體等化器 · 尋物", "en" to "LDAC / LHDC / aptX codec monitor · Battery forecast · Hardware EQ · Finder"),
        "卡尔曼滤波等效内阻 · 实时功率温度曲线 · 焦耳热损耗 · 延寿充电提醒" to mapOf("zh-tw" to "卡爾曼濾波等效內阻 · 即時功率溫度曲線 · 焦耳熱損耗 · 延壽充電提醒", "en" to "Kalman internal resistance · Live power/temp curve · Thermal loss · Charge guard"),

        // ---------- Status Badges & Pills ----------
        "测速中…" to mapOf("zh-tw" to "測速中…", "en" to "Testing…", "ja" to "テスト中…", "ko" to "테스트 중…"),
        "测速查余额中…" to mapOf("zh-tw" to "測速查餘額中…", "en" to "Testing…", "ja" to "確認中…", "ko" to "조회 중…"),
        "拉取中…" to mapOf("zh-tw" to "拉取中…", "en" to "Fetching…", "ja" to "取得中…", "ko" to "불러오는 중…"),
        "混合生效中 ✓" to mapOf("zh-tw" to "混合生效中 ✓", "en" to "Hybrid Active ✓", "ja" to "ハイブリッド有効 ✓", "ko" to "하이브리드 활성 ✓"),
        "未开启" to mapOf("zh-tw" to "未開啟", "en" to "Off", "ja" to "オフ", "ko" to "꺼짐", "es" to "Desactivado", "fr" to "Désactivé", "de" to "Aus", "ru" to "Выкл", "ar" to "متوقف"),
        "已开启" to mapOf("zh-tw" to "已開啟", "en" to "On", "ja" to "オン", "ko" to "켜짐", "es" to "Activado", "fr" to "Activé", "de" to "Ein", "ru" to "Вкл", "ar" to "مفعّل"),
        "已关闭" to mapOf("zh-tw" to "已關閉", "en" to "Off", "ja" to "オフ", "ko" to "꺼짐", "es" to "Desactivado", "fr" to "Désactivé", "de" to "Aus", "ru" to "Выкл", "ar" to "مغلق"),
        "未配置" to mapOf("zh-tw" to "未設定", "en" to "Not Set", "ja" to "未設定", "ko" to "미설정", "es" to "Sin configurar", "fr" to "Non configuré", "de" to "Nicht eingerichtet", "ru" to "Не настроено", "ar" to "غير مُعدّ"),
        "已就绪 ✓" to mapOf("zh-tw" to "已就緒 ✓", "en" to "Ready ✓", "ja" to "準備完了 ✓", "ko" to "준비됨 ✓", "es" to "Listo ✓", "fr" to "Prêt ✓", "de" to "Bereit ✓", "ru" to "Готово ✓", "ar" to "جاهز ✓"),
        "已就绪" to mapOf("zh-tw" to "已就緒", "en" to "Ready", "ja" to "準備完了", "ko" to "준비됨", "es" to "Listo", "fr" to "Prêt", "de" to "Bereit", "ru" to "Готово", "ar" to "جاهز"),
        "去配置" to mapOf("zh-tw" to "去設定", "en" to "Setup", "ja" to "設定する", "ko" to "설정", "es" to "Configurar", "fr" to "Configurer", "de" to "Einrichten", "ru" to "Настроить", "ar" to "إعداد"),
        "已关联" to mapOf("zh-tw" to "已關聯", "en" to "Connected", "ja" to "連携済", "ko" to "연결됨", "es" to "Conectado", "fr" to "Connecté", "de" to "Verbunden", "ru" to "Подключено", "ar" to "مرتبط"),
        "未关联" to mapOf("zh-tw" to "未關聯", "en" to "Unlinked", "ja" to "未連携", "ko" to "미연결", "es" to "Desvinculado", "fr" to "Non lié", "de" to "Nicht verknüpft", "ru" to "Не связано", "ar" to "غير مرتبط"),
        "连接成功" to mapOf("zh-tw" to "連線成功", "en" to "Connected", "ja" to "接続成功", "ko" to "연결 성공"),
        "该接口未公开余额查询" to mapOf("zh-tw" to "該介面未公開餘額查詢", "en" to "Balance API unavailable", "ja" to "残高API未公開", "ko" to "잔액 API 미지원"),
        "官方 OAuth" to mapOf("zh-tw" to "官方 OAuth", "en" to "Official OAuth", "ja" to "公式OAuth", "ko" to "공식 OAuth"),
        "满血就绪" to mapOf("zh-tw" to "滿血就緒", "en" to "Full Ready", "ja" to "フル稼働", "ko" to "완전 준비"),
        "基础就绪" to mapOf("zh-tw" to "基礎就緒", "en" to "Basic Ready", "ja" to "基本準備完了", "ko" to "기본 준비"),
        "待授权" to mapOf("zh-tw" to "待授權", "en" to "Needs Setup", "ja" to "要許可", "ko" to "권한 필요"),
        "端侧加密" to mapOf("zh-tw" to "端側加密", "en" to "On-Device Encrypted", "ja" to "端末内暗号化", "ko" to "온디바이스 암호화"),
        "输入法隔离" to mapOf("zh-tw" to "輸入法隔離", "en" to "IME Isolated", "ja" to "IME分離", "ko" to "입력기 격리"),
        "1 键开启" to mapOf("zh-tw" to "1 鍵開啟", "en" to "1-Tap Enable", "ja" to "1タップ有効化", "ko" to "원탭 켜기"),
        "按需激活" to mapOf("zh-tw" to "按需啟用", "en" to "On Demand", "ja" to "必要時起動", "ko" to "필요시 활성"),
        "碰一碰" to mapOf("zh-tw" to "碰一碰", "en" to "Bump", "ja" to "タッチ", "ko" to "터치"),
        "代理审计中" to mapOf("zh-tw" to "代理審計中", "en" to "Proxy Active", "ja" to "監査中", "ko" to "프록시 감사 중"),
        "3 合 1 工具箱" to mapOf("zh-tw" to "3 合 1 工具箱", "en" to "3-in-1 Suite", "ja" to "3-in-1ツール", "ko" to "3-in-1 도구"),
        "代接开启" to mapOf("zh-tw" to "代接開啟", "en" to "Auto-Answer On", "ja" to "自動応答オン", "ko" to "자동응답 켜짐"),
        "流畅播报" to mapOf("zh-tw" to "流暢播報", "en" to "Voice Ready", "ja" to "音声準備済", "ko" to "음성 안내 준비"),
        "已设为默认 ✓" to mapOf("zh-tw" to "已設為預設 ✓", "en" to "Default ✓", "ja" to "設定済 ✓", "ko" to "기본 설정됨 ✓"),
        "自选设置" to mapOf("zh-tw" to "自選設定", "en" to "Optional", "ja" to "任意設定", "ko" to "선택 설정"),
        "车机" to mapOf("zh-tw" to "車機", "en" to "Car", "ja" to "車載", "ko" to "차량"),
        "电池" to mapOf("zh-tw" to "電池", "en" to "Battery", "ja" to "電池", "ko" to "배터리"),

        // ---------- Search & Dialog Actions ----------
        "搜索设置项（如：自动更新、Notion、Cloudflare、虚拟屏、GKD…）" to mapOf(
            "zh-tw" to "搜尋設定項（如：自動更新、Notion、Cloudflare、虛擬屏、GKD…）",
            "en" to "Search settings (Update, Notion, Cloudflare, Balance, Plugin, Pet…)",
            "ja" to "設定を検索（更新・Notion・Cloudflare・残高・プラグイン・ペット…）",
            "ko" to "설정 검색 (업데이트, Notion, Cloudflare, 잔액, 플러그인, 펫…)",
            "es" to "Buscar ajustes (Actualizar, Notion, Cloudflare, Saldo, Plugins…)",
            "fr" to "Rechercher un paramètre (Mise à jour, Notion, Solde, Plugins…)",
            "de" to "Einstellungen durchsuchen (Update, Notion, Guthaben, Plugins…)",
            "pt" to "Buscar configurações (Atualizar, Notion, Saldo, Plugins…)",
            "ru" to "Поиск настроек (Обновление, Notion, Баланс, Плагины…)",
            "ar" to "البحث في الإعدادات (تحديث، Notion، رصيد، إضافات…)",
            "id" to "Cari pengaturan (Pembaruan, Notion, Saldo, Plugin…)",
        ),
        "直达 ›" to mapOf("zh-tw" to "直達 ›", "en" to "Open ›", "ja" to "開く ›", "ko" to "이동 ›", "es" to "Ir ›", "fr" to "Ouvrir ›", "de" to "Öffnen ›", "ru" to "Перейти ›", "ar" to "انتقال ›", "id" to "Buka ›"),
        "关闭" to mapOf("zh-tw" to "關閉", "en" to "Close", "ja" to "閉じる", "ko" to "닫기", "es" to "Cerrar", "fr" to "Fermer", "de" to "Schließen", "pt" to "Fechar", "ru" to "Закрыть", "ar" to "إغلاق", "id" to "Tutup", "vi" to "Đóng", "th" to "ปิด", "hi" to "बंद करें", "tr" to "Kapat", "it" to "Chiudi"),
        "取消" to mapOf("zh-tw" to "取消", "en" to "Cancel", "ja" to "キャンセル", "ko" to "취소", "es" to "Cancelar", "fr" to "Annuler", "de" to "Abbrechen", "pt" to "Cancelar", "ru" to "Отмена", "ar" to "إلغاء", "id" to "Batal", "vi" to "Hủy", "th" to "ยกเลิก", "hi" to "रद्द करें", "tr" to "İptal", "it" to "Annulla"),
        "保存并切换" to mapOf("zh-tw" to "儲存並切換", "en" to "Save & Activate", "ja" to "保存して切替", "ko" to "저장 및 전환", "es" to "Guardar y Activar", "fr" to "Enregistrer", "de" to "Speichern", "pt" to "Salvar e Ativar", "ru" to "Сохранить", "ar" to "حفظ وتفعيل", "id" to "Simpan & Aktifkan"),
        "保存修改并启用" to mapOf("zh-tw" to "儲存修改並啟用", "en" to "Save Changes", "ja" to "変更を保存", "ko" to "변경 사항 저장", "es" to "Guardar Cambios", "fr" to "Enregistrer", "de" to "Änderungen speichern", "pt" to "Salvar Alterações", "ru" to "Сохранить", "ar" to "حفظ التغييرات", "id" to "Simpan Perubahan"),

        // ---------- Chat & Main UI Actions ----------
        "复制" to mapOf("zh-tw" to "複製", "en" to "Copy", "ja" to "コピー", "ko" to "복사", "es" to "Copiar", "fr" to "Copier", "de" to "Kopieren", "pt" to "Copiar", "ru" to "Копировать", "ar" to "نسخ", "id" to "Salin", "vi" to "Sao chép", "th" to "คัดลอก", "hi" to "कॉपी करें", "tr" to "Kopyala", "it" to "Copia"),
        "编辑" to mapOf("zh-tw" to "編輯", "en" to "Edit", "ja" to "編集", "ko" to "편집", "es" to "Editar", "fr" to "Modifier", "de" to "Bearbeiten", "pt" to "Editar", "ru" to "Изменить", "ar" to "تعديل", "id" to "Edit", "vi" to "Sửa", "th" to "แก้ไข", "hi" to "संपादित करें", "tr" to "Düzenle", "it" to "Modifica"),
        "重新发送" to mapOf("zh-tw" to "重新傳送", "en" to "Resend", "ja" to "再送信", "ko" to "다시 보내기", "es" to "Reenviar", "fr" to "Renvoyer", "de" to "Erneut senden", "pt" to "Reenviar", "ru" to "Отправить снова", "ar" to "إعادة الإرسال", "id" to "Kirim Ulang", "vi" to "Gửi lại", "th" to "ส่งอีกครั้ง", "hi" to "पुनः भेजें", "tr" to "Tekrar Gönder", "it" to "Invia di nuovo"),
        "重新生成" to mapOf("zh-tw" to "重新產生", "en" to "Regenerate", "ja" to "再生成", "ko" to "다시 생성", "es" to "Regenerar", "fr" to "Régénérer", "de" to "Neu generieren", "pt" to "Regenerar", "ru" to "Повторить", "ar" to "إعادة التوليد", "id" to "Buat Ulang"),
        "重新执行" to mapOf("zh-tw" to "重新執行", "en" to "Re-run", "ja" to "再実行", "ko" to "다시 실행", "es" to "Reejecutar", "fr" to "Relancer", "de" to "Erneut ausführen", "pt" to "Executar Novamente", "ru" to "Повторить", "ar" to "إعادة التشغيل", "id" to "Jalankan Ulang"),
        "查看实时进度" to mapOf("zh-tw" to "查看即時進度", "en" to "Live Progress", "ja" to "進行状況を見る", "ko" to "실시간 진행 보기", "es" to "Ver Progreso", "fr" to "Voir l'Avancement", "de" to "Live-Fortschritt", "pt" to "Ver Progresso", "ru" to "Ход выполнения", "ar" to "متابعة التقدم", "id" to "Lihat Progres"),
        "回到底部" to mapOf("zh-tw" to "回到底部", "en" to "Jump to Bottom", "ja" to "最新へ移動", "ko" to "맨 아래로", "es" to "Ir al Final", "fr" to "Aller en Bas", "de" to "Nach unten", "pt" to "Ir ao Final", "ru" to "Вниз", "ar" to "الانتقال للأسفل", "id" to "Ke Bawah"),
        "编辑并重发消息" to mapOf("zh-tw" to "編輯並重發訊息", "en" to "Edit & Resend", "ja" to "編集して再送信", "ko" to "메시지 수정 후 재전송", "es" to "Editar y Reenviar", "fr" to "Modifier et Renvoyer", "de" to "Bearbeiten & Senden", "ru" to "Изменить и отправить", "ar" to "تعديل وإعادة إرسال", "id" to "Edit & Kirim Ulang"),
        "修改后将从该条消息起重新生成回复。" to mapOf("zh-tw" to "修改後將從該條訊息起重新產生回覆。", "en" to "The reply will be regenerated from this message.", "ja" to "変更後、このメッセージから応答を再生成します。", "ko" to "수정 후 이 메시지부터 답변을 다시 생성합니다."),
        "输入修改后的内容…" to mapOf("zh-tw" to "輸入修改後的內容…", "en" to "Edit your message…", "ja" to "メッセージを入力…", "ko" to "수정할 내용 입력…"),
        "保存并重发" to mapOf("zh-tw" to "儲存並重發", "en" to "Save & Resend", "ja" to "保存して再送信", "ko" to "저장 후 재전송", "es" to "Guardar y Reenviar", "fr" to "Enregistrer et Renvoyer", "de" to "Speichern & Senden", "ru" to "Сохранить и отправить", "ar" to "حفظ وإعادة الإرسال", "id" to "Simpan & Kirim Ulang"),
        "停止" to mapOf("zh-tw" to "停止", "en" to "Stop", "ja" to "停止", "ko" to "중지", "es" to "Detener", "fr" to "Arrêter", "de" to "Stopp", "pt" to "Parar", "ru" to "Стоп", "ar" to "إيقاف", "id" to "Berhenti"),
        "暂停" to mapOf("zh-tw" to "暫停", "en" to "Pause", "ja" to "一時停止", "ko" to "일시정지", "es" to "Pausar", "fr" to "Pause", "de" to "Pause", "pt" to "Pausar", "ru" to "Пауза", "ar" to "إيقاف مؤقت", "id" to "Jeda"),
        "播放" to mapOf("zh-tw" to "播放", "en" to "Play", "ja" to "再生", "ko" to "재생", "es" to "Reproducir", "fr" to "Lire", "de" to "Abspielen", "pt" to "Reproduzir", "ru" to "Играть", "ar" to "تشغيل", "id" to "Putar"),
        "下一首" to mapOf("zh-tw" to "下一首", "en" to "Next", "ja" to "次へ", "ko" to "다음 곡", "es" to "Siguiente", "fr" to "Suivant", "de" to "Weiter", "pt" to "Próxima", "ru" to "Далее", "ar" to "التالي", "id" to "Berikutnya"),
        "赞" to mapOf("zh-tw" to "讚", "en" to "Good", "ja" to "良い", "ko" to "좋아요", "es" to "Me gusta", "fr" to "J'aime", "de" to "Gut", "ru" to "Нравится", "ar" to "أعجبني"),
        "踩" to mapOf("zh-tw" to "倒讚", "en" to "Bad", "ja" to "悪い", "ko" to "싫어요", "es" to "No me gusta", "fr" to "Je n'aime pas", "de" to "Schlecht", "ru" to "Не нравится", "ar" to "لم يعجبني"),
        "朗读" to mapOf("zh-tw" to "朗讀", "en" to "Read Aloud", "ja" to "読み上げ", "ko" to "읽어주기", "es" to "Leer", "fr" to "Lire", "de" to "Vorlesen", "ru" to "Озвучить", "ar" to "قراءة"),
        "更多操作" to mapOf("zh-tw" to "更多操作", "en" to "More", "ja" to "その他", "ko" to "더보기", "es" to "Más", "fr" to "Plus", "de" to "Mehr", "ru" to "Ещё", "ar" to "المزيد"),
        "推送到飞书" to mapOf("zh-tw" to "推送到飛書", "en" to "Send to Feishu / Lark", "ja" to "Feishu/Larkへ送信", "ko" to "Feishu/Lark로 전송"),
        "推送到微信 / 企微" to mapOf("zh-tw" to "推送到微信 / 企微", "en" to "Send to WeChat / WeCom", "ja" to "WeChatへ送信", "ko" to "WeChat으로 전송"),
        "导出 / 分享文档" to mapOf("zh-tw" to "匯出 / 分享文件", "en" to "Export / Share Document", "ja" to "ドキュメント出力・共有", "ko" to "문서 내보내기 / 공유"),
        "设为每日定时任务" to mapOf("zh-tw" to "設為每日定時任務", "en" to "Schedule Daily Routine", "ja" to "毎日スケジュール登録", "ko" to "매일 예약 작업으로 설정"),
        "保存为可复用技能" to mapOf("zh-tw" to "儲存為可複用技能", "en" to "Save as Reusable Skill", "ja" to "再利用スキルとして保存", "ko" to "재사용 스킬로 저장"),
        "正在思考…" to mapOf("zh-tw" to "正在思考…", "en" to "Thinking…", "ja" to "考えています…", "ko" to "생각하는 중…", "es" to "Pensando…", "fr" to "Réflexion…", "de" to "Denkt nach…", "pt" to "Pensando…", "ru" to "Думает…", "ar" to "جارٍ التفكير…", "id" to "Berpikir…"),
        "正在规划步骤并同步虚拟屏状态…" to mapOf("zh-tw" to "正在規劃步驟並同步虛擬屏狀態…", "en" to "Planning steps & syncing virtual display…", "ja" to "手順を計画し仮想画面を同期中…", "ko" to "단계 계획 및 가상 화면 동기화 중…"),
        "正在为你规划最优执行方案…" to mapOf("zh-tw" to "正在為你規劃最優執行方案…", "en" to "Planning the best execution path…", "ja" to "最適な実行プランを計画中…", "ko" to "최적의 실행 계획을 수립하는 중…"),
        "正在分析当前界面与任务目标…" to mapOf("zh-tw" to "正在分析目前介面與任務目標…", "en" to "Analyzing screen & task goal…", "ja" to "現在の画面と目標を解析中…", "ko" to "현재 화면과 목표를 분석하는 중…"),

        // ---------- TopBar, Mode Switcher, Plus Sheet & Voice Bar ----------
        "发起新对话" to mapOf("zh-tw" to "發起新對話", "en" to "New Chat", "ja" to "新しいチャット", "ko" to "새 대화", "es" to "Nuevo Chat", "fr" to "Nouveau Chat", "de" to "Neuer Chat", "pt" to "Novo Chat", "ru" to "Новый чат", "ar" to "محادثة جديدة", "id" to "Obrolan Baru"),
        "打开后台虚拟屏" to mapOf("zh-tw" to "開啟後台虛擬屏", "en" to "Open Virtual Display", "ja" to "仮想画面を開く", "ko" to "가상 화면 열기"),
        "查看报告与文档库" to mapOf("zh-tw" to "查看報告與文件庫", "en" to "View Report Archive", "ja" to "レポート庫を見る", "ko" to "보고서 보관함 보기"),
        "多虚拟屏" to mapOf("zh-tw" to "多虛擬屏", "en" to "Multi-Screen", "ja" to "マルチ仮想画面", "ko" to "멀티 가상화면", "es" to "Multipantalla", "fr" to "Multi-Écran", "de" to "Multi-Screen", "ru" to "Мультиэкран", "ar" to "شاشات متعددة"),
        "独立虚拟屏运行中" to mapOf("zh-tw" to "獨立虛擬屏運行中", "en" to "Virtual Display Active", "ja" to "仮想画面稼働中", "ko" to "가상 화면 실행 중"),
        "独立虚拟屏就绪" to mapOf("zh-tw" to "獨立虛擬屏就緒", "en" to "Virtual Display Ready", "ja" to "仮想画面準備完了", "ko" to "가상 화면 준비됨"),
        "主屏无障碍模式" to mapOf("zh-tw" to "主屏無障礙模式", "en" to "Main Screen Accessibility", "ja" to "メイン画面操作モード", "ko" to "메인 화면 접근성 모드"),
        "独立虚拟屏运行中 · 点击预览" to mapOf("zh-tw" to "獨立虛擬屏運行中 · 點擊預覽", "en" to "Virtual Display Active · Tap to Preview", "ja" to "仮想画面稼働中 · タップで表示", "ko" to "가상 화면 실행 중 · 탭하여 미리보기"),
        "独立虚拟屏就绪 · 输入法隔离 · 点击打开" to mapOf("zh-tw" to "獨立虛擬屏就緒 · 輸入法隔離 · 點擊開啟", "en" to "Virtual Display Ready · IME Isolated · Tap to Open", "ja" to "仮想画面準備完了 · IME分離 · タップで開く", "ko" to "가상 화면 준비됨 · 입력기 격리 · 탭하여 열기"),
        "主屏无障碍模式 · 点击开启独立虚拟屏" to mapOf("zh-tw" to "主屏無障礙模式 · 點擊開啟獨立虛擬屏", "en" to "Accessibility Mode · Tap for Virtual Display", "ja" to "メイン画面モード · タップで仮想画面を開く", "ko" to "접근성 모드 · 탭하여 가상 화면 켜기"),
        "图/视频" to mapOf("zh-tw" to "圖/影片", "en" to "Photo/Video", "ja" to "画像/動画", "ko" to "사진/동영상", "es" to "Foto/Video", "fr" to "Photo/Vidéo", "de" to "Foto/Video", "ru" to "Фото/Видео", "ar" to "صورة/فيديو", "id" to "Foto/Video"),
        "导入文件" to mapOf("zh-tw" to "匯入檔案", "en" to "Import File", "ja" to "ファイル読込", "ko" to "파일 가져오기", "es" to "Importar Archivo", "fr" to "Importer", "de" to "Datei importieren", "ru" to "Импорт файла", "ar" to "استيراد ملف", "id" to "Impor File"),
        "虚拟屏中" to mapOf("zh-tw" to "虛擬屏中", "en" to "V-Screen On", "ja" to "仮想画面中", "ko" to "가상화면 켜짐"),
        "虚拟屏" to mapOf("zh-tw" to "虛擬屏", "en" to "V-Screen", "ja" to "仮想画面", "ko" to "가상화면"),
        "实时语音" to mapOf("zh-tw" to "即時語音", "en" to "Live Voice", "ja" to "ライブ音声", "ko" to "실시간 음성", "es" to "Voz en Vivo", "fr" to "Voix Live", "de" to "Live-Stimme", "ru" to "Живой голос", "ar" to "صوت مباشر"),
        "朗读中" to mapOf("zh-tw" to "朗讀中", "en" to "Reading On", "ja" to "読み上げ中", "ko" to "읽기 켜짐"),
        "AI 电话" to mapOf("zh-tw" to "AI 電話", "en" to "AI Call", "ja" to "AI通話", "ko" to "AI 전화", "es" to "Llamada IA", "fr" to "Appel IA", "de" to "KI-Anruf", "ru" to "AI-звонок", "ar" to "مكالمة ذكية"),
        "已安排" to mapOf("zh-tw" to "已安排", "en" to "Scheduled", "ja" to "スケジュール", "ko" to "예약됨", "es" to "Programado", "fr" to "Planifié", "de" to "Geplant", "ru" to "Запланировано", "ar" to "مجدول"),
        "深度研究与前沿中心" to mapOf("zh-tw" to "深度研究與前沿中心", "en" to "Deep Research & Frontier Hub", "ja" to "ディープリサーチ・ハブ", "ko" to "딥 리서치 및 프론티어 허브"),
        "报告与文档库" to mapOf("zh-tw" to "報告與文件庫", "en" to "Reports & Document Library", "ja" to "レポート・ドキュメント庫", "ko" to "보고서 및 문서 라이브러리"),
        "多虚拟屏并行矩阵（同时运行 2–4 屏 · 人工接管）" to mapOf("zh-tw" to "多虛擬屏並行矩陣（同時運行 2–4 屏 · 人工接管）", "en" to "Multi-Virtual-Screen Matrix (2–4 Parallel Screens)"),
        "生图与生视频模型配置（GPT-Image / Sora / Veo / 万相 / 发小红书抖音）" to mapOf("zh-tw" to "生圖與生影片模型設定（GPT-Image / Sora / Veo / 萬相）", "en" to "Image & Video Generation Studio (GPT-Image / Sora / Veo)"),
        "CC-Switch 模型中枢与 JEV 浏览器（7 模块独立配置）" to mapOf("zh-tw" to "CC-Switch 模型中樞與 JEV 瀏覽器（7 模組獨立設定）", "en" to "CC-Switch Model Hub & JEV Browser"),
        "连接飞书与微信" to mapOf("zh-tw" to "連接飛書與微信", "en" to "Connect Feishu & WeChat", "ja" to "Feishu・WeChat連携", "ko" to "Feishu 및 WeChat 연결"),
        "Sol 办公套件（表格 · 文档 · 演示 · 本地导出）" to mapOf("zh-tw" to "Sol 辦公套件（表格 · 文件 · 簡報 · 本機匯出）", "en" to "Sol Office Suite (Docs · Sheets · Slides)"),
        "多协议车机投屏（Android Auto · 无线 · 双 Type-C）" to mapOf("zh-tw" to "多協議車機投屏（Android Auto · 無線 · 雙 Type-C）", "en" to "Car Projection (Android Auto · Wireless · USB-C)"),
        "蓝牙耳机中心（LDAC 高解析监测 · 调音 · 寻物）" to mapOf("zh-tw" to "藍牙耳機中心（LDAC 高解析監測 · 調音 · 尋物）", "en" to "Bluetooth Headset Hub (LDAC · EQ · Finder)"),
        "电池健康诊断（卡尔曼内阻 · 功率 · 延寿）" to mapOf("zh-tw" to "電池健康診斷（卡爾曼內阻 · 功率 · 延壽）", "en" to "Battery Health Diagnostics (Kalman · Power)"),
        "Hi-Res 音乐与影音中心（Rust 64-bit DSP）" to mapOf("zh-tw" to "Hi-Res 音樂與影音中心（Rust 64-bit DSP）", "en" to "Hi-Res Music & Media Center (Rust 64-bit DSP)"),
        "Sol 离线优先地图导航（原生矢量引擎）" to mapOf("zh-tw" to "Sol 離線優先地圖導航（原生向量引擎）", "en" to "Sol Offline-First Maps & Navigation"),
        "电话拨号盘 · 计算器 · 日历 · 录音 · 轻浏览器" to mapOf("zh-tw" to "電話撥號盤 · 計算機 · 日曆 · 錄音 · 輕瀏覽器", "en" to "Dialer · Calculator · Calendar · Recorder · Browser"),
        "美学与光学主题工坊（12 套 OKLCH 原创主题）" to mapOf("zh-tw" to "美學與光學主題工坊（12 套 OKLCH 原創主題）", "en" to "Optical Theme Studio (12 Original OKLCH Themes)"),
        "前沿工具箱" to mapOf("zh-tw" to "前沿工具箱", "en" to "Frontier Toolbox", "ja" to "ツールボックス", "ko" to "프론티어 도구함"),
        "端侧实时语音" to mapOf("zh-tw" to "端側即時語音", "en" to "On-Device Live Voice", "ja" to "オンデバイス音声", "ko" to "온디바이스 실시간 음성"),
        "· 边说边执行" to mapOf("zh-tw" to "· 邊說邊執行", "en" to "· Speak While Running", "ja" to "· 音声で同時操作", "ko" to "· 말하며 동시 실행"),
        "麦克风已静音 · 点击恢复" to mapOf("zh-tw" to "麥克風已靜音 · 點擊恢復", "en" to "Mic muted · Tap to unmute", "ja" to "マイクミュート中 · タップで解除", "ko" to "마이크 음소거됨 · 탭하여 해제"),
        "正在边语音边执行 · 随时说话调整任务" to mapOf("zh-tw" to "正在邊語音邊執行 · 隨時說話調整任務", "en" to "Executing with live voice · Speak anytime to steer", "ja" to "音声操作中 · いつでも話して調整できます", "ko" to "실시간 음성 실행 중 · 언제든 말로 조정하세요"),
        "Sol Next 正在语音播报…" to mapOf("zh-tw" to "Sol Next 正在語音播報…", "en" to "Sol Next is speaking…", "ja" to "Sol Next が読み上げ中…", "ko" to "Sol Next가 말하는 중…"),
        "正在启动端侧实时语音…" to mapOf("zh-tw" to "正在啟動端側即時語音…", "en" to "Starting on-device live voice…", "ja" to "音声エンジンを起動中…", "ko" to "실시간 음성 시작 중…"),
        "端侧实时语音已开启 · 随时开口" to mapOf("zh-tw" to "端側即時語音已開啟 · 隨時開口", "en" to "Live voice active · Speak anytime", "ja" to "ライブ音声オン · いつでも話しかけてください", "ko" to "실시간 음성 켜짐 · 언제든 말씀하세요"),
        "正在解析图片…" to mapOf("zh-tw" to "正在解析圖片…", "en" to "Analyzing image…", "ja" to "画像を解析中…", "ko" to "이미지 분석 중…"),

        // ---------- 3D Roaming Pet Actions & Bubbles ----------
        "踢球" to mapOf("zh-tw" to "踢球", "en" to "Soccer", "ja" to "サッカー", "ko" to "축구", "es" to "Fútbol", "fr" to "Foot", "de" to "Fußball", "pt" to "Futebol", "ru" to "Футбол", "ar" to "كرة قدم", "id" to "Sepak Bola"),
        "跳舞" to mapOf("zh-tw" to "跳舞", "en" to "Dance", "ja" to "ダンス", "ko" to "댄스", "es" to "Bailar", "fr" to "Danser", "de" to "Tanzen", "pt" to "Dançar", "ru" to "Танец", "ar" to "رقص", "id" to "Menari"),
        "玩电脑" to mapOf("zh-tw" to "玩電腦", "en" to "Code/PC", "ja" to "PC作業", "ko" to "컴퓨터", "es" to "PC", "fr" to "Ordi", "de" to "PC", "pt" to "PC", "ru" to "ПК", "ar" to "حاسوب", "id" to "Komputer"),
        "操作手机" to mapOf("zh-tw" to "操作手機", "en" to "Using Phone", "ja" to "スマホ操作", "ko" to "폰 조작", "es" to "Usando Móvil", "fr" to "Sur Mobile", "de" to "Handy-Steuerung", "pt" to "Usando Celular", "ru" to "Управляет телефоном", "ar" to "يشغل الهاتف", "id" to "Pakai Ponsel"),
        "自由奔跑" to mapOf("zh-tw" to "自由奔跑", "en" to "Roam Free", "ja" to "お散歩", "ko" to "자유 산책", "es" to "Pasear", "fr" to "Balade", "de" to "Herumlaufen", "pt" to "Passear", "ru" to "Гулять", "ar" to "تجول حر", "id" to "Berjalan"),
        "打盹" to mapOf("zh-tw" to "打盹", "en" to "Nap", "ja" to "お昼寝", "ko" to "낮잠", "es" to "Siesta", "fr" to "Sieste", "de" to "Nickerchen", "pt" to "Soneca", "ru" to "Дремать", "ar" to "قيلولة", "id" to "Tidur Siang"),
        "抚摸" to mapOf("zh-tw" to "撫摸", "en" to "Pet", "ja" to "なでる", "ko" to "쓰다듬기", "es" to "Acariciar", "fr" to "Caresser", "de" to "Streicheln", "pt" to "Carinho", "ru" to "Погладить", "ar" to "مداعبة", "id" to "Elus"),
        "投喂" to mapOf("zh-tw" to "投餵", "en" to "Feed", "ja" to "おやつ", "ko" to "간식", "es" to "Alimentar", "fr" to "Nourrir", "de" to "Füttern", "pt" to "Alimentar", "ru" to "Покормить", "ar" to "إطعام", "id" to "Beri Makan"),
        "换装/面板" to mapOf("zh-tw" to "換裝/面板", "en" to "Studio", "ja" to "パネル", "ko" to "스튜디오", "es" to "Estudio", "fr" to "Studio", "de" to "Studio", "ru" to "Студия", "ar" to "الاستوديو", "id" to "Studio"),
        "收起到边缘" to mapOf("zh-tw" to "收起到邊緣", "en" to "Hide", "ja" to "端へ収納", "ko" to "가장자리로 숨기기", "es" to "Ocultar", "fr" to "Masquer", "de" to "Ausblenden", "ru" to "Скрыть", "ar" to "إخفاء", "id" to "Sembunyikan"),
        "正在帮你操作手机…" to mapOf("zh-tw" to "正在幫你操作手機…", "en" to "Operating your phone…", "ja" to "スマホを操作中…", "ko" to "휴대폰을 조작하는 중…", "es" to "Operando tu teléfono…", "fr" to "Pilote votre téléphone…", "de" to "Steuert dein Handy…", "pt" to "Operando seu celular…", "ru" to "Управляет телефоном…", "ar" to "يقوم بتشغيل هاتفك…", "id" to "Mengoperasikan ponselmu…"),
        "精准视觉定位与手势触控执行中" to mapOf("zh-tw" to "精準視覺定位與手勢觸控執行中", "en" to "Visual grounding & gesture control active", "ja" to "高精度ビジョン認識と操作を実行中", "ko" to "정밀 시각 인식 및 제스처 제어 실행 중"),
        "任务完成啦 ✦" to mapOf("zh-tw" to "任務完成啦 ✦", "en" to "Task complete ✦", "ja" to "タスク完了 ✦", "ko" to "작업 완료 ✦", "es" to "¡Tarea lista! ✦", "fr" to "Tâche terminée ✦", "de" to "Aufgabe erledigt ✦", "ru" to "Готово ✦", "ar" to "اكتملت المهمة ✦", "id" to "Tugas selesai ✦"),
        "我回来啦 ✦" to mapOf("zh-tw" to "我回來啦 ✦", "en" to "I'm back ✦", "ja" to "ただいま ✦", "ko" to "돌아왔어요 ✦", "es" to "¡Volví! ✦", "fr" to "Me revoilà ✦", "de" to "Bin wieder da ✦", "ru" to "Я вернулся ✦", "ar" to "عدت إليك ✦", "id" to "Aku kembali ✦"),
        "传得好！接球 ⚽" to mapOf("zh-tw" to "傳得好！接球 ⚽", "en" to "Nice pass! ⚽", "ja" to "ナイスパス！⚽", "ko" to "나이스 패스! ⚽", "es" to "¡Buen pase! ⚽", "fr" to "Belle passe ! ⚽", "de" to "Guter Pass! ⚽", "ru" to "Отличный пас! ⚽", "ar" to "تمريرة رائعة! ⚽", "id" to "Operan bagus! ⚽"),
        "起飞啦~ ✦" to mapOf("zh-tw" to "起飛啦~ ✦", "en" to "Wheee! ✦", "ja" to "わーい！✦", "ko" to "날아간다~ ✦", "es" to "¡A volar! ✦", "fr" to "Youpi ! ✦", "de" to "Huiii! ✦", "ru" to "Полетели! ✦", "ar" to "انطلاق! ✦", "id" to "Terbang! ✦"),
        "喵~ 心情变更好啦 ✦" to mapOf("zh-tw" to "喵~ 心情變更好啦 ✦", "en" to "Purr~ Feeling happier! ✦", "ja" to "にゃ〜 気分が上がったよ ✦", "ko" to "야옹~ 기분이 좋아졌어요 ✦", "es" to "Miau~ ¡Me siento más feliz! ✦", "fr" to "Miaou~ Je me sens mieux ! ✦", "de" to "Miau~ Jetzt geht's mir besser! ✦", "ru" to "Мур~ Настроение стало лучше! ✦", "ar" to "مياو~ أشعر بسعادة أكبر! ✦"),
        "星尘小零食真好吃 ✦" to mapOf("zh-tw" to "星塵小零食真好吃 ✦", "en" to "Yummy stardust treat! ✦", "ja" to "星屑おやつおいしい！✦", "ko" to "별빛 간식 맛있어요! ✦", "es" to "¡Delicioso bocadillo estelar! ✦", "fr" to "Délicieuse friandise stellaire ! ✦", "de" to "Leckerer Sternenstaub-Snack! ✦", "ru" to "Вкусное звёздное лакомство! ✦", "ar" to "وجبة غبار النجوم لذيذة! ✦"),

        // ---------- Community / Plaza / Toolbox ----------
        "碰一碰交友" to mapOf("zh-tw" to "碰一碰交友", "en" to "Bump to Friend", "ja" to "タッチで友達追加", "ko" to "터치로 친구 추가", "es" to "Chocar y Conectar", "fr" to "Rencontre NFC", "de" to "NFC-Freunde", "pt" to "Toque para Conectar", "ru" to "Друзья касанием", "ar" to "إضافة باللمس", "id" to "Sentuh Tambah Teman"),
        "发布动态" to mapOf("zh-tw" to "發布動態", "en" to "Post", "ja" to "投稿", "ko" to "게시", "es" to "Publicar", "fr" to "Publier", "de" to "Posten", "pt" to "Publicar", "ru" to "Опубликовать", "ar" to "نشر", "id" to "Posting"),
        "一键安装" to mapOf("zh-tw" to "一鍵安裝", "en" to "Install", "ja" to "インストール", "ko" to "설치", "es" to "Instalar", "fr" to "Installer", "de" to "Installieren", "pt" to "Instalar", "ru" to "Установить", "ar" to "تثبيت", "id" to "Pasang"),
        "已安装 ✓" to mapOf("zh-tw" to "已安裝 ✓", "en" to "Installed ✓", "ja" to "導入済 ✓", "ko" to "설치됨 ✓", "es" to "Instalado ✓", "fr" to "Installé ✓", "de" to "Installiert ✓", "pt" to "Instalado ✓", "ru" to "Установлено ✓", "ar" to "مثبّت ✓", "id" to "Terpasang ✓"),
        "提交开源插件" to mapOf("zh-tw" to "提交開源外掛", "en" to "Submit Plugin", "ja" to "プラグイン提出", "ko" to "플러그인 제출", "es" to "Enviar Plugin", "fr" to "Soumettre Plugin", "de" to "Plugin einreichen", "pt" to "Enviar Plugin", "ru" to "Отправить плагин", "ar" to "إرسال إضافة", "id" to "Kirim Plugin"),
        "全部" to mapOf("zh-tw" to "全部", "en" to "All", "ja" to "すべて", "ko" to "전체", "es" to "Todos", "fr" to "Tous", "de" to "Alle", "ru" to "Все", "ar" to "الكل", "id" to "Semua"),
        "已安装" to mapOf("zh-tw" to "已安裝", "en" to "Installed", "ja" to "導入済", "ko" to "설치됨", "es" to "Instalado", "fr" to "Installé", "de" to "Installiert", "ru" to "Установлено", "ar" to "مثبّت", "id" to "Terpasang"),
        "研发" to mapOf("zh-tw" to "研發", "en" to "Dev", "ja" to "開発", "ko" to "개발", "es" to "Dev", "fr" to "Dev", "de" to "Dev", "ru" to "Разработка", "ar" to "تطوير"),
        "效率" to mapOf("zh-tw" to "效率", "en" to "Productivity", "ja" to "効率", "ko" to "생산성", "es" to "Productividad", "fr" to "Productivité", "de" to "Effizienz", "ru" to "Продуктивность", "ar" to "إنتاجية"),
        "AI 工具" to mapOf("zh-tw" to "AI 工具", "en" to "AI Tools", "ja" to "AIツール", "ko" to "AI 도구", "es" to "Herramientas IA", "fr" to "Outils IA", "de" to "KI-Tools", "ru" to "AI-инструменты", "ar" to "أدوات AI"),
        "MCP 集成" to mapOf("zh-tw" to "MCP 整合", "en" to "MCP", "ja" to "MCP連携", "ko" to "MCP 연동", "es" to "MCP", "fr" to "MCP", "de" to "MCP", "ru" to "MCP", "ar" to "MCP"),
        "自动化" to mapOf("zh-tw" to "自動化", "en" to "Automation", "ja" to "自動化", "ko" to "자동화", "es" to "Automatización", "fr" to "Automatisation", "de" to "Automatisierung", "ru" to "Автоматизация", "ar" to "أتمتة"),
        "生活" to mapOf("zh-tw" to "生活", "en" to "Lifestyle", "ja" to "生活", "ko" to "생활", "es" to "Vida", "fr" to "Vie", "de" to "Alltag", "ru" to "Жизнь", "ar" to "الحياة"),

        // ---------- Settings Badges, Status Lines & Subtitles ----------
        "自定义模型" to mapOf("zh-tw" to "自訂模型", "en" to "Custom Model", "ja" to "カスタムモデル", "ko" to "사용자 모델", "es" to "Modelo Propio", "fr" to "Modèle Perso", "de" to "Eigenes Modell", "ru" to "Своя модель", "ar" to "نموذج مخصص"),
        "路由就绪" to mapOf("zh-tw" to "路由就緒", "en" to "Route Ready", "ja" to "ルート準備完了", "ko" to "라우트 준비됨", "es" to "Ruta Lista", "fr" to "Route Prête", "de" to "Route bereit", "ru" to "Маршрут готов", "ar" to "المسار جاهز"),
        "自动最强 ✓" to mapOf("zh-tw" to "自動最強 ✓", "en" to "Auto Best ✓", "ja" to "自動最適 ✓", "ko" to "자동 최강 ✓", "es" to "Auto Mejor ✓", "fr" to "Auto Meilleur ✓", "de" to "Auto-Beste ✓", "ru" to "Авто-лучший ✓", "ar" to "الأقوى تلقائياً ✓"),
        "已指定 ✓" to mapOf("zh-tw" to "已指定 ✓", "en" to "Assigned ✓", "ja" to "指定済 ✓", "ko" to "지정됨 ✓", "es" to "Asignado ✓", "fr" to "Assigné ✓", "de" to "Zugewiesen ✓", "ru" to "Назначено ✓", "ar" to "مُعيّن ✓"),
        "在线 ✓" to mapOf("zh-tw" to "線上 ✓", "en" to "Online ✓", "ja" to "オンライン ✓", "ko" to "온라인 ✓", "es" to "En línea ✓", "fr" to "En ligne ✓", "de" to "Online ✓", "ru" to "В сети ✓", "ar" to "متصل ✓"),
        "已配对" to mapOf("zh-tw" to "已配對", "en" to "Paired", "ja" to "ペアリング済", "ko" to "페어링됨", "es" to "Vinculado", "fr" to "Appairé", "de" to "Gekoppelt", "ru" to "Сопряжено", "ar" to "مقترن"),
        "去配对" to mapOf("zh-tw" to "去配對", "en" to "Pair", "ja" to "ペアリング", "ko" to "페어링", "es" to "Vincular", "fr" to "Appairer", "de" to "Koppeln", "ru" to "Сопрячь", "ar" to "اقتران"),
        "端侧就绪" to mapOf("zh-tw" to "端側就緒", "en" to "On-Device Ready", "ja" to "端末内準備済", "ko" to "온디바이스 준비", "es" to "Listo Local", "fr" to "Prêt Local", "de" to "Lokal bereit", "ru" to "Локально готово", "ar" to "جاهز محلياً"),
        "下载中" to mapOf("zh-tw" to "下載中", "en" to "Downloading", "ja" to "ダウンロード中", "ko" to "다운로드 중", "es" to "Descargando", "fr" to "Téléchargement", "de" to "Lädt herunter", "ru" to "Загрузка", "ar" to "جارٍ التنزيل"),
        "云端已配" to mapOf("zh-tw" to "雲端已配", "en" to "Cloud Ready", "ja" to "クラウド設定済", "ko" to "클라우드 설정됨", "es" to "Nube Lista", "fr" to "Cloud Prêt", "de" to "Cloud bereit", "ru" to "Облако готово", "ar" to "السحابة جاهزة"),
        "端侧语音 Pro" to mapOf("zh-tw" to "端側語音 Pro", "en" to "On-Device Voice Pro", "ja" to "端末音声 Pro", "ko" to "온디바이스 음성 Pro", "es" to "Voz Local Pro", "fr" to "Voix Locale Pro", "de" to "Lokale Sprache Pro", "ru" to "Локальный голос Pro", "ar" to "صوت محلي Pro"),
        "始终播报" to mapOf("zh-tw" to "始終播報", "en" to "Always Speak", "ja" to "常に読み上げ", "ko" to "항상 안내", "es" to "Siempre Hablar", "fr" to "Toujours Lire", "de" to "Immer vorlesen", "ru" to "Всегда озвучивать", "ar" to "نطق دائماً"),
        "仅耳机/车载蓝牙" to mapOf("zh-tw" to "僅耳機/車載藍牙", "en" to "Headset / Car BT Only", "ja" to "イヤホン/車載BTのみ", "ko" to "이어폰/차량 BT만", "es" to "Solo Auriculares/Auto", "fr" to "Casque / Auto BT", "de" to "Nur Kopfhörer/Auto", "ru" to "Только наушники/авто", "ar" to "السماعة / السيارة فقط"),
        "智能省流中" to mapOf("zh-tw" to "智慧省流中", "en" to "Smart Token Saver", "ja" to "トークン節約中", "ko" to "스마트 토큰 절약 중", "es" to "Ahorro Inteligente", "fr" to "Économie Active", "de" to "Smart-Sparmodus", "ru" to "Умная экономия", "ar" to "توفير ذكي"),
        "效率加速" to mapOf("zh-tw" to "效率加速", "en" to "Speed Boost", "ja" to "高速化", "ko" to "속도 가속", "es" to "Aceleración", "fr" to "Accélération", "de" to "Beschleunigung", "ru" to "Ускорение", "ar" to "تسريع الأداء"),
        "无线调试与无障碍已就绪 · 支持后台独立虚拟屏与输入法隔离" to mapOf("zh-tw" to "無線除錯與無障礙已就緒 · 支援後台獨立虛擬屏與輸入法隔離", "en" to "Wireless ADB & Accessibility ready · Background virtual display & IME isolation active", "ja" to "ワイヤレスデバッグとユーザー補助が有効 · 独立仮想画面とIME分離が利用可能", "ko" to "무선 디버깅 및 접근성 준비됨 · 백그라운드 가상 화면 및 입력기 격리 지원", "es" to "ADB inalámbrico y Accesibilidad listos · Pantalla virtual e IME aislado activos", "fr" to "ADB sans fil et Accessibilité prêts · Écran virtuel et isolation IME actifs", "de" to "WLAN-ADB & Bedienungshilfen bereit · Virtuelles Display & IME-Isolation aktiv", "ru" to "Беспроводной ADB и спецвозможности готовы · Виртуальный экран активен", "ar" to "تصحيح لاسلكي وإمكانية الوصول جاهزان · الشاشة الافتراضية وعزل الإدخال مفعّلان"),
        "无障碍操控已开启 · 配对无线调试即可解锁后台独立虚拟屏" to mapOf("zh-tw" to "無障礙操控已開啟 · 配對無線除錯即可解鎖後台獨立虛擬屏", "en" to "Accessibility enabled · Pair Wireless ADB to unlock background virtual displays", "ja" to "ユーザー補助が有効 · ワイヤレスデバッグ接続で独立仮想画面を解放", "ko" to "접근성 활성화됨 · 무선 디버깅 페어링 시 백그라운드 가상 화면 해제", "es" to "Accesibilidad activa · Vincula ADB inalámbrico para pantallas virtuales", "fr" to "Accessibilité activée · Appairez ADB sans fil pour l'écran virtuel", "de" to "Bedienungshilfen aktiv · WLAN-ADB koppeln für virtuelles Display", "ru" to "Спецвозможности включены · Подключите ADB для виртуального экрана", "ar" to "إمكانية الوصول مفعّلة · اقرن التصحيح اللاسلكي لتفعيل الشاشة الافتراضية"),
        "统一管理麦克风、无障碍操控、通知读取与无线调试配对" to mapOf("zh-tw" to "統一管理麥克風、無障礙操控、通知讀取與無線除錯配對", "en" to "Manage Microphone, Accessibility, Notifications, and Wireless ADB pairing", "ja" to "マイク・ユーザー補助・通知・ワイヤレスデバッグを一括管理", "ko" to "마이크 · 접근성 · 알림 · 무선 디버깅 페어링 통합 관리", "es" to "Gestiona micrófono, accesibilidad, notificaciones y ADB inalámbrico", "fr" to "Gérer micro, accessibilité, notifications et appairage ADB sans fil", "de" to "Mikrofon, Bedienungshilfen, Benachrichtigungen & WLAN-ADB verwalten", "ru" to "Управление микрофоном, спецвозможностями, уведомлениями и ADB", "ar" to "إدارة الميكروفون وإمكانية الوصول والإشعارات والتصحيح اللاسلكي"),
        "任务执行中静默生效 (0x)" to mapOf("zh-tw" to "任務執行中靜默生效 (0x)", "en" to "Active silently during tasks (0x)", "ja" to "タスク実行中に有効 (0x)", "ko" to "작업 실행 중 적용됨 (0x)", "es" to "Activo en tareas (0x)", "fr" to "Actif pendant les tâches (0x)", "de" to "Aktiv bei Aufgaben (0x)", "ru" to "Активно в задачах (0x)", "ar" to "مفعّل أثناء المهام (0x)"),
        "仅任务期间静默启用" to mapOf("zh-tw" to "僅任務期間靜默啟用", "en" to "Enabled silently during tasks only", "ja" to "タスク中のみ自動有効", "ko" to "작업 중에만 자동 적용", "es" to "Solo durante tareas", "fr" to "Actif uniquement pendant les tâches", "de" to "Nur während Aufgaben aktiv", "ru" to "Только во время задач", "ar" to "يعمل أثناء المهام فقط"),
        "已开启偏好（待连接无线调试）" to mapOf("zh-tw" to "已開啟偏好（待連接無線除錯）", "en" to "Enabled (awaiting Wireless ADB)", "ja" to "有効（ワイヤレスデバッグ待機）", "ko" to "켜짐 (무선 디버깅 연결 대기)", "es" to "Activado (esperando ADB)", "fr" to "Activé (en attente d'ADB)", "de" to "Aktiviert (wartet auf WLAN-ADB)", "ru" to "Включено (ожидание ADB)", "ar" to "مفعّل (بانتظار التصحيح اللاسلكي)"),
        "Notion · Sentry · GitHub · Cloudflare Workers AI · Linear · Figma · Supabase 等一键引导接入" to mapOf("zh-tw" to "Notion · Sentry · GitHub · Cloudflare Workers AI · Linear · Figma · Supabase 等一鍵引導接入", "en" to "Guided OAuth & setup for Notion, Sentry, GitHub, Cloudflare, Linear, Figma & Supabase", "ja" to "Notion・Sentry・GitHub・Cloudflare・Linear・Figma等をガイド連携", "ko" to "Notion · Sentry · GitHub · Cloudflare · Linear · Figma 원클릭 연동", "es" to "Conexión guiada para Notion, Sentry, GitHub, Cloudflare, Linear y Figma", "fr" to "Connexion guidée pour Notion, Sentry, GitHub, Cloudflare, Linear et Figma", "de" to "Geführte Einrichtung für Notion, Sentry, GitHub, Cloudflare, Linear & Figma", "ru" to "Подключение Notion, Sentry, GitHub, Cloudflare, Linear и Figma", "ar" to "ربط موجه لخدمات Notion وSentry وGitHub وCloudflare وLinear وFigma"),
        "配置 GPT-Image / Flux / Gemini / 万相 / Sora 2 / Veo / 可灵，支持对话直显与发小红书/抖音" to mapOf("zh-tw" to "設定 GPT-Image / Flux / Gemini / 萬相 / Sora 2 / Veo / 可靈", "en" to "Configure GPT-Image, Flux, Gemini, Wanx, Sora 2, Veo & Kling for chat generation", "ja" to "GPT-Image・Flux・Gemini・Sora 2・Veo等の画像/動画生成モデル設定", "ko" to "GPT-Image · Flux · Gemini · Sora 2 · Veo 등 이미지/비디오 모델 설정", "es" to "Configura GPT-Image, Flux, Gemini, Sora 2 y Veo para generación", "fr" to "Configurer GPT-Image, Flux, Gemini, Sora 2 et Veo pour la génération", "de" to "GPT-Image, Flux, Gemini, Sora 2 & Veo für Bild-/Videogenerierung einrichten", "ru" to "Настройка GPT-Image, Flux, Gemini, Sora 2 и Veo", "ar" to "إعداد GPT-Image وFlux وGemini وSora 2 وVeo لتوليد الصور والفيديو"),
        "一键开启 HTTP / OpenAI / 广播接口，让手机脚本、gsh / Go、微信语音与电脑软件直接指挥 Sol" to mapOf("zh-tw" to "一鍵開啟 HTTP / OpenAI / 廣播介面，讓外部腳本與電腦軟體直接指揮 Sol", "en" to "Enable HTTP, OpenAI-compatible & broadcast APIs for scripts and external apps", "ja" to "HTTP・OpenAI互換・ブロードキャストAPIを有効化し外部アプリから操作", "ko" to "HTTP · OpenAI 호환 · 브로드캐스트 API를 켜고 외부 스크립트에서 제어", "es" to "Activa APIs HTTP y OpenAI para scripts y apps externas", "fr" to "Activer les API HTTP et OpenAI pour scripts et apps externes", "de" to "HTTP- & OpenAI-APIs für Skripte und externe Apps aktivieren", "ru" to "Включите HTTP и OpenAI API для скриптов и внешних приложений", "ar" to "تفعيل واجهات HTTP وOpenAI للتحكم عبر السكربتات والتطبيقات الخارجية"),
        "未配置可用模型 · 在普通对话开发软件与调用多模态生图/生视频前请先添加模型" to mapOf("zh-tw" to "未設定可用模型 · 請先新增模型", "en" to "No model configured yet · Add a model before building apps or generating media", "ja" to "利用可能なモデル未設定 · 先にモデルを追加してください", "ko" to "사용 가능한 모델 없음 · 먼저 모델을 추가해 주세요", "es" to "Sin modelo configurado · Añade un modelo primero", "fr" to "Aucun modèle configuré · Ajoutez d'abord un modèle", "de" to "Kein Modell konfiguriert · Bitte zuerst ein Modell hinzufügen", "ru" to "Модель не настроена · Сначала добавьте модель", "ar" to "لم يُعدّ نموذج بعد · أضف نموذجاً أولاً"),
        "端到端加密连接你的电脑，手机随时远程指挥代码与开发终端" to mapOf("zh-tw" to "端到端加密連接你的電腦，手機隨時遠端指揮程式碼與開發終端", "en" to "End-to-end encrypted link to control your computer's code and dev terminal from phone", "ja" to "E2E暗号化でPCに接続し、スマホからコード開発とターミナルを遠隔操作", "ko" to "종단간 암호화로 PC에 연결해 모바일에서 원격 코딩 및 터미널 제어", "es" to "Conexión cifrada E2E para controlar tu PC y terminal de código", "fr" to "Lien chiffré E2E pour piloter votre PC et terminal de code", "de" to "Ende-zu-Ende-verschlüsselte Verbindung zu deinem PC-Entwicklungsterminal", "ru" to "Сквозное шифрование для удалённого управления ПК и терминалом", "ar" to "اتصال مشفر بالكامل للتحكم في حاسوبك وطرفية البرمجة من الهاتف"),
        "关联 GitHub 账号，查仓库进度、提 Issue 并联动远程编程" to mapOf("zh-tw" to "關聯 GitHub 帳號，查倉庫進度、提 Issue 並連動遠端程式設計", "en" to "Link GitHub to browse repos, file issues, and hand off fixes to remote coding", "ja" to "GitHubを連携してリポジトリ・Issue確認やリモート修正を実行", "ko" to "GitHub 계정 연결 · 저장소·이슈 조회 및 원격 코딩 연동", "es" to "Vincula GitHub para ver repos, crear issues y programar en remoto", "fr" to "Liez GitHub pour parcourir les dépôts et créer des issues", "de" to "GitHub verknüpfen für Repos, Issues und Remote-Coding", "ru" to "Подключите GitHub для репозиториев, задач и удалённой разработки", "ar" to "اربط GitHub لتصفح المستودعات وإنشاء التذاكر والبرمجة عن بُعد"),
        "毫秒级自动跳过主流 App 开屏广告与青少年弹窗，零输入法干扰" to mapOf("zh-tw" to "毫秒級自動跳過主流 App 開屏廣告與青少年彈窗，零輸入法干擾", "en" to "Auto-skip splash ads and popups in milliseconds with zero IME interference", "ja" to "起動画面広告やポップアップをミリ秒単位で自動スキップ", "ko" to "앱 시작 광고 및 팝업을 밀리초 단위로 자동 건너뛰기", "es" to "Salta anuncios de inicio en milisegundos sin interferir con el teclado", "fr" to "Ignore les pubs au démarrage en quelques millisecondes", "de" to "Überspringt Startwerbung in Millisekunden ohne Tastaturstörung", "ru" to "Мгновенный автопропуск рекламы при запуске приложений", "ar" to "تخطي إعلانات البداية والنوافذ المنبثقة خلال أجزاء من الثانية"),
        "待授予系统通知读取权限 · 点击开关前往开启" to mapOf("zh-tw" to "待授予系統通知讀取權限 · 點擊開關前往開啟", "en" to "Notification access needed · Tap switch to enable", "ja" to "通知アクセス権限が必要です · タップして有効化", "ko" to "알림 접근 권한 필요 · 스위치를 눌러 켜세요", "es" to "Requiere acceso a notificaciones · Pulsa para activar", "fr" to "Accès aux notifications requis · Appuyez pour activer", "de" to "Benachrichtigungszugriff erforderlich · Zum Aktivieren tippen", "ru" to "Нужен доступ к уведомлениям · Нажмите для включения", "ar" to "مطلوب إذن قراءة الإشعارات · انقر للتفعيل"),
        "设置每日早报、定时打卡、价格监控与跨天长期目标执行" to mapOf("zh-tw" to "設定每日早報、定時打卡、價格監控與跨天長期目標執行", "en" to "Set daily briefings, scheduled check-ins, price watches, and multi-day goals", "ja" to "毎朝のブリーフィング・定時実行・価格監視・長期目標を設定", "ko" to "매일 브리핑 · 예약 체크인 · 가격 모니터링 · 장기 목표 설정", "es" to "Configura resúmenes diarios, alertas de precios y metas", "fr" to "Définissez briefings quotidiens, alertes de prix et objectifs", "de" to "Tägliche Briefings, Preisüberwachung und Langzeitziele einrichten", "ru" to "Настройте ежедневные сводки, мониторинг цен и долгосрочные цели", "ar" to "إعداد الملخصات اليومية ومراقبة الأسعار والأهداف طويلة المدى"),
        "集中管理历史研究报告、长文汇总与多格式导出分享" to mapOf("zh-tw" to "集中管理歷史研究報告、長文彙總與多格式匯出分享", "en" to "Manage saved research reports, summaries, and multi-format exports", "ja" to "保存したレポートや長文まとめを管理し、複数形式で出力・共有", "ko" to "연구 보고서 · 장문 요약 보관 및 다중 포맷 내보내기", "es" to "Gestiona informes guardados, resúmenes y exportaciones", "fr" to "Gérer les rapports, résumés et exports multi-formats", "de" to "Forschungsberichte, Zusammenfassungen & Exporte verwalten", "ru" to "Управление отчётами, сводками и экспортом", "ar" to "إدارة التقارير المحفوظة والملخصات والتصدير بصيغ متعددة"),

        // ---------- Main Screen Task Steps, Replay, Virtual Screen & Onboarding ----------
        "▶ 回放" to mapOf("zh-tw" to "▶ 回放", "en" to "▶ Replay", "ja" to "▶ 再生", "ko" to "▶ 재생", "es" to "▶ Repetir", "fr" to "▶ Rejouer", "de" to "▶ Abspielen", "ru" to "▶ Повтор", "ar" to "▶ إعادة العرض"),
        "预览 ›" to mapOf("zh-tw" to "預覽 ›", "en" to "Preview ›", "ja" to "プレビュー ›", "ko" to "미리보기 ›", "es" to "Ver ›", "fr" to "Aperçu ›", "de" to "Vorschau ›", "ru" to "Просмотр ›", "ar" to "معاينة ›"),
        "打开 ›" to mapOf("zh-tw" to "開啟 ›", "en" to "Open ›", "ja" to "開く ›", "ko" to "열기 ›", "es" to "Abrir ›", "fr" to "Ouvrir ›", "de" to "Öffnen ›", "ru" to "Открыть ›", "ar" to "فتح ›"),
        "⚡ 多分身并发中" to mapOf("zh-tw" to "⚡ 多分身併發中", "en" to "⚡ Parallel Agents Running", "ja" to "⚡ マルチ並列実行中", "ko" to "⚡ 다중 에이전트 병렬 실행 중", "es" to "⚡ Agentes en Paralelo", "fr" to "⚡ Agents en Parallèle", "de" to "⚡ Parallele Agenten aktiv", "ru" to "⚡ Параллельный запуск", "ar" to "⚡ وكلاء متوازون قيد التشغيل"),
        "⚡ 多分身并行完成" to mapOf("zh-tw" to "⚡ 多分身並行完成", "en" to "⚡ Parallel Agents Done", "ja" to "⚡ マルチ並列完了", "ko" to "⚡ 다중 병렬 완료", "es" to "⚡ Paralelo Completado", "fr" to "⚡ Parallèle Terminé", "de" to "⚡ Parallel abgeschlossen", "ru" to "⚡ Параллельно завершено", "ar" to "⚡ اكتمل التشغيل المتوازي"),
        "重播" to mapOf("zh-tw" to "重播", "en" to "Replay", "ja" to "もう一度", "ko" to "다시 재생", "es" to "Repetir", "fr" to "Rejouer", "de" to "Neu abspielen", "ru" to "Сначала", "ar" to "إعادة"),
        "收起较早步骤 ▾" to mapOf("zh-tw" to "收合較早步驟 ▾", "en" to "Hide earlier steps ▾", "ja" to "以前のステップを閉じる ▾", "ko" to "이전 단계 접기 ▾", "es" to "Ocultar pasos anteriores ▾", "fr" to "Masquer les étapes ▾", "de" to "Frühere Schritte ausblenden ▾", "ru" to "Скрыть ранние шаги ▾", "ar" to "إخفاء الخطوات السابقة ▾"),
        "已暂停本次执行，可展开查看过程" to mapOf("zh-tw" to "已暫停本次執行，可展開查看過程", "en" to "Execution paused · Tap to expand steps", "ja" to "実行を一時停止しました · タップで詳細表示", "ko" to "실행이 중지됨 · 탭하여 과정 보기", "es" to "Ejecución pausada · Pulsa para ver detalles", "fr" to "Exécution en pause · Appuyez pour voir les étapes", "de" to "Ausführung pausiert · Tippen für Details", "ru" to "Выполнение приостановлено · Нажмите для подробностей", "ar" to "تم إيقاف التنفيذ مؤقتاً · انقر لعرض الخطوات"),
        "点此展开查看全部执行过程" to mapOf("zh-tw" to "點此展開查看全部執行過程", "en" to "Tap to expand full execution trace", "ja" to "タップして全実行履歴を表示", "ko" to "탭하여 전체 실행 과정 보기", "es" to "Pulsa para ver todo el proceso", "fr" to "Appuyez pour voir toute l'exécution", "de" to "Tippen für den gesamten Ablauf", "ru" to "Нажмите, чтобы раскрыть все шаги", "ar" to "انقر لعرض جميع خطوات التنفيذ"),
        "后台独立虚拟屏 · 实时就绪" to mapOf("zh-tw" to "後台獨立虛擬屏 · 即時就緒", "en" to "Background Virtual Display · Ready", "ja" to "バックグラウンド仮想画面 · 準備完了", "ko" to "백그라운드 가상 화면 · 준비됨", "es" to "Pantalla Virtual · Lista", "fr" to "Écran Virtuel · Prêt", "de" to "Virtuelles Display · Bereit", "ru" to "Виртуальный экран · Готов", "ar" to "شاشة افتراضية خلفية · جاهزة"),
        "已开启输入法隔离 · 不影响主屏打字与语音" to mapOf("zh-tw" to "已開啟輸入法隔離 · 不影響主屏打字與語音", "en" to "IME Isolation On · Main screen typing & voice unaffected", "ja" to "IME分離オン · メイン画面の入力に影響しません", "ko" to "입력기 격리 켜짐 · 메인 화면 입력 방해 없음", "es" to "IME aislado · No interfiere con tu teclado ni voz", "fr" to "Isolation IME · N'affecte ni clavier ni voix", "de" to "IME-Isolation aktiv · Hauptbildschirm ungestört", "ru" to "Изоляция ввода · Не мешает печати и голосу", "ar" to "عزل الإدخال مفعّل · لا يؤثر على الكتابة أو الصوت"),
        "执行中" to mapOf("zh-tw" to "執行中", "en" to "Running", "ja" to "実行中", "ko" to "실행 중", "es" to "Ejecutando", "fr" to "En cours", "de" to "Läuft", "ru" to "Выполняется", "ar" to "قيد التنفيذ"),
        "实时" to mapOf("zh-tw" to "即時", "en" to "LIVE", "ja" to "ライブ", "ko" to "실시간", "es" to "EN VIVO", "fr" to "DIRECT", "de" to "LIVE", "ru" to "LIVE", "ar" to "مباشر"),
        "闪应用" to mapOf("zh-tw" to "閃應用", "en" to "Flash Apps", "ja" to "フラッシュアプリ", "ko" to "플래시 앱", "es" to "Apps Flash", "fr" to "Apps Flash", "de" to "Flash-Apps", "ru" to "Флеш-приложения", "ar" to "تطبيقات سريعة"),
        "复制代码" to mapOf("zh-tw" to "複製程式碼", "en" to "Copy code", "ja" to "コードをコピー", "ko" to "코드 복사", "es" to "Copiar código", "fr" to "Copier le code", "de" to "Code kopieren", "ru" to "Копировать код", "ar" to "نسخ الكود"),

        // ---------- Login / Account Dialogs ----------
        "GitHub 账号快捷登录" to mapOf("zh-tw" to "GitHub 帳號快捷登入", "en" to "Sign In with GitHub", "ja" to "GitHubアカウントでログイン", "ko" to "GitHub 계정 빠른 로그인", "es" to "Iniciar sesión con GitHub", "fr" to "Connexion via GitHub", "de" to "Mit GitHub anmelden", "ru" to "Вход через GitHub", "ar" to "تسجيل الدخول عبر GitHub"),
        "验证中…" to mapOf("zh-tw" to "驗證中…", "en" to "Verifying…", "ja" to "確認中…", "ko" to "확인 중…", "es" to "Verificando…", "fr" to "Vérification…", "de" to "Wird geprüft…", "ru" to "Проверка…", "ar" to "جارٍ التحقق…"),
        "Sol Next 用户服务协议" to mapOf("zh-tw" to "Sol Next 使用者服務協議", "en" to "Sol Next Terms of Service", "ja" to "Sol Next 利用規約", "ko" to "Sol Next 이용약관", "es" to "Términos de Servicio de Sol Next", "fr" to "Conditions d'Utilisation Sol Next", "de" to "Sol Next Nutzungsbedingungen", "ru" to "Условия использования Sol Next", "ar" to "شروط خدمة Sol Next"),
        "Sol Next 隐私保护政策" to mapOf("zh-tw" to "Sol Next 隱私保護政策", "en" to "Sol Next Privacy Policy", "ja" to "Sol Next プライバシーポリシー", "ko" to "Sol Next 개인정보 처리방침", "es" to "Política de Privacidad de Sol Next", "fr" to "Politique de Confidentialité Sol Next", "de" to "Sol Next Datenschutzrichtlinie", "ru" to "Политика конфиденциальности Sol Next", "ar" to "سياسة خصوصية Sol Next"),
        "同意并继续" to mapOf("zh-tw" to "同意並繼續", "en" to "Agree & Continue", "ja" to "同意して続行", "ko" to "동의 및 계속", "es" to "Aceptar y Continuar", "fr" to "Accepter et Continuer", "de" to "Zustimmen & Weiter", "ru" to "Принять и продолжить", "ar" to "موافق والمتابعة"),
        "修改账号昵称" to mapOf("zh-tw" to "修改帳號暱稱", "en" to "Edit Display Name", "ja" to "表示名を変更", "ko" to "닉네임 변경", "es" to "Editar Nombre", "fr" to "Modifier le Nom", "de" to "Anzeigenamen ändern", "ru" to "Изменить имя", "ar" to "تعديل الاسم المعروض"),
        "新昵称（1–24 个字符）" to mapOf("zh-tw" to "新暱稱（1–24 個字元）", "en" to "New display name (1–24 chars)", "ja" to "新しい表示名（1〜24文字）", "ko" to "새 닉네임 (1–24자)", "es" to "Nuevo nombre (1–24 caracteres)", "fr" to "Nouveau nom (1–24 car.)", "de" to "Neuer Name (1–24 Zeichen)", "ru" to "Новое имя (1–24 символа)", "ar" to "الاسم الجديد (1–24 حرفاً)"),
        "保存中…" to mapOf("zh-tw" to "儲存中…", "en" to "Saving…", "ja" to "保存中…", "ko" to "저장 중…", "es" to "Guardando…", "fr" to "Enregistrement…", "de" to "Speichern…", "ru" to "Сохранение…", "ar" to "جارٍ الحفظ…"),
        "保存" to mapOf("zh-tw" to "儲存", "en" to "Save", "ja" to "保存", "ko" to "저장", "es" to "Guardar", "fr" to "Enregistrer", "de" to "Speichern", "ru" to "Сохранить", "ar" to "حفظ"),
        "修改登录密码" to mapOf("zh-tw" to "修改登入密碼", "en" to "Change Password", "ja" to "パスワードを変更", "ko" to "비밀번호 변경", "es" to "Cambiar Contraseña", "fr" to "Changer le Mot de Passe", "de" to "Passwort ändern", "ru" to "Изменить пароль", "ar" to "تغيير كلمة المرور"),
        "当前原密码" to mapOf("zh-tw" to "目前原密碼", "en" to "Current Password", "ja" to "現在のパスワード", "ko" to "현재 비밀번호", "es" to "Contraseña actual", "fr" to "Mot de passe actuel", "de" to "Aktuelles Passwort", "ru" to "Текущий пароль", "ar" to "كلمة المرور الحالية"),
        "新密码（至少 6 位）" to mapOf("zh-tw" to "新密碼（至少 6 位）", "en" to "New Password (min 6 chars)", "ja" to "新しいパスワード（6文字以上）", "ko" to "새 비밀번호 (6자 이상)", "es" to "Nueva contraseña (mín. 6)", "fr" to "Nouveau mot de passe (6+ car.)", "de" to "Neues Passwort (mind. 6 Zeichen)", "ru" to "Новый пароль (от 6 символов)", "ar" to "كلمة مرور جديدة (6 أحرف على الأقل)"),
        "确认新密码" to mapOf("zh-tw" to "確認新密碼", "en" to "Confirm New Password", "ja" to "新しいパスワードを確認", "ko" to "새 비밀번호 확인", "es" to "Confirmar contraseña", "fr" to "Confirmer le mot de passe", "de" to "Neues Passwort bestätigen", "ru" to "Подтвердите пароль", "ar" to "تأكيد كلمة المرور الجديدة"),
        "提交中…" to mapOf("zh-tw" to "提交中…", "en" to "Submitting…", "ja" to "送信中…", "ko" to "제출 중…", "es" to "Enviando…", "fr" to "Envoi…", "de" to "Wird gesendet…", "ru" to "Отправка…", "ar" to "جارٍ الإرسال…"),
        "确认修改" to mapOf("zh-tw" to "確認修改", "en" to "Update Password", "ja" to "変更を確定", "ko" to "변경 확인", "es" to "Confirmar Cambio", "fr" to "Confirmer", "de" to "Änderung bestätigen", "ru" to "Подтвердить", "ar" to "تأكيد التغيير"),
        "确认永久注销账号？" to mapOf("zh-tw" to "確認永久註銷帳號？", "en" to "Permanently Delete Account?", "ja" to "アカウントを完全削除しますか？", "ko" to "계정을 영구 삭제하시겠습니까?", "es" to "¿Eliminar cuenta permanentemente?", "fr" to "Supprimer définitivement le compte ?", "de" to "Konto dauerhaft löschen?", "ru" to "Удалить аккаунт навсегда?", "ar" to "حذف الحساب نهائياً؟"),
        "保留账号" to mapOf("zh-tw" to "保留帳號", "en" to "Keep Account", "ja" to "アカウントを保持", "ko" to "계정 유지", "es" to "Mantener Cuenta", "fr" to "Conserver le Compte", "de" to "Konto behalten", "ru" to "Оставить аккаунт", "ar" to "الاحتفاظ بالحساب"),
        "正在注销…" to mapOf("zh-tw" to "正在註銷…", "en" to "Deleting…", "ja" to "削除中…", "ko" to "삭제 중…", "es" to "Eliminando…", "fr" to "Suppression…", "de" to "Wird gelöscht…", "ru" to "Удаление…", "ar" to "جارٍ الحذف…"),
        "确认永久注销" to mapOf("zh-tw" to "確認永久註銷", "en" to "Delete Permanently", "ja" to "完全削除する", "ko" to "영구 삭제 확인", "es" to "Eliminar Definitivamente", "fr" to "Supprimer Définitivement", "de" to "Dauerhaft löschen", "ru" to "Удалить навсегда", "ar" to "تأكيد الحذف النهائي"),

        // ---------- OTA Update Sheet ----------
        "版本就绪" to mapOf("zh-tw" to "版本就緒", "en" to "Ready", "ja" to "準備完了", "ko" to "준비됨", "es" to "Listo", "fr" to "Prêt", "de" to "Bereit", "ru" to "Готово", "ar" to "جاهز"),
        "高速下载" to mapOf("zh-tw" to "高速下載", "en" to "Downloading", "ja" to "高速DL", "ko" to "고속 다운로드", "es" to "Descarga", "fr" to "Téléch.", "de" to "Download", "ru" to "Загрузка", "ar" to "تنزيل"),
        "签名校验" to mapOf("zh-tw" to "簽名校驗", "en" to "Verify", "ja" to "署名検証", "ko" to "서명 검증", "es" to "Verificar", "fr" to "Vérif.", "de" to "Prüfen", "ru" to "Проверка", "ar" to "التحقق"),
        "后台下载" to mapOf("zh-tw" to "後台下載", "en" to "Background", "ja" to "バックグラウンド", "ko" to "백그라운드", "es" to "Segundo plano", "fr" to "Arrière-plan", "de" to "Hintergrund", "ru" to "В фоне", "ar" to "في الخلفية"),
        "校验通过 · 立即安装" to mapOf("zh-tw" to "校驗通過 · 立即安裝", "en" to "Verified · Install Now", "ja" to "検証完了 · 今すぐインストール", "ko" to "검증 완료 · 지금 설치", "es" to "Verificado · Instalar", "fr" to "Vérifié · Installer", "de" to "Geprüft · Jetzt installieren", "ru" to "Проверено · Установить", "ar" to "تم التحقق · التثبيت الآن"),
        "切换节点重试更新" to mapOf("zh-tw" to "切換節點重試更新", "en" to "Retry Update", "ja" to "別ノードで再試行", "ko" to "다시 시도", "es" to "Reintentar", "fr" to "Réessayer", "de" to "Erneut versuchen", "ru" to "Повторить", "ar" to "إعادة المحاولة"),
        "立即下载并更新" to mapOf("zh-tw" to "立即下載並更新", "en" to "Download & Update", "ja" to "ダウンロードして更新", "ko" to "다운로드 및 업데이트", "es" to "Descargar y Actualizar", "fr" to "Télécharger et Mettre à Jour", "de" to "Herunterladen & Aktualisieren", "ru" to "Скачать и обновить", "ar" to "تنزيل وتحديث الآن"),
        "通用架构" to mapOf("zh-tw" to "通用架構", "en" to "Universal ABI", "ja" to "ユニバーサル", "ko" to "유니버설", "es" to "Universal", "fr" to "Universel", "de" to "Universal", "ru" to "Универсальный", "ar" to "شامل"),
        "正在下载更新" to mapOf("zh-tw" to "正在下載更新", "en" to "Downloading update", "ja" to "更新をダウンロード中", "ko" to "업데이트 다운로드 중", "es" to "Descargando actualización", "fr" to "Téléchargement de la mise à jour", "de" to "Update wird heruntergeladen", "ru" to "Загрузка обновления", "ar" to "جارٍ تنزيل التحديث"),
        "正在建立高速镜像连接…" to mapOf("zh-tw" to "正在建立高速鏡像連線…", "en" to "Connecting to high-speed mirror…", "ja" to "高速ミラーへ接続中…", "ko" to "고속 미러 서버 연결 중…", "es" to "Conectando al servidor espejo…", "fr" to "Connexion au miroir haut débit…", "de" to "Verbinde mit Hochgeschwindigkeits-Mirror…", "ru" to "Подключение к быстрому зеркалу…", "ar" to "جارٍ الاتصال بالخادم السريع…"),
        "安装包已通过 SHA-256 与官方证书一致性校验，点击下方按钮立即无损覆盖升级" to mapOf("zh-tw" to "安裝包已通過 SHA-256 與官方憑證一致性校驗，點擊下方按鈕立即無損覆蓋升級", "en" to "Package passed SHA-256 & official signature verification. Tap below to upgrade seamlessly.", "ja" to "SHA-256と公式署名の検証に合格しました。下のボタンから安全に更新できます。", "ko" to "SHA-256 및 공식 서명 검증을 통과했습니다. 아래 버튼을 눌러 안전하게 업그레이드하세요.", "es" to "Paquete verificado con SHA-256 y firma oficial. Pulsa abajo para actualizar.", "fr" to "Paquet vérifié (SHA-256 et signature officielle). Appuyez ci-dessous pour installer.", "de" to "Paket per SHA-256 & offizieller Signatur geprüft. Unten tippen zum Aktualisieren.", "ru" to "Пакет прошёл проверку SHA-256 и подписи. Нажмите ниже для обновления.", "ar" to "تم التحقق من الحزمة عبر SHA-256 والتوقيع الرسمي. انقر أدناه للترقية بأمان."),
        "向下滑动查看完整更新日志 ↓" to mapOf("zh-tw" to "向下滑動查看完整更新日誌 ↓", "en" to "Scroll down for full changelog ↓", "ja" to "下にスクロールして変更履歴を見る ↓", "ko" to "아래로 스크롤하여 전체 변경 내역 보기 ↓", "es" to "Desliza hacia abajo para ver los cambios ↓", "fr" to "Faites défiler pour voir le journal complet ↓", "de" to "Nach unten scrollen für alle Änderungen ↓", "ru" to "Прокрутите вниз для списка изменений ↓", "ar" to "اسحب للأسفل لعرض سجل التغييرات الكامل ↓"),

        // ---------- Onboarding ----------
        "开启 Sol Next 旗舰体验" to mapOf("zh-tw" to "開啟 Sol Next 旗艦體驗", "en" to "Unlock Sol Next", "ja" to "Sol Next をはじめよう", "ko" to "Sol Next 시작하기", "es" to "Desbloquea Sol Next", "fr" to "Démarrez Sol Next", "de" to "Sol Next starten", "ru" to "Откройте Sol Next", "ar" to "ابدأ تجربة Sol Next"),
        "切换账号" to mapOf("zh-tw" to "切換帳號", "en" to "Switch", "ja" to "切替", "ko" to "전환", "es" to "Cambiar", "fr" to "Changer", "de" to "Wechseln", "ru" to "Сменить", "ar" to "تبديل"),
        "推荐" to mapOf("zh-tw" to "推薦", "en" to "Recommended", "ja" to "推奨", "ko" to "추천", "es" to "Recomendado", "fr" to "Recommandé", "de" to "Empfohlen", "ru" to "Реком.", "ar" to "موصى به"),
        "可选" to mapOf("zh-tw" to "可選", "en" to "Optional", "ja" to "任意", "ko" to "선택", "es" to "Opcional", "fr" to "Optionnel", "de" to "Optional", "ru" to "Необяз.", "ar" to "اختياري"),
        "一键授权" to mapOf("zh-tw" to "一鍵授權", "en" to "Grant", "ja" to "許可する", "ko" to "허용", "es" to "Permitir", "fr" to "Autoriser", "de" to "Erlauben", "ru" to "Разрешить", "ar" to "سماح"),
        "去开启" to mapOf("zh-tw" to "去開啟", "en" to "Enable", "ja" to "有効化", "ko" to "켜기", "es" to "Activar", "fr" to "Activer", "de" to "Aktivieren", "ru" to "Включить", "ar" to "تفعيل"),
        "开悬浮窗" to mapOf("zh-tw" to "開懸浮窗", "en" to "Overlay", "ja" to "重ねて表示", "ko" to "오버레이", "es" to "Flotante", "fr" to "Superposition", "de" to "Overlay", "ru" to "Поверх окон", "ar" to "نافذة عائمة"),
        "允许后台" to mapOf("zh-tw" to "允許後台", "en" to "Keep-Alive", "ja" to "バックグラウンド", "ko" to "백그라운드", "es" to "Segundo plano", "fr" to "Arrière-plan", "de" to "Hintergrund", "ru" to "Фоновая работа", "ar" to "العمل بالخلفية"),
        "一键连接" to mapOf("zh-tw" to "一鍵連接", "en" to "Connect", "ja" to "接続", "ko" to "연결", "es" to "Conectar", "fr" to "Connecter", "de" to "Verbinden", "ru" to "Подключить", "ar" to "اتصال"),
        "暂不开启全部权限 · 稍后在设置中配置，先进入工作台 ›" to mapOf("zh-tw" to "暫不開啟全部權限 · 稍後在設定中配置，先進入工作台 ›", "en" to "Skip optional permissions for now · Enter Workspace ›", "ja" to "今はスキップしてワークスペースへ進む ›", "ko" to "나중에 설정하고 지금 워크스페이스로 입장 ›", "es" to "Omitir por ahora · Entrar al espacio de trabajo ›", "fr" to "Ignorer pour l'instant · Accéder à l'espace ›", "de" to "Vorerst überspringen · Zum Arbeitsbereich ›", "ru" to "Пропустить пока · Перейти в рабочую область ›", "ar" to "تخطي الأذونات الاختيارية الآن · الدخول إلى مساحة العمل ›"),
        "基础权限已全部就绪，稍后再配对后台副屏 · 立即进入 ›" to mapOf("zh-tw" to "基礎權限已全部就緒，稍後再配對後台副屏 · 立即進入 ›", "en" to "Core permissions ready · Pair virtual display later & Enter ›", "ja" to "基本権限の準備完了 · 仮想画面は後で設定して開始 ›", "ko" to "핵심 권한 준비됨 · 가상 화면은 나중에 연결하고 시작 ›", "es" to "Permisos listos · Vincular pantalla luego y entrar ›", "fr" to "Permissions prêtes · Entrer maintenant ›", "de" to "Kernberechtigungen bereit · Jetzt starten ›", "ru" to "Основные права готовы · Войти сейчас ›", "ar" to "الأذونات الأساسية جاهزة · الدخول الآن ›"),

        // ---------- Multi-Virtual-Screen & Model / CC-Switch ----------
        "多虚拟屏矩阵" to mapOf("zh-tw" to "多虛擬屏矩陣", "en" to "Multi-Screen", "ja" to "マルチ仮想画面", "ko" to "멀티 가상 화면", "es" to "Multipantalla", "fr" to "Multi-Écran", "de" to "Multi-Screen", "ru" to "Мультиэкран", "ar" to "شاشات متعددة"),
        "虚拟屏精控" to mapOf("zh-tw" to "虛擬屏精控", "en" to "Screen Focus", "ja" to "画面フォーカス", "ko" to "화면 집중 제어", "es" to "Enfoque", "fr" to "Focus Écran", "de" to "Fokus", "ru" to "Экран", "ar" to "تحكم الشاشة"),
        "⊞ 矩阵" to mapOf("zh-tw" to "⊞ 矩陣", "en" to "⊞ Grid", "ja" to "⊞ 一覧", "ko" to "⊞ 매트릭스", "es" to "⊞ Matriz", "fr" to "⊞ Grille", "de" to "⊞ Raster", "ru" to "⊞ Сетка", "ar" to "⊞ الشبكة"),
        "+ 新建屏" to mapOf("zh-tw" to "+ 新建屏", "en" to "+ New", "ja" to "+ 新規", "ko" to "+ 추가", "es" to "+ Nueva", "fr" to "+ Nouveau", "de" to "+ Neu", "ru" to "+ Новый", "ar" to "+ جديد"),
        "全关" to mapOf("zh-tw" to "全關", "en" to "Close All", "ja" to "全て閉じる", "ko" to "모두 닫기", "es" to "Cerrar Todo", "fr" to "Tout Fermer", "de" to "Alle schließen", "ru" to "Закрыть все", "ar" to "إغلاق الكل"),
        "连接虚拟屏" to mapOf("zh-tw" to "連接虛擬屏", "en" to "Connect", "ja" to "接続", "ko" to "연결", "es" to "Conectar", "fr" to "Connecter", "de" to "Verbinden", "ru" to "Подключить", "ar" to "اتصال"),
        "人工接管" to mapOf("zh-tw" to "人工接管", "en" to "Take Over", "ja" to "手動操作", "ko" to "직접 제어", "es" to "Tomar Control", "fr" to "Prendre la Main", "de" to "Übernehmen", "ru" to "Перехват", "ar" to "تولي التحكم"),
        "交回 Sol" to mapOf("zh-tw" to "交回 Sol", "en" to "Hand Back to Sol", "ja" to "Solに返す", "ko" to "Sol에 넘기기", "es" to "Devolver a Sol", "fr" to "Rendre à Sol", "de" to "Zurück an Sol", "ru" to "Вернуть Sol", "ar" to "إعادة إلى Sol"),
        "交回" to mapOf("zh-tw" to "交回", "en" to "Hand Back", "ja" to "返す", "ko" to "반환", "es" to "Devolver", "fr" to "Rendre", "de" to "Zurück", "ru" to "Вернуть", "ar" to "إعادة"),
        "接管" to mapOf("zh-tw" to "接管", "en" to "Take Over", "ja" to "操作", "ko" to "제어", "es" to "Control", "fr" to "Contrôle", "de" to "Steuern", "ru" to "Управление", "ar" to "تحكم"),
        "静音" to mapOf("zh-tw" to "靜音", "en" to "Mute", "ja" to "ミュート", "ko" to "음소거", "es" to "Silenciar", "fr" to "Muet", "de" to "Stumm", "ru" to "Без звука", "ar" to "كتم"),
        "已静音" to mapOf("zh-tw" to "已靜音", "en" to "Muted", "ja" to "ミュート中", "ko" to "음소거됨", "es" to "Silenciado", "fr" to "Muet", "de" to "Stumm", "ru" to "Без звука", "ar" to "مكتوم"),
        "有声" to mapOf("zh-tw" to "有聲", "en" to "Unmute", "ja" to "音声あり", "ko" to "소리 켜기", "es" to "Sonido", "fr" to "Son", "de" to "Ton an", "ru" to "Со звуком", "ar" to "تفعيل الصوت"),
        "返回" to mapOf("zh-tw" to "返回", "en" to "Back", "ja" to "戻る", "ko" to "뒤로", "es" to "Atrás", "fr" to "Retour", "de" to "Zurück", "ru" to "Назад", "ar" to "رجوع"),
        "桌面" to mapOf("zh-tw" to "桌面", "en" to "Home", "ja" to "ホーム", "ko" to "홈", "es" to "Inicio", "fr" to "Accueil", "de" to "Start", "ru" to "Домой", "ar" to "الرئيسية"),
        "移至主屏" to mapOf("zh-tw" to "移至主屏", "en" to "Move to Main", "ja" to "メインへ移動", "ko" to "메인 화면으로", "es" to "Mover a Principal", "fr" to "Vers Écran Principal", "de" to "Auf Hauptbildschirm", "ru" to "На главный экран", "ar" to "نقل للشاشة الرئيسية"),
        "主屏" to mapOf("zh-tw" to "主屏", "en" to "Main", "ja" to "メイン", "ko" to "메인", "es" to "Principal", "fr" to "Principal", "de" to "Haupt", "ru" to "Главный", "ar" to "الرئيسية"),
        "停止任务" to mapOf("zh-tw" to "停止任務", "en" to "Stop Task", "ja" to "タスク停止", "ko" to "작업 중지", "es" to "Detener", "fr" to "Arrêter", "de" to "Stoppen", "ru" to "Остановить", "ar" to "إيقاف المهمة"),
        "关闭此屏" to mapOf("zh-tw" to "關閉此屏", "en" to "Close Screen", "ja" to "この画面を閉じる", "ko" to "화면 닫기", "es" to "Cerrar Pantalla", "fr" to "Fermer l'Écran", "de" to "Schließen", "ru" to "Закрыть экран", "ar" to "إغلاق الشاشة"),
        "沉浸" to mapOf("zh-tw" to "沉浸", "en" to "Immersive", "ja" to "全画面", "ko" to "몰입", "es" to "Inmersivo", "fr" to "Immersif", "de" to "Vollbild", "ru" to "Полный", "ar" to "غامر"),
        "退出沉浸" to mapOf("zh-tw" to "退出沉浸", "en" to "Exit Immersive", "ja" to "全画面終了", "ko" to "몰입 종료", "es" to "Salir", "fr" to "Quitter", "de" to "Beenden", "ru" to "Выход", "ar" to "خروج"),
        "收起" to mapOf("zh-tw" to "收合", "en" to "Hide", "ja" to "閉じる", "ko" to "접기", "es" to "Ocultar", "fr" to "Réduire", "de" to "Einklappen", "ru" to "Свернуть", "ar" to "طي"),
        "指令" to mapOf("zh-tw" to "指令", "en" to "Command", "ja" to "指示", "ko" to "명령", "es" to "Orden", "fr" to "Commande", "de" to "Befehl", "ru" to "Команда", "ar" to "أمر"),
        "并行中" to mapOf("zh-tw" to "並行中", "en" to "Running", "ja" to "実行中", "ko" to "실행 중", "es" to "Activo", "fr" to "En cours", "de" to "Aktiv", "ru" to "В работе", "ar" to "قيد التشغيل"),
        "已完成" to mapOf("zh-tw" to "已完成", "en" to "Done", "ja" to "完了", "ko" to "완료", "es" to "Listo", "fr" to "Terminé", "de" to "Fertig", "ru" to "Готово", "ar" to "مكتمل"),
        "未完成" to mapOf("zh-tw" to "未完成", "en" to "Incomplete", "ja" to "未完了", "ko" to "미완료", "es" to "Incompleto", "fr" to "Incomplet", "de" to "Unvollständig", "ru" to "Не завершено", "ar" to "غير مكتمل"),
        "已停止" to mapOf("zh-tw" to "已停止", "en" to "Stopped", "ja" to "停止済", "ko" to "중지됨", "es" to "Detenido", "fr" to "Arrêté", "de" to "Gestoppt", "ru" to "Остановлено", "ar" to "متوقف"),
        "异常" to mapOf("zh-tw" to "異常", "en" to "Error", "ja" to "エラー", "ko" to "오류", "es" to "Error", "fr" to "Erreur", "de" to "Fehler", "ru" to "Ошибка", "ar" to "خطأ"),
        "待命" to mapOf("zh-tw" to "待命", "en" to "Standby", "ja" to "待機中", "ko" to "대기 중", "es" to "En espera", "fr" to "En veille", "de" to "Bereit", "ru" to "Ожидание", "ar" to "في الانتظار"),
        "🔒 安全保护" to mapOf("zh-tw" to "🔒 安全保護", "en" to "🔒 Protected", "ja" to "🔒 セキュリティ保護", "ko" to "🔒 보안 보호", "es" to "🔒 Protegido", "fr" to "🔒 Protégé", "de" to "🔒 Geschützt", "ru" to "🔒 Защищено", "ar" to "🔒 محمي"),
        "拒绝拦截" to mapOf("zh-tw" to "拒絕攔截", "en" to "Decline", "ja" to "拒否する", "ko" to "거부", "es" to "Rechazar", "fr" to "Refuser", "de" to "Ablehnen", "ru" to "Отклонить", "ar" to "رفض"),

        // ---------- Navigation Drawer, Agents & Auth Providers ----------
        "搜索历史对话或任务内容…" to mapOf("zh-tw" to "搜尋歷史對話或任務內容…", "en" to "Search chats or tasks...", "ja" to "会話やタスクを検索…", "ko" to "대화 또는 작업 검색…", "es" to "Buscar chats o tareas...", "fr" to "Rechercher des chats ou tâches...", "de" to "Chats oder Aufgaben suchen...", "ru" to "Поиск чатов и задач...", "ar" to "ابحث في المحادثات أو المهام..."),
        "搜索历史对话或任务内容..." to mapOf("zh-tw" to "搜尋歷史對話或任務內容...", "en" to "Search chats or tasks...", "ja" to "会話やタスクを検索...", "ko" to "대화 또는 작업 검색...", "es" to "Buscar chats o tareas...", "fr" to "Rechercher des chats ou tâches...", "de" to "Chats oder Aufgaben suchen...", "ru" to "Поиск чатов и задач...", "ar" to "ابحث في المحادثات أو المهام..."),
        "库" to mapOf("zh-tw" to "庫", "en" to "Library", "ja" to "ライブラリ", "ko" to "라이브러리", "es" to "Biblioteca", "fr" to "Bibliothèque", "de" to "Bibliothek", "ru" to "Библиотека", "ar" to "المكتبة"),
        "智能体" to mapOf("zh-tw" to "智慧體", "en" to "Agents", "ja" to "エージェント", "ko" to "에이전트", "es" to "Agentes", "fr" to "Agents", "de" to "Agenten", "ru" to "Агенты", "ar" to "الوكلاء"),
        "更多" to mapOf("zh-tw" to "更多", "en" to "More", "ja" to "もっと見る", "ko" to "더 보기", "es" to "Más", "fr" to "Plus", "de" to "Mehr", "ru" to "Ещё", "ar" to "المزيد"),
        "收起更多" to mapOf("zh-tw" to "收合更多", "en" to "Less", "ja" to "折りたたむ", "ko" to "접기", "es" to "Menos", "fr" to "Moins", "de" to "Weniger", "ru" to "Свернуть", "ar" to "أقل"),
        "记忆与知识" to mapOf("zh-tw" to "記憶與知識", "en" to "Memory & Knowledge", "ja" to "記憶とナレッジ", "ko" to "메모리 및 지식", "es" to "Memoria y Conocimiento", "fr" to "Mémoire et Connaissances", "de" to "Gedächtnis & Wissen", "ru" to "Память и знания", "ar" to "الذاكرة والمعرفة"),
        "打开记忆与知识图谱" to mapOf("zh-tw" to "開啟記憶與知識圖譜", "en" to "Open Memory & Knowledge Graph", "ja" to "記憶とナレッジグラフを開く", "ko" to "메모리 및 지식 그래프 열기", "es" to "Abrir Memoria y Grafo de Conocimiento", "fr" to "Ouvrir la Mémoire et le Graphe", "de" to "Gedächtnis & Wissensgraph öffnen", "ru" to "Открыть память и граф знаний", "ar" to "فتح الذاكرة ومخطط المعرفة"),
        "工作助理" to mapOf("zh-tw" to "工作助理", "en" to "Work Assistant", "ja" to "仕事アシスタント", "ko" to "업무 어시스턴트", "es" to "Asistente de Trabajo", "fr" to "Assistant Travail", "de" to "Arbeitsassistent", "ru" to "Рабочий ассистент", "ar" to "مساعد العمل"),
        "出行助手" to mapOf("zh-tw" to "出行助手", "en" to "Travel Assistant", "ja" to "旅行アシスタント", "ko" to "여행 어시스턴트", "es" to "Asistente de Viajes", "fr" to "Assistant Voyage", "de" to "Reiseassistent", "ru" to "Помощник по поездкам", "ar" to "مساعد السفر"),
        "健康管家" to mapOf("zh-tw" to "健康管家", "en" to "Health Coach", "ja" to "健康コーチ", "ko" to "건강 코치", "es" to "Asistente de Salud", "fr" to "Coach Santé", "de" to "Gesundheitscoach", "ru" to "Помощник по здоровью", "ar" to "مساعد الصحة"),
        "投资助手" to mapOf("zh-tw" to "投資助手", "en" to "Finance Assistant", "ja" to "投資アシスタント", "ko" to "투자 어시스턴트", "es" to "Asistente Financiero", "fr" to "Assistant Finance", "de" to "Finanzassistent", "ru" to "Финансовый ассистент", "ar" to "مساعد الاستثمار"),
        "学习助手" to mapOf("zh-tw" to "學習助手", "en" to "Study Assistant", "ja" to "学習アシスタント", "ko" to "학습 어시스턴트", "es" to "Asistente de Estudio", "fr" to "Assistant d'Étude", "de" to "Lernassistent", "ru" to "Помощник в учёбе", "ar" to "مساعد الدراسة"),
        "全部对话" to mapOf("zh-tw" to "全部對話", "en" to "All Chats", "ja" to "すべてのチャット", "ko" to "모든 대화", "es" to "Todos los chats", "fr" to "Toutes les discussions", "de" to "Alle Chats", "ru" to "Все чаты", "ar" to "جميع المحادثات"),
        "仅任务" to mapOf("zh-tw" to "僅任務", "en" to "Tasks Only", "ja" to "タスクのみ", "ko" to "작업만", "es" to "Solo tareas", "fr" to "Tâches uniquement", "de" to "Nur Aufgaben", "ru" to "Только задачи", "ar" to "المهام فقط"),
        "仅对话" to mapOf("zh-tw" to "僅對話", "en" to "Chats Only", "ja" to "チャットのみ", "ko" to "대화만", "es" to "Solo chats", "fr" to "Chats uniquement", "de" to "Nur Chats", "ru" to "Только чаты", "ar" to "المحادثات فقط"),
        "新对话" to mapOf("zh-tw" to "新對話", "en" to "New Chat", "ja" to "新しいチャット", "ko" to "새 대화", "es" to "Nuevo Chat", "fr" to "Nouveau Chat", "de" to "Neuer Chat", "ru" to "Новый чат", "ar" to "محادثة جديدة"),
        "已登录" to mapOf("zh-tw" to "已登入", "en" to "Signed In", "ja" to "ログイン済", "ko" to "로그인됨", "es" to "Conectado", "fr" to "Connecté", "de" to "Angemeldet", "ru" to "Вошёл", "ar" to "مسجّل الدخول"),
        "账号同步" to mapOf("zh-tw" to "帳號同步", "en" to "Sync", "ja" to "同期", "ko" to "동기화", "es" to "Sincronizar", "fr" to "Synchro", "de" to "Sync", "ru" to "Синхр.", "ar" to "مزامنة"),
        "登录 / 注册账号" to mapOf("zh-tw" to "登入 / 註冊帳號", "en" to "Sign In / Register", "ja" to "ログイン / 新規登録", "ko" to "로그인 / 가입", "es" to "Iniciar sesión / Registrarse", "fr" to "Connexion / Inscription", "de" to "Anmelden / Registrieren", "ru" to "Вход / Регистрация", "ar" to "تسجيل الدخول / إنشاء حساب"),
        "登录后可同步配置，支持自由接入自有模型" to mapOf("zh-tw" to "登入後可同步設定，支援自由接入自有模型", "en" to "Sign in to sync settings & connect your own models", "ja" to "ログインして設定を同期・独自モデルを連携", "ko" to "로그인하여 설정 동기화 및 자체 모델 연결", "es" to "Inicia sesión para sincronizar y conectar tus modelos", "fr" to "Connectez-vous pour synchroniser et ajouter vos modèles", "de" to "Anmelden zum Synchronisieren und Verbinden eigener Modelle", "ru" to "Войдите для синхронизации и подключения своих моделей", "ar" to "سجّل الدخول لمزامنة الإعدادات وربط نماذجك الخاصة"),
        "手机账号" to mapOf("zh-tw" to "手機帳號", "en" to "Phone", "ja" to "電話番号", "ko" to "휴대폰", "es" to "Teléfono", "fr" to "Téléphone", "de" to "Telefon", "ru" to "Телефон", "ar" to "الهاتف"),
        "微信" to mapOf("zh-tw" to "微信", "en" to "WeChat", "ja" to "WeChat", "ko" to "WeChat", "es" to "WeChat", "fr" to "WeChat", "de" to "WeChat", "ru" to "WeChat", "ar" to "WeChat"),
        "飞书" to mapOf("zh-tw" to "飛書", "en" to "Feishu / Lark", "ja" to "Feishu / Lark", "ko" to "Feishu / Lark", "es" to "Feishu / Lark", "fr" to "Feishu / Lark", "de" to "Feishu / Lark", "ru" to "Feishu / Lark", "ar" to "Feishu / Lark"),
        "后台虚拟屏" to mapOf("zh-tw" to "後台虛擬屏", "en" to "Virtual Display", "ja" to "仮想ディスプレイ", "ko" to "가상 화면", "es" to "Pantalla Virtual", "fr" to "Écran Virtuel", "de" to "Virtuelles Display", "ru" to "Виртуальный экран", "ar" to "الشاشة الافتراضية"),
        "超感实时语音" to mapOf("zh-tw" to "超感即時語音", "en" to "Live Voice", "ja" to "リアルタイム音声", "ko" to "실시간 음성", "es" to "Voz en Vivo", "fr" to "Voix en Direct", "de" to "Live-Stimme", "ru" to "Живой голос", "ar" to "الصوت المباشر"),
        "多语同传" to mapOf("zh-tw" to "多語同傳", "en" to "Interpreter", "ja" to "同時通訳", "ko" to "동시통역", "es" to "Intérprete", "fr" to "Interprète", "de" to "Dolmetscher", "ru" to "Переводчик", "ar" to "ترجمة فورية"),
        "开车·免看" to mapOf("zh-tw" to "開車·免看", "en" to "Hands-free", "ja" to "運転モード", "ko" to "운전 모드", "es" to "Manos libres", "fr" to "Mains libres", "de" to "Freihändig", "ru" to "Без рук", "ar" to "بدون استخدام اليدين"),
        "AI 智能电话" to mapOf("zh-tw" to "AI 智慧電話", "en" to "AI Phone Call", "ja" to "AI電話", "ko" to "AI 전화", "es" to "Llamada IA", "fr" to "Appel IA", "de" to "KI-Anruf", "ru" to "AI-звонок", "ar" to "مكالمة ذكية"),
        "语音" to mapOf("zh-tw" to "語音", "en" to "Voice", "ja" to "音声", "ko" to "음성", "es" to "Voz", "fr" to "Voix", "de" to "Stimme", "ru" to "Голос", "ar" to "صوت"),
        "任务中心" to mapOf("zh-tw" to "任務中心", "en" to "Task Center", "ja" to "タスクセンター", "ko" to "작업 센터", "es" to "Centro de Tareas", "fr" to "Centre des Tâches", "de" to "Aufgabencenter", "ru" to "Центр задач", "ar" to "مركز المهام"),
        "Hi-Res 影音中心" to mapOf("zh-tw" to "Hi-Res 影音中心", "en" to "Hi-Res Media Center", "ja" to "Hi-Resメディアセンター", "ko" to "Hi-Res 미디어 센터", "es" to "Centro Multimedia Hi-Res", "fr" to "Centre Média Hi-Res", "de" to "Hi-Res Mediencenter", "ru" to "Hi-Res медиацентр", "ar" to "مركز الوسائط Hi-Res"),
        "Sol 离线地图导航" to mapOf("zh-tw" to "Sol 離線地圖導航", "en" to "Sol Offline Maps", "ja" to "Sol オフライン地図", "ko" to "Sol 오프라인 지도", "es" to "Mapas sin conexión Sol", "fr" to "Cartes Hors Ligne Sol", "de" to "Sol Offline-Karten", "ru" to "Офлайн-карты Sol", "ar" to "خرائط Sol بلا إنترنت"),
        "离线引擎" to mapOf("zh-tw" to "離線引擎", "en" to "Offline", "ja" to "オフライン", "ko" to "오프라인", "es" to "Sin conexión", "fr" to "Hors ligne", "de" to "Offline", "ru" to "Офлайн", "ar" to "دون اتصال"),
        "Sol 文档与表格工坊" to mapOf("zh-tw" to "Sol 文件與表格工坊", "en" to "Sol Office Suite", "ja" to "Sol オフィススイート", "ko" to "Sol 오피스 스위트", "es" to "Suite Ofimática Sol", "fr" to "Suite Bureautique Sol", "de" to "Sol Office-Suite", "ru" to "Офисный пакет Sol", "ar" to "حزمة Sol المكتبية"),
        "48函数" to mapOf("zh-tw" to "48函數", "en" to "48 Fn", "ja" to "48関数", "ko" to "48함수", "es" to "48 Fn", "fr" to "48 Fn", "de" to "48 Fkt.", "ru" to "48 ф-й", "ar" to "48 دالة"),
        "无线/双C" to mapOf("zh-tw" to "無線/雙C", "en" to "Wireless", "ja" to "無線/USB-C", "ko" to "무선/USB-C", "es" to "Inalámbrico", "fr" to "Sans fil", "de" to "Kabellos", "ru" to "Беспров.", "ar" to "لاسلكي"),
        "蓝牙耳机中心" to mapOf("zh-tw" to "藍牙耳機中心", "en" to "Bluetooth Headset Hub", "ja" to "Bluetoothイヤホンハブ", "ko" to "블루투스 이어폰 허브", "es" to "Centro de Auriculares BT", "fr" to "Hub Écouteurs Bluetooth", "de" to "Bluetooth-Headset-Hub", "ru" to "Центр BT-наушников", "ar" to "مركز سماعات البلوتوث"),
        "电池健康诊断" to mapOf("zh-tw" to "電池健康診斷", "en" to "Battery Health Diagnostics", "ja" to "バッテリー健康診断", "ko" to "배터리 건강 진단", "es" to "Diagnóstico de Batería", "fr" to "Diagnostic Batterie", "de" to "Akkudiagnose", "ru" to "Диагностика батареи", "ar" to "تشخيص صحة البطارية"),
        "卡尔曼" to mapOf("zh-tw" to "卡爾曼", "en" to "Kalman", "ja" to "カルマン", "ko" to "칼만", "es" to "Kalman", "fr" to "Kalman", "de" to "Kalman", "ru" to "Калман", "ar" to "كالمان"),
        "拨号盘与系统工具" to mapOf("zh-tw" to "撥號盤與系統工具", "en" to "Dialer & System Tools", "ja" to "ダイヤラー・システムツール", "ko" to "다이얼러 및 시스템 도구", "es" to "Marcador y Herramientas", "fr" to "Numéroteur et Outils", "de" to "Telefon & Systemtools", "ru" to "Набор номера и утилиты", "ar" to "لوحة الاتصال وأدوات النظام"),
        "8合1" to mapOf("zh-tw" to "8合1", "en" to "8-in-1", "ja" to "8-in-1", "ko" to "8-in-1", "es" to "8 en 1", "fr" to "8-en-1", "de" to "8-in-1", "ru" to "8-в-1", "ar" to "8 في 1"),
        "12套原创" to mapOf("zh-tw" to "12套原創", "en" to "12 Themes", "ja" to "12テーマ", "ko" to "12테마", "es" to "12 Temas", "fr" to "12 Thèmes", "de" to "12 Designs", "ru" to "12 тем", "ar" to "12 سمة"),
        "打开对话" to mapOf("zh-tw" to "開啟對話", "en" to "Open Chat", "ja" to "チャットを開く", "ko" to "대화 열기", "es" to "Abrir chat", "fr" to "Ouvrir la discussion", "de" to "Chat öffnen", "ru" to "Открыть чат", "ar" to "فتح المحادثة"),
        "暂无历史对话" to mapOf("zh-tw" to "暫無歷史對話", "en" to "No conversations yet", "ja" to "会話履歴はまだありません", "ko" to "대화 기록이 없습니다", "es" to "Aún no hay conversaciones", "fr" to "Aucune discussion pour le moment", "de" to "Noch keine Unterhaltungen", "ru" to "История чатов пуста", "ar" to "لا توجد محادثات بعد"),
        "暂无历史任务记录" to mapOf("zh-tw" to "暫無歷史任務記錄", "en" to "No task history yet", "ja" to "タスク履歴はまだありません", "ko" to "작업 기록이 없습니다", "es" to "Aún no hay historial de tareas", "fr" to "Aucun historique de tâches", "de" to "Noch kein Aufgabenverlauf", "ru" to "История задач пуста", "ar" to "لا يوجد سجل مهام بعد"),
        "暂无纯对话记录" to mapOf("zh-tw" to "暫無純對話記錄", "en" to "No chat history yet", "ja" to "チャット履歴はありません", "ko" to "일반 대화 기록이 없습니다", "es" to "Sin historial de chats", "fr" to "Aucun historique de chat", "de" to "Kein Chatverlauf", "ru" to "Нет обычных чатов", "ar" to "لا يوجد سجل محادثات"),
        "清空筛选条件" to mapOf("zh-tw" to "清空篩選條件", "en" to "Clear filters", "ja" to "フィルターをクリア", "ko" to "필터 초기화", "es" to "Borrar filtros", "fr" to "Effacer les filtres", "de" to "Filter zurücksetzen", "ru" to "Сбросить фильтры", "ar" to "مسح الفلاتر"),

        // ---------- Multi-Virtual-Screen Wall Empty State, Presets & Orchestrator ----------
        "同时运行最多 4 个独立虚拟屏" to mapOf("zh-tw" to "同時運行最多 4 個獨立虛擬屏", "en" to "Run up to 4 Independent Virtual Screens", "ja" to "最大4つの独立仮想画面を同時実行", "ko" to "최대 4개의 독립 가상 화면 동시 실행", "es" to "Ejecuta hasta 4 pantallas virtuales independientes", "fr" to "Exécutez jusqu'à 4 écrans virtuels indépendants", "de" to "Bis zu 4 unabhängige virtuelle Bildschirme", "ru" to "До 4 независимых виртуальных экранов одновременно", "ar" to "شغّل حتى 4 شاشات افتراضية مستقلة معاً"),
        "并行比价、多 App 同开、实时同屏预览与 1 键单屏接管，互不干扰主屏。" to mapOf("zh-tw" to "並行比價、多 App 同開、即時同屏預覽與 1 鍵單屏接管，互不干擾主屏。", "en" to "Compare prices, multitask across apps, live preview & 1-tap takeover without interrupting your main screen.", "ja" to "価格比較や複数アプリの同時起動、リアルタイムプレビュー、ワンタップ手動操作をメイン画面を邪魔せず実行。", "ko" to "가격 비교, 멀티 앱 실행, 실시간 미리보기 및 원탭 직접 제어를 메인 화면 방해 없이 실행하세요.", "es" to "Compara precios, usa varias apps a la vez, vista previa en vivo y control con 1 toque sin interrumpir tu pantalla principal.", "fr" to "Comparez les prix, utilisez plusieurs apps en parallèle avec aperçu en direct et prise en main en 1 clic sans gêner l'écran principal.", "de" to "Preise vergleichen, Multitasking, Live-Vorschau & 1-Tipp-Übernahme ohne den Hauptbildschirm zu stören.", "ru" to "Сравнение цен, несколько приложений сразу, живой предпросмотр и перехват в 1 касание без помех основному экрану.", "ar" to "قارن الأسعار وشغّل عدة تطبيقات معاً مع معاينة مباشرة وتولي التحكم بنقرة دون مقاطعة شاشتك الرئيسية."),
        "⚡ 一键双屏并行" to mapOf("zh-tw" to "⚡ 一鍵雙屏並行", "en" to "⚡ Dual-Screen Launch", "ja" to "⚡ 2画面並列起動", "ko" to "⚡ 듀얼 화면 실행", "es" to "⚡ Lanzar 2 Pantallas", "fr" to "⚡ Lancer 2 Écrans", "de" to "⚡ Dual-Screen-Start", "ru" to "⚡ Запуск 2 экранов", "ar" to "⚡ تشغيل شاشتين"),
        "+ 新建空白屏" to mapOf("zh-tw" to "+ 新建空白屏", "en" to "+ Blank Screen", "ja" to "+ 空白画面", "ko" to "+ 빈 화면 추가", "es" to "+ Pantalla Vacía", "fr" to "+ Écran Vide", "de" to "+ Leerer Bildschirm", "ru" to "+ Пустой экран", "ar" to "+ شاشة فارغة"),
        "四屏比价" to mapOf("zh-tw" to "四屏比價", "en" to "4-Screen Compare", "ja" to "4画面比較", "ko" to "4화면 비교", "es" to "Comparar en 4", "fr" to "Comparer ×4", "de" to "4× Vergleich", "ru" to "Сравнение ×4", "ar" to "مقارنة 4 شاشات"),
        "游戏+日常多开" to mapOf("zh-tw" to "遊戲+日常多開", "en" to "Game + Daily", "ja" to "ゲーム＋日常", "ko" to "게임+일상", "es" to "Juego + Diario", "fr" to "Jeu + Quotidien", "de" to "Spiel + Alltag", "ru" to "Игра + Дела", "ar" to "ألعاب + يومي"),
        "出行全套" to mapOf("zh-tw" to "出行全套", "en" to "Travel Pack", "ja" to "旅行セット", "ko" to "여행 세트", "es" to "Pack Viaje", "fr" to "Pack Voyage", "de" to "Reise-Paket", "ru" to "Поездка", "ar" to "حزمة السفر"),
        "4屏空白台" to mapOf("zh-tw" to "4屏空白台", "en" to "4-Screen", "ja" to "4画面空白", "ko" to "4화면 빈 보드", "es" to "4 Pantallas", "fr" to "4 Écrans", "de" to "4 Bildschirme", "ru" to "4 экрана", "ar" to "4 شاشات"),
        "并行" to mapOf("zh-tw" to "並行", "en" to "Parallel", "ja" to "並列", "ko" to "병렬", "es" to "Paralelo", "fr" to "Parallèle", "de" to "Parallel", "ru" to "Параллельно", "ar" to "متوازي"),
        "同播" to mapOf("zh-tw" to "同播", "en" to "Broadcast", "ja" to "同時配信", "ko" to "동시 전송", "es" to "Difusión", "fr" to "Diffusion", "de" to "Broadcast", "ru" to "Всем сразу", "ar" to "بث جماعي"),
        "接力" to mapOf("zh-tw" to "接力", "en" to "Relay", "ja" to "リレー", "ko" to "릴레이", "es" to "Relevo", "fr" to "Relais", "de" to "Staffel", "ru" to "Эстафета", "ar" to "تتابع"),
        "赛马" to mapOf("zh-tw" to "賽馬", "en" to "Race", "ja" to "レース", "ko" to "경쟁 비교", "es" to "Carrera", "fr" to "Course", "de" to "Rennen", "ru" to "Гонка", "ar" to "سباق"),
        "并发" to mapOf("zh-tw" to "並發", "en" to "Run", "ja" to "実行", "ko" to "실행", "es" to "Ejecutar", "fr" to "Lancer", "de" to "Starten", "ru" to "Запуск", "ar" to "تشغيل"),
        "派发" to mapOf("zh-tw" to "派發", "en" to "Send", "ja" to "送信", "ko" to "전송", "es" to "Enviar", "fr" to "Envoyer", "de" to "Senden", "ru" to "Отправить", "ar" to "إرسال"),
        "输入" to mapOf("zh-tw" to "輸入", "en" to "Type", "ja" to "入力", "ko" to "입력", "es" to "Escribir", "fr" to "Saisir", "de" to "Tippen", "ru" to "Ввод", "ar" to "كتابة"),
        "执行" to mapOf("zh-tw" to "執行", "en" to "Run", "ja" to "実行", "ko" to "실행", "es" to "Ejecutar", "fr" to "Exécuter", "de" to "Ausführen", "ru" to "Выполнить", "ar" to "تنفيذ"),
        "连接" to mapOf("zh-tw" to "連接", "en" to "Connect", "ja" to "接続", "ko" to "연결", "es" to "Conectar", "fr" to "Connecter", "de" to "Verbinden", "ru" to "Подключить", "ar" to "اتصال"),
        "操控" to mapOf("zh-tw" to "操控", "en" to "Control", "ja" to "操作", "ko" to "제어", "es" to "Controlar", "fr" to "Contrôler", "de" to "Steuern", "ru" to "Управление", "ar" to "تحكم"),
        "说一句话自动拆屏并行（如：同时在淘宝和京东搜耳机）…" to mapOf("zh-tw" to "說一句話自動拆屏並行（如：同時在淘寶和京東搜耳機）…", "en" to "Describe a multi-app task to auto-split across screens...", "ja" to "複数アプリ並列タスクを入力すると自動で画面分割実行…", "ko" to "여러 앱 작업을 입력하면 자동으로 화면을 나눠 병렬 실행…", "es" to "Describe una tarea multi-app para dividirla entre pantallas...", "fr" to "Décrivez une tâche multi-apps à répartir sur les écrans...", "de" to "Mehrere App-Aufgaben beschreiben zum automatischen Aufteilen...", "ru" to "Опишите задачу для автоматического распределения по экранам...", "ar" to "صف مهمة متعددة التطبيقات لتوزيعها تلقائياً على الشاشات..."),

        // ---------- Settings Subtitles, Badges, Voice Chips & Local/Cloud Providers ----------
        "开放生态" to mapOf("zh-tw" to "開放生態", "en" to "Open Ecosystem", "ja" to "オープン生態系", "ko" to "오픈 생태계", "es" to "Ecosistema Abierto", "fr" to "Écosystème Ouvert", "de" to "Offenes Ökosystem", "ru" to "Открытая экосистема", "ar" to "منظومة مفتوحة"),
        "浏览并一键安装社区开源插件、MCP 工具与工作流，支持开发者直接提交 sol-plugin.json 上线" to mapOf("zh-tw" to "瀏覽並一鍵安裝社群開源外掛、MCP 工具與工作流，支援開發者直接提交 sol-plugin.json 上線", "en" to "Browse and 1-tap install community plugins, MCP tools & workflows; submit sol-plugin.json directly", "ja" to "コミュニティプラグイン・MCPツール・ワークフローを1タップ導入。sol-plugin.jsonの直接提出に対応", "ko" to "커뮤니티 플러그인, MCP 도구 및 워크플로를 원탭 설치하고 sol-plugin.json을 직접 제출", "es" to "Explora e instala plugins comunitarios, herramientas MCP y flujos en 1 toque; envía sol-plugin.json", "fr" to "Parcourez et installez en 1 clic les plugins, outils MCP et flux ; soumettez sol-plugin.json", "de" to "Community-Plugins, MCP-Tools & Workflows mit 1 Tipp installieren; sol-plugin.json einreichen", "ru" to "Установка плагинов, MCP-инструментов и сценариев в 1 клик; публикация через sol-plugin.json", "ar" to "تصفح وثبّت إضافات المجتمع وأدوات MCP بنقرة واحدة؛ وقدّم sol-plugin.json مباشرة"),
        "全球用户动态、插件安利、回复点赞关注 + 两台手机近场蓝牙/二维码碰一碰交友" to mapOf("zh-tw" to "全球用戶動態、外掛推薦、回覆按讚關注 + 兩台手機近場藍牙/QR Code 碰一碰交友", "en" to "Global community feed, plugin sharing, replies/likes & Bluetooth/QR Bump-to-Friend", "ja" to "グローバルフィード、プラグイン共有、返信・いいね、Bluetooth/QRタッチ友達追加", "ko" to "글로벌 피드, 플러그인 공유, 댓글/좋아요 및 블루투스/QR 터치 친구 추가", "es" to "Feed global, plugins compartidos, respuestas/me gusta y amigos por Bluetooth/QR", "fr" to "Fil communautaire mondial, partage de plugins, réponses/j'aime et rencontre Bluetooth/QR", "de" to "Globaler Community-Feed, Plugin-Sharing, Antworten/Likes & Bluetooth/QR Bump-to-Friend", "ru" to "Мировая лента, обмен плагинами, ответы/лайки и знакомство по Bluetooth/QR", "ar" to "موجز المجتمع العالمي ومشاركة الإضافات والردود والإعجابات والتعارف عبر البلوتوث وQR"),
        "录入工作规范、常用模板与经验，自动提炼为轻量技能按需激活" to mapOf("zh-tw" to "錄入工作規範、常用範本與經驗，自動提煉為輕量技能按需啟用", "en" to "Save guidelines, templates & workflows distilled into on-demand skills", "ja" to "業務ルール・テンプレート・ノウハウを保存し、必要時に起動するスキルへ自動抽出", "ko" to "업무 규칙, 템플릿 및 노하우를 저장해 필요 시 자동 활성화되는 스킬로 정리", "es" to "Guarda guías, plantillas y flujos destilados en habilidades bajo demanda", "fr" to "Enregistrez règles, modèles et workflows distillés en compétences à la demande", "de" to "Richtlinien, Vorlagen & Workflows als bedarfsgesteuerte Skills speichern", "ru" to "Сохраняйте правила, шаблоны и опыт в виде лёгких навыков по запросу", "ar" to "احفظ الإرشادات والقوالب والخبرات لتحويلها إلى مهارات تُفعّل عند الحاجة"),
        "自然女声" to mapOf("zh-tw" to "自然女聲", "en" to "Natural", "ja" to "ナチュラル", "ko" to "자연 여성", "es" to "Natural", "fr" to "Naturelle", "de" to "Natürlich", "ru" to "Естественный", "ar" to "طبيعي"),
        "温柔女声" to mapOf("zh-tw" to "溫柔女聲", "en" to "Warm", "ja" to "やさしい", "ko" to "부드러운", "es" to "Cálida", "fr" to "Douce", "de" to "Warm", "ru" to "Мягкий", "ar" to "دافئ"),
        "沉稳男声" to mapOf("zh-tw" to "沉穩男聲", "en" to "Deep", "ja" to "落ち着いた男性", "ko" to "차분한 남성", "es" to "Grave", "fr" to "Grave", "de" to "Tief", "ru" to "Глубокий", "ar" to "عميق"),
        "英文 Sol" to mapOf("zh-tw" to "英文 Sol", "en" to "English Sol", "ja" to "英語 Sol", "ko" to "영어 Sol", "es" to "Sol Inglés", "fr" to "Sol Anglais", "de" to "Englisch Sol", "ru" to "Английский Sol", "ar" to "Sol إنجليزي"),
        "LM Studio 本地模型 API" to mapOf("zh-tw" to "LM Studio 本機模型 API", "en" to "LM Studio Local Model API", "ja" to "LM Studio ローカルモデル API", "ko" to "LM Studio 로컬 모델 API", "es" to "LM Studio API de Modelo Local", "fr" to "LM Studio API Modèle Local", "de" to "LM Studio Lokale Modell-API", "ru" to "LM Studio Локальная API-модель", "ar" to "واجهة LM Studio للنموذج المحلي"),
        "Ollama 本地模型 API" to mapOf("zh-tw" to "Ollama 本機模型 API", "en" to "Ollama Local Model API", "ja" to "Ollama ローカルモデル API", "ko" to "Ollama 로컬 모델 API", "es" to "Ollama API de Modelo Local", "fr" to "Ollama API Modèle Local", "de" to "Ollama Lokale Modell-API", "ru" to "Ollama Локальная API-модель", "ar" to "واجهة Ollama للنموذج المحلي"),
        "llama.cpp / vLLM 本地服务" to mapOf("zh-tw" to "llama.cpp / vLLM 本機服務", "en" to "llama.cpp / vLLM Local Server", "ja" to "llama.cpp / vLLM ローカルサーバー", "ko" to "llama.cpp / vLLM 로컬 서버", "es" to "Servidor Local llama.cpp / vLLM", "fr" to "Serveur Local llama.cpp / vLLM", "de" to "llama.cpp / vLLM Lokaler Server", "ru" to "Локальный сервер llama.cpp / vLLM", "ar" to "خادم llama.cpp / vLLM المحلي"),
        "New API 中转系统" to mapOf("zh-tw" to "New API 中轉系統", "en" to "New API Gateway", "ja" to "New API ゲートウェイ", "ko" to "New API 게이트웨이", "es" to "Pasarela New API", "fr" to "Passerelle New API", "de" to "New API Gateway", "ru" to "Шлюз New API", "ar" to "بوابة New API"),
        "Sub2API 中转系统" to mapOf("zh-tw" to "Sub2API 中轉系統", "en" to "Sub2API Gateway", "ja" to "Sub2API ゲートウェイ", "ko" to "Sub2API 게이트웨이", "es" to "Pasarela Sub2API", "fr" to "Passerelle Sub2API", "de" to "Sub2API Gateway", "ru" to "Шлюз Sub2API", "ar" to "بوابة Sub2API"),
        "DeepSeek 官方" to mapOf("zh-tw" to "DeepSeek 官方", "en" to "DeepSeek Official", "ja" to "DeepSeek 公式", "ko" to "DeepSeek 공식", "es" to "DeepSeek Oficial", "fr" to "DeepSeek Officiel", "de" to "DeepSeek Offiziell", "ru" to "DeepSeek Официальный", "ar" to "DeepSeek الرسمي"),
        "通义千问 / 万相" to mapOf("zh-tw" to "通義千問 / 萬相", "en" to "Qwen / Wanx", "ja" to "Qwen / Wanx", "ko" to "Qwen / Wanx", "es" to "Qwen / Wanx", "fr" to "Qwen / Wanx", "de" to "Qwen / Wanx", "ru" to "Qwen / Wanx", "ar" to "Qwen / Wanx"),
        "火山 Coding Plan (编程套餐)" to mapOf("zh-tw" to "火山 Coding Plan (程式設計套餐)", "en" to "Volcengine Coding Plan", "ja" to "Volcengine Coding Plan", "ko" to "Volcengine Coding Plan", "es" to "Volcengine Coding Plan", "fr" to "Volcengine Coding Plan", "de" to "Volcengine Coding Plan", "ru" to "Volcengine Coding Plan", "ar" to "Volcengine Coding Plan"),
        "火山 Agent Plan (智能体套餐)" to mapOf("zh-tw" to "火山 Agent Plan (智慧體套餐)", "en" to "Volcengine Agent Plan", "ja" to "Volcengine Agent Plan", "ko" to "Volcengine Agent Plan", "es" to "Volcengine Agent Plan", "fr" to "Volcengine Agent Plan", "de" to "Volcengine Agent Plan", "ru" to "Volcengine Agent Plan", "ar" to "Volcengine Agent Plan"),
        "豆包 / 即梦 (火山方舟)" to mapOf("zh-tw" to "豆包 / 即夢 (火山方舟)", "en" to "Doubao / Jimeng (Ark)", "ja" to "Doubao / Jimeng (Ark)", "ko" to "Doubao / Jimeng (Ark)", "es" to "Doubao / Jimeng (Ark)", "fr" to "Doubao / Jimeng (Ark)", "de" to "Doubao / Jimeng (Ark)", "ru" to "Doubao / Jimeng (Ark)", "ar" to "Doubao / Jimeng (Ark)"),
        "硅基流动 SiliconFlow (生图/生视频)" to mapOf("zh-tw" to "矽基流動 SiliconFlow (生圖/生影片)", "en" to "SiliconFlow (Image / Video)", "ja" to "SiliconFlow (画像/動画)", "ko" to "SiliconFlow (이미지/비디오)", "es" to "SiliconFlow (Imagen / Video)", "fr" to "SiliconFlow (Image / Vidéo)", "de" to "SiliconFlow (Bild / Video)", "ru" to "SiliconFlow (Фото / Видео)", "ar" to "SiliconFlow (صور / فيديو)"),
        "智谱 BigModel (CogView / CogVideoX)" to mapOf("zh-tw" to "智譜 BigModel (CogView / CogVideoX)", "en" to "Zhipu BigModel (CogView / CogVideoX)", "ja" to "Zhipu BigModel (CogView / CogVideoX)", "ko" to "Zhipu BigModel (CogView / CogVideoX)", "es" to "Zhipu BigModel (CogView / CogVideoX)", "fr" to "Zhipu BigModel (CogView / CogVideoX)", "de" to "Zhipu BigModel (CogView / CogVideoX)", "ru" to "Zhipu BigModel (CogView / CogVideoX)", "ar" to "Zhipu BigModel (CogView / CogVideoX)"),
        "灵狐 · 朔" to mapOf("zh-tw" to "靈狐 · 朔", "en" to "Spirit Fox · Shuo", "ja" to "霊狐・朔", "ko" to "영호 · 삭", "es" to "Zorro Espíritu · Shuo", "fr" to "Renard Esprit · Shuo", "de" to "Geisterfuchs · Shuo", "ru" to "Дух-лис · Шо", "ar" to "الثعلب الروحي · شو"),
        "云豚 · 悠" to mapOf("zh-tw" to "雲豚 · 悠", "en" to "Cloud Dolphin · You", "ja" to "雲イルカ・悠", "ko" to "구름돌고래 · 유", "es" to "Delfín Nube · You", "fr" to "Dauphin Nuage · You", "de" to "Wolkendelfin · You", "ru" to "Облачный дельфин · Ю", "ar" to "دولفين السحاب · يو"),
        "玄猫 · 墨" to mapOf("zh-tw" to "玄貓 · 墨", "en" to "Obsidian Cat · Mo", "ja" to "黒猫・墨", "ko" to "흑묘 · 묵", "es" to "Gato Obsidiana · Mo", "fr" to "Chat Obsidienne · Mo", "de" to "Obsidiankatze · Mo", "ru" to "Обсидиановый кот · Мо", "ar" to "القط الأسود · مو"),
        "浮光水母 · 汐" to mapOf("zh-tw" to "浮光水母 · 汐", "en" to "Luminous Jelly · Xi", "ja" to "光クラゲ・汐", "ko" to "빛해파리 · 석", "es" to "Medusa Luminosa · Xi", "fr" to "Méduse Lumineuse · Xi", "de" to "Leuchtqualle · Xi", "ru" to "Светящаяся медуза · Си", "ar" to "قنديل الضوء · شي"),
        "待命陪伴" to mapOf("zh-tw" to "待命陪伴", "en" to "Standby", "ja" to "待機中", "ko" to "대기 중", "es" to "En espera", "fr" to "En veille", "de" to "Bereit", "ru" to "Наготове", "ar" to "على أهبة الاستعداد"),
        "心情愉悦" to mapOf("zh-tw" to "心情愉悅", "en" to "Happy", "ja" to "ご機嫌", "ko" to "기분 좋음", "es" to "Feliz", "fr" to "Joyeux", "de" to "Fröhlich", "ru" to "Радостный", "ar" to "سعيد"),
        "专注倾听" to mapOf("zh-tw" to "專注傾聽", "en" to "Listening", "ja" to "傾聴中", "ko" to "경청 중", "es" to "Escuchando", "fr" to "À l'écoute", "de" to "Hört zu", "ru" to "Слушает", "ar" to "يستمع"),
        "深度思考" to mapOf("zh-tw" to "深度思考", "en" to "Thinking", "ja" to "思考中", "ko" to "생각 중", "es" to "Pensando", "fr" to "Réflexion", "de" to "Denkt nach", "ru" to "Думает", "ar" to "يفكّر"),
        "自主执行" to mapOf("zh-tw" to "自主執行", "en" to "Working", "ja" to "実行中", "ko" to "작업 중", "es" to "Trabajando", "fr" to "En action", "de" to "Arbeitet", "ru" to "Работает", "ar" to "يعمل"),
        "达成庆祝" to mapOf("zh-tw" to "達成慶祝", "en" to "Celebrating", "ja" to "お祝い", "ko" to "축하 중", "es" to "Celebrando", "fr" to "Célébration", "de" to "Feiert", "ru" to "Празднует", "ar" to "يحتفل"),
        "夜间静息" to mapOf("zh-tw" to "夜間靜息", "en" to "Resting", "ja" to "おやすみ中", "ko" to "휴식 중", "es" to "Descansando", "fr" to "Au repos", "de" to "Ruht", "ru" to "Отдыхает", "ar" to "يستريح"),
        "心流专注" to mapOf("zh-tw" to "心流專注", "en" to "Focusing", "ja" to "集中モード", "ko" to "집중 중", "es" to "Enfocado", "fr" to "Concentré", "de" to "Fokussiert", "ru" to "В потоке", "ar" to "مركّز"),
        "待你确认" to mapOf("zh-tw" to "待你確認", "en" to "Needs Approval", "ja" to "確認待ち", "ko" to "승인 대기", "es" to "Requiere aprobación", "fr" to "En attente", "de" to "Bestätigung nötig", "ru" to "Ждёт подтверждения", "ar" to "بانتظار الموافقة"),
        "等待确认" to mapOf("zh-tw" to "等待確認", "en" to "Waiting", "ja" to "承認待ち", "ko" to "확인 대기", "es" to "Esperando", "fr" to "En attente", "de" to "Wartet", "ru" to "Ожидает", "ar" to "في الانتظار"),
        "轻度异常" to mapOf("zh-tw" to "輕度異常", "en" to "Minor Issue", "ja" to "軽微なエラー", "ko" to "경미한 오류", "es" to "Incidencia leve", "fr" to "Anomalie mineure", "de" to "Kleiner Fehler", "ru" to "Небольшой сбой", "ar" to "خلل بسيط"),
        "端侧离线语音识别已就绪" to mapOf("zh-tw" to "端側離線語音辨識已就緒", "en" to "On-device ASR ready", "ja" to "オンデバイスASR準備完了", "ko" to "온디바이스 ASR 준비됨", "es" to "ASR local listo", "fr" to "ASR local prêt", "de" to "Lokales ASR bereit", "ru" to "Локальный ASR готов", "ar" to "التعرف الصوتي المحلي جاهز"),
        "端侧模型下载中" to mapOf("zh-tw" to "端側模型下載中", "en" to "Downloading on-device ASR", "ja" to "オンデバイスモデルをダウンロード中", "ko" to "온디바이스 모델 다운로드 중", "es" to "Descargando ASR local", "fr" to "Téléchargement ASR local", "de" to "Lokales ASR wird geladen", "ru" to "Загрузка локального ASR", "ar" to "جارٍ تنزيل النموذج المحلي"),
        "端侧模型校验中" to mapOf("zh-tw" to "端側模型校驗中", "en" to "Verifying on-device ASR", "ja" to "オンデバイスモデルを検証中", "ko" to "온디바이스 모델 검증 중", "es" to "Verificando ASR local", "fr" to "Vérification ASR local", "de" to "Lokales ASR wird geprüft", "ru" to "Проверка локального ASR", "ar" to "جارٍ التحقق من النموذج المحلي"),
        "端侧离线语音模型待下载" to mapOf("zh-tw" to "端側離線語音模型待下載", "en" to "On-device ASR available", "ja" to "オンデバイス音声モデル利用可能", "ko" to "온디바이스 음성 모델 다운로드 가능", "es" to "ASR local disponible", "fr" to "ASR local disponible", "de" to "Lokales ASR verfügbar", "ru" to "Доступен локальный ASR", "ar" to "النموذج الصوتي المحلي متاح للتنزيل"),
        "系统识别自动兜底" to mapOf("zh-tw" to "系統辨識自動兜底", "en" to "System ASR fallback", "ja" to "システム認識自動フォールバック", "ko" to "시스템 음성인식 자동 폴백", "es" to "Respaldo ASR del sistema", "fr" to "Secours ASR système", "de" to "System-ASR-Fallback", "ru" to "Системный ASR в резерве", "ar" to "احتياط التعرف الصوتي للنظام"),
        "云端 BYOK TTS" to mapOf("zh-tw" to "雲端 BYOK TTS", "en" to "Cloud BYOK TTS", "ja" to "クラウド BYOK TTS", "ko" to "클라우드 BYOK TTS", "es" to "TTS Cloud BYOK", "fr" to "TTS Cloud BYOK", "de" to "Cloud BYOK TTS", "ru" to "Облачный BYOK TTS", "ar" to "TTS سحابي BYOK"),
        "手机内置自然 TTS" to mapOf("zh-tw" to "手機內建自然 TTS", "en" to "Built-in Natural TTS", "ja" to "端末内蔵ナチュラルTTS", "ko" to "기기 내장 자연 TTS", "es" to "TTS Natural Integrado", "fr" to "TTS Naturel Intégré", "de" to "Integriertes Natural-TTS", "ru" to "Встроенный естественный TTS", "ar" to "TTS طبيعي مدمج"),
        "添加附件与工具" to mapOf("zh-tw" to "新增附件與工具", "en" to "Add attachments & tools", "ja" to "添付ファイルとツールを追加", "ko" to "첨부 파일 및 도구 추가", "es" to "Añadir adjuntos y herramientas", "fr" to "Ajouter pièces jointes et outils", "de" to "Anhänge & Tools hinzufügen", "ru" to "Добавить вложения и инструменты", "ar" to "إضافة مرفقات وأدوات"),
    )

    // Most labels never match a dynamic template. Only compile a pattern when its
    // fixed prefix is possible, and always run the original full match for candidates.
    private class UiPattern(source: String) {
        private val pattern by lazy { Regex(source) }
        private val prefix = source.removePrefix("^").takeWhile { it in '\u3400'..'\u9fff' }
        private val startsWithNumber = source.startsWith("""^(\d""")

        fun matchEntire(text: String): MatchResult? {
            if (!text.startsWith(prefix)) return null
            if (startsWithNumber && text.firstOrNull()?.isDigit() != true) return null
            return pattern.matchEntire(text)
        }
    }

    // Strictly anchored FULL-STRING dynamic pattern matchers (never partial substring .replace()!)
    private val RX_RUNNING_PORT = UiPattern("""^运行中\s*:(\d+)$""")
    private val RX_NEW_VERSION_BADGE = UiPattern("""^新版本\s+v?([0-9A-Za-z._-]+)$""")
    private val RX_UPDATE_NOW_VER = UiPattern("""^立即更新\s+v?([0-9A-Za-z._-]+)$""")
    private val RX_OTA_READY_BANNER = UiPattern("""^新版本\s+v?([0-9A-Za-z._-]+)\s*已就绪\s*·\s*点击极速更新$""")
    private val RX_CONNECTED_COUNT = UiPattern("""^已接入\s*(\d+)\s*项$""")
    private val RX_ENABLED_ROUTINES = UiPattern("""^(\d+)\s*条启用$""")
    private val RX_REPORT_COUNT = UiPattern("""^(\d+)\s*份$""")
    private val RX_SKILL_COUNT = UiPattern("""^(\d+)\s*项技能$""")
    private val RX_FRIEND_COUNT = UiPattern("""^(\d+)\s*位好友$""")
    private val RX_BALANCE = UiPattern("""^余额\s+(.+)$""")
    private val RX_REMAINING = UiPattern("""^剩余额度\s+(.+)$""")
    private val RX_QUOTA = UiPattern("""^总额度\s+(.+)$""")
    private val RX_USED = UiPattern("""^已用\s+(.+)$""")
    private val RX_VD_APP = UiPattern("""^独立虚拟屏\s*·\s*(.+)$""")
    private val RX_VD_APP_PREVIEW = UiPattern("""^独立虚拟屏运行中\s*·\s*(.+?)\s*·\s*点击预览$""")
    private val RX_MULTI_VSCREEN_COUNT = UiPattern("""^多虚拟屏·(\d+)$""")
    private val RX_PARALLEL_BANNER = UiPattern("""^(\d+)\s*个任务正在并发运行\s*·\s*点击集中管理$""")
    private val RX_NOW_PLAYING = UiPattern("""^正在播放\s*·\s*(.+)$""")
    private val RX_PAUSED_PLAYING = UiPattern("""^已暂停\s*·\s*(.+)$""")
    private val RX_APPEARANCE_SUB = UiPattern("""^主题：(.+?)\s*·\s*语言：(.+?)\s*·\s*当前版本\s*(.+)$""")
    private val RX_STEP_RUNNING = UiPattern("""^执行中\s*·\s*第\s*(\d+)\s*步$""")
    private val RX_STEP_DONE = UiPattern("""^已完成\s*(\d+)\s*步$""")
    private val RX_STEP_STOPPED = UiPattern("""^已暂停\s*·\s*完成\s*(\d+)\s*步$""")
    private val RX_STEP_INDEX = UiPattern("""^第\s*(\d+)\s*步$""")
    private val RX_OLDER_STEPS = UiPattern("""^展开更早的\s*(\d+)\s*步记录\s*▴$""")
    private val RX_STEER_COUNT = UiPattern("""^已实时调整\s*(\d+)\s*次$""")
    private val RX_REPLAY_STEP = UiPattern("""^回放第\s*(\d+)/(\d+)\s*步$""")
    private val RX_PAUSED_STEP = UiPattern("""^已暂停\s*·\s*第\s*(\d+)/(\d+)\s*步$""")
    private val RX_REPLAY_ACTIVE = UiPattern("""^过程回放中\s*·\s*(\d+)/(\d+)$""")
    private val RX_REPLAY_PAUSED = UiPattern("""^回放已暂停\s*·\s*(\d+)/(\d+)$""")
    private val RX_REPLAY_DONE = UiPattern("""^回放完成\s*·\s*(\d+)\s*步全览$""")
    private val RX_BG_VD_APP = UiPattern("""^后台独立虚拟屏\s*·\s*(.+)$""")
    private val RX_SAVINGS_COUNT = UiPattern("""^省流直达\s*(\d+)\s*次$""")
    private val RX_OTA_DOWNLOADING_PCT = UiPattern("""^高速下载中\s*(\d+)%$""")
    private val RX_OTA_ETA_SEC = UiPattern("""^预计剩余\s*(\d+)\s*秒$""")
    private val RX_OTA_ETA_MIN = UiPattern("""^预计剩余\s*(\d+)\s*分\s*(\d+)\s*秒$""")
    private val RX_OTA_ETA_HR = UiPattern("""^预计剩余\s*(\d+)\s*小时\+$""")
    private val RX_SCREEN_COUNT = UiPattern("""^(\d+)\s*/\s*(\d+)\s*屏$""")
    private val RX_DISPLAY_SLOT = UiPattern("""^(.+?)\s*·\s*(\d+)号屏$""")
    private val RX_TOOLS_COUNT = UiPattern("""^已连接\s*·\s*(\d+)\s*工具$""")
    private val RX_GKD_SKIPS = UiPattern("""^已开启\s*·\s*今日跳过\s*(\d+)\s*次\s*/\s*累计\s*(\d+)\s*次\s*·\s*支持导入 GKD 订阅$""")
    private val RX_ARCHIVE_REPORTS = UiPattern("""^已永久归档\s*(\d+)\s*份任务报告\s*·\s*支持 Markdown / HTML 导出$""")
    private val RX_ENABLED_ROUTINES_SUB = UiPattern("""^已启用\s*(\d+)\s*条自动化例程\s*·\s*到点静默执行并汇总推送$""")
    private val RX_ONBOARDING_REM = UiPattern("""^开启以上推荐权限可解锁完整语音与跨应用自动化（还差\s*(\d+)\s*项）$""")
    private val RX_PET_TAIL = UiPattern("""^(.+?)轻晃光尾回应了你，默契值\s*\+(\d+)\s*✦$""")
    private val RX_PET_ENCOURAGE = UiPattern("""^收到你的鼓励，(.+?)随时准备投入下一项任务$""")
    private val RX_PET_FULL = UiPattern("""^状态满格！今天有什么想交给(.+?)分担的？$""")
    private val RX_PET_COMFORT = UiPattern("""^好舒服～(.+?)的能量环正柔和亮起\s*✦$""")
    private val RX_PET_FEED = UiPattern("""^(.+?)吸收了星尘能量，活力值充能至\s*(\d+)%\s*✦$""")
    private val RX_PET_WATER_GOAL = UiPattern("""^今日喝水\s*(\d+)/(\d+)\s*杯达标，(.+?)为你庆祝\s*✦$""")
    private val RX_PET_WATER_EXTRA = UiPattern("""^第\s*(\d+)\s*杯水记录完成，水分充足\s*✦$""")
    private val RX_PET_WATER_CUP = UiPattern("""^今日第\s*(\d+)/(\d+)\s*杯水打卡完成，继续保持\s*✦$""")
    private val RX_PET_WATER_PROG = UiPattern("""^补水进度\s*(\d+)/(\d+)，活力值\s*(\d+)%\s*✦$""")
    private val RX_INSTALLED_PLAZA = UiPattern("""^已装\s*(\d+)\s*个$""")
    private val RX_SCREEN_INDEX = UiPattern("""^(\d+)号屏$""")
    private val RX_MULTI_SCREEN_PILL = UiPattern("""^多虚拟屏\s*·\s*(\d+)\s*屏$""")

    private val ZH_CN_TO_TW_CHARS by lazy { buildTraditionalChars() }
    private fun buildTraditionalChars(): Map<Char, Char> = mapOf(
        '设' to '設', '置' to '置', '账' to '帳', '号' to '號', '关' to '關', '闭' to '閉',
        '开' to '開', '启' to '啟', '语' to '語', '言' to '言', '隐' to '隱', '私' to '私',
        '权' to '權', '限' to '限', '虚' to '虛', '拟' to '擬', '屏' to '屏', '动' to '動',
        '态' to '態', '发' to '發', '现' to '現', '导' to '導', '入' to '入', '出' to '出',
        '编' to '編', '辑' to '輯', '复' to '複', '制' to '製', '删' to '刪', '储' to '儲',
        '存' to '存', '确' to '確', '认' to '認', '联' to '聯', '网' to '網', '络' to '絡',
        '线' to '線', '无' to '無', '电' to '電', '话' to '話', '听' to '聽', '说' to '說',
        '读' to '讀', '写' to '寫', '图' to '圖', '视' to '視', '频' to '頻', '音' to '音',
        '乐' to '樂', '车' to '車', '机' to '機', '蓝' to '藍', '牙' to '牙', '池' to '池',
        '健' to '健', '康' to '康', '诊' to '診', '断' to '斷', '时' to '時', '间' to '間',
        '记' to '記', '忆' to '憶', '录' to '錄', '报' to '報', '档' to '檔', '归' to '歸',
        '护' to '護', '卫' to '衛', '墙' to '牆', '检' to '檢', '测' to '測', '验' to '驗',
        '证' to '證', '码' to '碼', '密' to '密', '强' to '強', '弱' to '弱', '浅' to '淺',
        '体' to '體', '简' to '簡', '繁' to '繁', '传' to '傳', '输' to '輸', '进' to '進',
        '退' to '退', '登' to '登', '注' to '註', '销' to '銷', '邮' to '郵', '箱' to '箱',
        '昵' to '暱', '称' to '稱', '订' to '訂', '阅' to '閱', '应' to '應', '用' to '用',
        '实' to '實', '即' to '即', '总' to '總', '余' to '餘', '额' to '額', '项' to '項',
        '条' to '條', '个' to '個', '们' to '們', '这' to '這', '里' to '裡', '为' to '為',
        '与' to '與', '及' to '及', '或' to '或', '仅' to '僅', '从' to '從', '对' to '對',
        '将' to '將', '会' to '會', '点' to '點', '击' to '擊', '选' to '選', '择' to '擇',
        '换' to '換', '装' to '裝', '载' to '載', '续' to '續', '暂' to '暫', '停' to '停',
        '运' to '運', '行' to '行', '执' to '執', '计' to '計', '划' to '劃', '规' to '規',
        '优' to '優', '化' to '化', '处' to '處', '理' to '理', '务' to '務', '服' to '服',
        '软' to '軟', '件' to '件', '硬' to '硬', '统' to '統', '系' to '系', '风' to '風',
        '格' to '格', '主' to '主', '题' to '題', '观' to '觀', '于' to '於', '广' to '廣',
        '场' to '場', '插' to '插', '源' to '源', '迁' to '遷', '移' to '移',
        '历' to '歷', '史' to '史', '际' to '際', '踪' to '蹤', '拦' to '攔',
        '截' to '截', '飞' to '飛', '书' to '書', '企' to '企', '微' to '微', '信' to '信',
        '宠' to '寵', '悬' to '懸', '浮' to '浮', '窗' to '窗', '随' to '隨', '占' to '佔',
        '唤' to '喚', '键' to '鍵', '盘' to '盤', '钟' to '鐘', '览' to '覽',
        '轻' to '輕', '离' to '離', '航' to '航', '办' to '辦', '演' to '演',
        '示' to '示', '汇' to '匯', '专' to '專', '属' to '屬', '智' to '智', '能' to '能',
        '远' to '遠', '程' to '程', '仓' to '倉', '库' to '庫', '协' to '協', '作' to '作',
        '识' to '識', '谱' to '譜', '习' to '習', '惯' to '慣', '长' to '長',
        '期' to '期', '偏' to '偏', '好' to '好', '欢' to '歡', '迎' to '迎', '请' to '請',
        '内' to '內', '容' to '容', '错' to '錯', '误' to '誤', '败' to '敗',
        '功' to '功', '赞' to '讚', '踩' to '踩', '节' to '節', '约' to '約', '省' to '省',
    )

    private fun toTraditionalChinese(simplified: String): String {
        val chars = ZH_CN_TO_TW_CHARS
        val sb = StringBuilder(simplified.length)
        for (ch in simplified) {
            sb.append(chars[ch] ?: ch)
        }
        return sb.toString()
    }

    private fun langKey(lang: SolLanguage): String = when (lang) {
        SolLanguage.ZH_CN -> "zh-cn"
        SolLanguage.ZH_TW, SolLanguage.ZH_HK -> "zh-tw"
        SolLanguage.EN -> "en"
        SolLanguage.JA -> "ja"
        SolLanguage.KO -> "ko"
        SolLanguage.ES, SolLanguage.ES_419 -> "es"
        SolLanguage.FR, SolLanguage.FR_CA -> "fr"
        SolLanguage.DE -> "de"
        SolLanguage.PT, SolLanguage.PT_PT -> "pt"
        SolLanguage.RU -> "ru"
        SolLanguage.AR -> "ar"
        SolLanguage.HI -> "hi"
        SolLanguage.ID -> "id"
        SolLanguage.VI -> "vi"
        SolLanguage.TH -> "th"
        SolLanguage.TR -> "tr"
        SolLanguage.IT -> "it"
        else -> lang.code
    }

    /** Maps common core labels directly to [SolStrings] so ALL 67 languages get native UI strings. */
    private fun lookupFromSolStrings(zh: String, strings: SolStrings): String? = when (zh) {
        "关闭" -> strings.close
        "取消" -> strings.cancel
        "保存" -> strings.save
        "确认" -> strings.confirm
        "删除" -> strings.delete
        "保留" -> strings.keep
        "复制" -> strings.copy
        "朗读" -> strings.speak
        "设置" -> strings.settingsTitle
        "检查更新" -> strings.otaCheckUpdate
        "检查中…", "检查更新中" -> strings.otaChecking
        "立即更新" -> strings.otaUpdateNow
        "跟随系统" -> strings.languageAutoLabel
        "端侧加密" -> strings.encryptedOnDevice
        "未配置" -> strings.apiNotConfigured
        else -> null
    }

    /**
     * Returns a [SolStrings] match ONLY when it is genuinely native for [lang] (never letting an
     * inherited English default in `EN_STRINGS.copy(...)` shadow a native pack or phrase entry).
     */
    private fun lookupNativeFromSolStrings(lang: SolLanguage, zh: String, strings: SolStrings): String? {
        val candidate = lookupFromSolStrings(zh, strings)?.takeIf { it.isNotBlank() } ?: return null
        if (lang == SolLanguage.EN) return candidate
        val enDefault = lookupFromSolStrings(zh, SolI18n.stringsFor(SolLanguage.EN))
        if (enDefault != null && candidate == enDefault) return null
        return candidate
    }

    /**
     * Translates any UI label to the active [SolLanguage] cleanly across all 67 languages
     * without ever corrupting Chinese into mixed Chinglish substrings.
     */
    fun tr(
        lang: SolLanguage,
        zh: String,
        enFallback: String = "",
        strings: SolStrings? = null,
    ): String {
        if (lang == SolLanguage.ZH_CN) return zh
        val trimmed = zh.trim()
        if (trimmed.isEmpty()) return zh

        val productFirst = lang == SolLanguage.EN || lang == SolLanguage.RU
        if (productFirst) SolProductLocalizer.tr(lang, zh)?.let { return it }

        // 1. Exact 67-language Codex offline UI packs FIRST so regional packs (pt-PT, zh-HK, es-419, fr-CA)
        //    and all 67 locales are NEVER shadowed by collapsed parent-language PHRASE_MAP or inherited defaults.
        SolCodexLocalePacks.lookup(lang, trimmed)?.let { return it }

        // 2. Native (non-English-inherited) match from SolStrings
        val resolvedStrings = strings ?: SolI18n.stringsFor(lang)
        lookupNativeFromSolStrings(lang, trimmed, resolvedStrings)?.let { return it }

        // 3. Curated exact phrase table (exact language entry only — defer English fallback!)
        val key = langKey(lang)
        val table = PHRASE_MAP[trimmed]
        if (table != null) {
            table[key]?.let { return it }
        }
        if (!productFirst) SolProductLocalizer.tr(lang, zh)?.let { return it }
        SolLanguagePacks.lookup(lang.code, zh)?.let { return it }

        // 4. Strictly anchored full-string dynamic pattern translation (zero partial Chinglish mangling!)
        translateDynamicUiTextOrNull(trimmed, lang)?.let { return it }

        // 5. Traditional Chinese clean character conversion (before English fallbacks)
        if (lang == SolLanguage.ZH_TW || lang == SolLanguage.ZH_HK) return toTraditionalChinese(zh)

        // 6. Curated English fallback, caller-supplied natural English fallback, or original string untouched
        table?.get("en")?.let { return it }
        if (enFallback.isNotBlank()) return enFallback
        return zh
    }

    /**
     * Strictly anchored full-string pattern translator for badges/counters/status lines with embedded numbers.
     * Preserves public `String` return signature and NEVER mutates partial Chinese substrings into Chinglish.
     */
    fun translateDynamicUiText(raw: String, lang: SolLanguage): String =
        SolCodexLocalePacks.lookup(lang, raw.trim())
            ?: SolProductLocalizer.tr(lang, raw)
            ?: translateDynamicUiTextOrNull(raw, lang)
            ?: if (lang == SolLanguage.ZH_TW || lang == SolLanguage.ZH_HK) toTraditionalChinese(raw) else raw

    private fun formatPackTemplate(lang: SolLanguage, zhTemplateKey: String, vararg args: Any?): String? {
        val tpl = SolCodexLocalePacks.lookup(lang, zhTemplateKey) ?: return null
        return SolI18n.safeFormat(tpl, *args)
    }

    private fun packWord(lang: SolLanguage, zhKey: String, fallback: String): String =
        SolCodexLocalePacks.lookup(lang, zhKey)?.takeIf { it.isNotBlank() }
            ?: SolLanguagePacks.lookup(lang.code, zhKey)?.takeIf { it.isNotBlank() }
            ?: fallback

    private fun localizedStep(lang: SolLanguage, n: String, st: SolStrings): String = when (lang) {
        SolLanguage.EN -> "Step $n"
        SolLanguage.JA -> "ステップ $n"
        SolLanguage.KO -> "${n}단계"
        SolLanguage.ES, SolLanguage.ES_419 -> "Paso $n"
        SolLanguage.FR, SolLanguage.FR_CA -> "Étape $n"
        SolLanguage.DE -> "Schritt $n"
        SolLanguage.RU -> "Шаг $n"
        SolLanguage.AR -> "الخطوة $n"
        else -> "${SolLanguagePacks.lookup(lang.code, "步骤") ?: st.execProgress} $n"
    }

    private fun translateDynamicUiTextOrNull(raw: String, rawLang: SolLanguage): String? {
        if (rawLang == SolLanguage.ZH_CN) return raw
        val isTradZh = rawLang == SolLanguage.ZH_TW || rawLang == SolLanguage.ZH_HK
        val s = raw.trim()
        if (s.length > 4096 || s.none { it in '\u3400'..'\u9fff' }) return null
        val st by lazy { SolI18n.stringsFor(rawLang) }
        val gc by lazy { SolGlobalEqualityCopy.forLanguage(rawLang) }

        RX_RUNNING_PORT.matchEntire(s)?.let { m ->
            val port = m.groupValues[1]
            formatPackTemplate(rawLang, "运行中 :%s", port)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.JA -> "稼働中 :$port"
                SolLanguage.EN -> "Running :$port"
                else -> "${st.statusRunning} :$port"
            }
        }
        RX_NEW_VERSION_BADGE.matchEntire(s)?.let { m ->
            val ver = m.groupValues[1]
            formatPackTemplate(rawLang, "新版本 v%s", ver)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Update v$ver"
                SolLanguage.JA -> "新バージョン v$ver"
                SolLanguage.KO -> "새 버전 v$ver"
                SolLanguage.ES -> "Nueva v$ver"
                SolLanguage.FR -> "Nouvelle v$ver"
                SolLanguage.DE -> "Neu v$ver"
                SolLanguage.RU -> "Новая v$ver"
                SolLanguage.AR -> "تحديث v$ver"
                else -> {
                    val word = SolCodexLocalePacks.lookup(rawLang, "新版本")
                    if (!word.isNullOrBlank()) "$word v$ver" else "${st.newVersionBadgePrefix}$ver"
                }
            }
        }
        RX_UPDATE_NOW_VER.matchEntire(s)?.let { m ->
            val ver = m.groupValues[1]
            formatPackTemplate(rawLang, "立即更新 v%s", ver)?.let { return it }
            if (isTradZh) return null
            return "${st.otaUpdateNow} v$ver"
        }
        RX_OTA_READY_BANNER.matchEntire(s)?.let { m ->
            val ver = m.groupValues[1]
            formatPackTemplate(rawLang, "新版本 v%s 已就绪 · 点击极速更新", ver)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Version v$ver ready · Tap to update"
                SolLanguage.JA -> "新バージョン v$ver 準備完了 · タップで更新"
                SolLanguage.KO -> "새 버전 v$ver 준비됨 · 탭하여 업데이트"
                SolLanguage.ES -> "Versión v$ver lista · Pulsa para actualizar"
                SolLanguage.FR -> "Version v$ver prête · Appuyez pour mettre à jour"
                SolLanguage.DE -> "Version v$ver bereit · Tippen zum Aktualisieren"
                SolLanguage.RU -> "Версия v$ver готова · Нажмите для обновления"
                SolLanguage.AR -> "الإصدار v$ver جاهز · انقر للتحديث"
                else -> SolI18n.safeFormat(st.otaBannerReady, ver)
            }
        }
        RX_CONNECTED_COUNT.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "已接入 %s 项", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n Connected"
                SolLanguage.JA -> "${n}件連携済"
                SolLanguage.KO -> "${n}개 연결됨"
                SolLanguage.ES -> "$n Conectados"
                SolLanguage.FR -> "$n Connectés"
                SolLanguage.DE -> "$n Verbunden"
                SolLanguage.RU -> "Подключено: $n"
                SolLanguage.AR -> "$n متصل"
                else -> "$n ${packWord(rawLang, "已连接", st.grantedLabel)}"
            }
        }
        RX_ENABLED_ROUTINES.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "%s 条启用", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n Active"
                SolLanguage.JA -> "${n}件有効"
                SolLanguage.KO -> "${n}개 활성"
                SolLanguage.ES -> "$n Activos"
                SolLanguage.FR -> "$n Actifs"
                SolLanguage.DE -> "$n Aktiv"
                SolLanguage.RU -> "Активно: $n"
                SolLanguage.AR -> "$n نشط"
                else -> "$n ${packWord(rawLang, "已开启", st.statusRunning)}"
            }
        }
        RX_REPORT_COUNT.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "%s 份", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n Reports"
                SolLanguage.JA -> "${n}件"
                SolLanguage.KO -> "${n}건"
                SolLanguage.ES -> "$n Informes"
                SolLanguage.FR -> "$n Rapports"
                SolLanguage.DE -> "$n Berichte"
                SolLanguage.RU -> "$n отчётов"
                SolLanguage.AR -> "$n تقارير"
                else -> "$n ${st.taskReport}"
            }
        }
        RX_SKILL_COUNT.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "%s 项技能", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n Skills"
                SolLanguage.JA -> "${n}スキル"
                SolLanguage.KO -> "${n}개 스킬"
                SolLanguage.ES -> "$n Skills"
                SolLanguage.FR -> "$n Compétences"
                SolLanguage.DE -> "$n Skills"
                SolLanguage.RU -> "$n навыков"
                SolLanguage.AR -> "$n مهارات"
                else -> "$n ${packWord(rawLang, "技能", packWord(rawLang, "插件与技能", gc.chipKnowledge))}"
            }
        }
        RX_FRIEND_COUNT.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "%s 位好友", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n Friends"
                SolLanguage.JA -> "友達 ${n}人"
                SolLanguage.KO -> "친구 ${n}명"
                SolLanguage.ES, SolLanguage.ES_419 -> "$n Amigos"
                SolLanguage.FR, SolLanguage.FR_CA -> "$n Amis"
                SolLanguage.DE -> "$n Freunde"
                SolLanguage.RU -> "$n друзей"
                SolLanguage.AR -> "$n أصدقاء"
                else -> "$n · ${packWord(rawLang, "全球社区", gc.equalityTitle)}"
            }
        }
        RX_BALANCE.matchEntire(s)?.let { m ->
            val v = m.groupValues[1]
            formatPackTemplate(rawLang, "余额 %s", v)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Balance $v"
                SolLanguage.JA -> "残高 $v"
                SolLanguage.KO -> "잔액 $v"
                SolLanguage.ES, SolLanguage.ES_419 -> "Saldo $v"
                SolLanguage.FR, SolLanguage.FR_CA -> "Solde $v"
                SolLanguage.DE -> "Guthaben $v"
                SolLanguage.RU -> "Баланс $v"
                SolLanguage.AR -> "الرصيد $v"
                else -> "${packWord(rawLang, "额度与优惠", st.execProgress)} $v"
            }
        }
        RX_REMAINING.matchEntire(s)?.let { m ->
            val v = m.groupValues[1]
            formatPackTemplate(rawLang, "剩余额度 %s", v)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Remaining $v"
                SolLanguage.JA -> "残り $v"
                SolLanguage.KO -> "잔여 $v"
                SolLanguage.ES, SolLanguage.ES_419 -> "Restante $v"
                SolLanguage.FR, SolLanguage.FR_CA -> "Restant $v"
                SolLanguage.DE -> "Verbleibend $v"
                SolLanguage.RU -> "Остаток $v"
                SolLanguage.AR -> "المتبقي $v"
                else -> "${packWord(rawLang, "额度可用", packWord(rawLang, "额度与优惠", st.execProgress))} $v"
            }
        }
        RX_QUOTA.matchEntire(s)?.let { m ->
            val v = m.groupValues[1]
            formatPackTemplate(rawLang, "总额度 %s", v)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Quota $v"
                SolLanguage.JA -> "上限 $v"
                SolLanguage.KO -> "총 한도 $v"
                SolLanguage.ES, SolLanguage.ES_419 -> "Cuota $v"
                SolLanguage.FR, SolLanguage.FR_CA -> "Quota $v"
                SolLanguage.DE -> "Limit $v"
                SolLanguage.RU -> "Лимит $v"
                SolLanguage.AR -> "الحصة $v"
                else -> "${packWord(rawLang, "额度与优惠", st.execProgress)} $v"
            }
        }
        RX_USED.matchEntire(s)?.let { m ->
            val v = m.groupValues[1]
            formatPackTemplate(rawLang, "已用 %s", v)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Used $v"
                SolLanguage.JA -> "使用済 $v"
                SolLanguage.KO -> "사용 $v"
                SolLanguage.ES, SolLanguage.ES_419 -> "Usado $v"
                SolLanguage.FR, SolLanguage.FR_CA -> "Utilisé $v"
                SolLanguage.DE -> "Genutzt $v"
                SolLanguage.RU -> "Использовано $v"
                SolLanguage.AR -> "المستخدم $v"
                else -> "${st.execProgress} $v"
            }
        }
        RX_VD_APP_PREVIEW.matchEntire(s)?.let { m ->
            val appName = m.groupValues[1]
            formatPackTemplate(rawLang, "独立虚拟屏运行中 · %s · 点击预览", appName)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Virtual Display · $appName · Tap to Preview"
                SolLanguage.JA -> "仮想画面稼働中 · $appName · タップで表示"
                SolLanguage.KO -> "가상 화면 실행 중 · $appName · 탭하여 미리보기"
                SolLanguage.ES, SolLanguage.ES_419 -> "Pantalla Virtual · $appName · Ver"
                SolLanguage.FR, SolLanguage.FR_CA -> "Écran Virtuel · $appName · Aperçu"
                SolLanguage.DE -> "Virtuelles Display · $appName · Vorschau"
                SolLanguage.RU -> "Вирт. экран · $appName · Просмотр"
                SolLanguage.AR -> "شاشة افتراضية · $appName · انقر للمعاينة"
                else -> "${st.virtualScreenActiveChip} · $appName"
            }
        }
        RX_VD_APP.matchEntire(s)?.let { m ->
            val appName = m.groupValues[1]
            formatPackTemplate(rawLang, "独立虚拟屏 · %s", appName)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Virtual Display · $appName"
                SolLanguage.JA -> "仮想画面 · $appName"
                SolLanguage.KO -> "가상 화면 · $appName"
                SolLanguage.ES, SolLanguage.ES_419 -> "Pantalla Virtual · $appName"
                SolLanguage.FR, SolLanguage.FR_CA -> "Écran Virtuel · $appName"
                SolLanguage.DE -> "Virtuelles Display · $appName"
                SolLanguage.RU -> "Вирт. экран · $appName"
                SolLanguage.AR -> "شاشة افتراضية · $appName"
                else -> "${packWord(rawLang, "独立虚拟屏", st.virtualScreenActiveChip)} · $appName"
            }
        }
        RX_BG_VD_APP.matchEntire(s)?.let { m ->
            val appName = m.groupValues[1]
            formatPackTemplate(rawLang, "后台独立虚拟屏 · %s", appName)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Background Virtual Display · $appName"
                SolLanguage.JA -> "バックグラウンド仮想画面 · $appName"
                SolLanguage.KO -> "백그라운드 가상 화면 · $appName"
                SolLanguage.ES, SolLanguage.ES_419 -> "Pantalla Virtual · $appName"
                SolLanguage.FR, SolLanguage.FR_CA -> "Écran Virtuel · $appName"
                SolLanguage.DE -> "Virtuelles Display · $appName"
                SolLanguage.RU -> "Виртуальный экран · $appName"
                SolLanguage.AR -> "الشاشة الافتراضية · $appName"
                else -> "${packWord(rawLang, "独立虚拟屏", st.virtualScreenActiveChip)} · $appName"
            }
        }
        RX_MULTI_VSCREEN_COUNT.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "多虚拟屏·%s", n)?.let { return it }
            if (isTradZh) return null
            val prefix = if (rawLang == SolLanguage.EN) "Multi-Screen" else packWord(rawLang, "多屏总览", packWord(rawLang, "虚拟屏", st.virtualScreenActiveChip))
            return "$prefix·$n"
        }
        RX_PARALLEL_BANNER.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "%s 个任务正在并发运行 · 点击集中管理", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n parallel tasks running · Tap to manage"
                SolLanguage.JA -> "${n}件のタスクを並列実行中 · タップで管理"
                SolLanguage.KO -> "${n}개 작업 병렬 실행 중 · 탭하여 관리"
                SolLanguage.ES, SolLanguage.ES_419 -> "$n tareas paralelas activas · Gestionar"
                SolLanguage.FR, SolLanguage.FR_CA -> "$n tâches parallèles en cours · Gérer"
                SolLanguage.DE -> "$n parallele Aufgaben aktiv · Verwalten"
                SolLanguage.RU -> "Параллельно задач: $n · Управлять"
                SolLanguage.AR -> "$n مهام متوازية قيد التشغيل · انقر للإدارة"
                else -> "${gc.chipParallel} ($n) · ${packWord(rawLang, "管理", st.statusRunning)}"
            }
        }
        RX_NOW_PLAYING.matchEntire(s)?.let { m ->
            val title = m.groupValues[1]
            formatPackTemplate(rawLang, "正在播放 · %s", title)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Playing · $title"
                SolLanguage.JA -> "再生中 · $title"
                SolLanguage.KO -> "재생 중 · $title"
                SolLanguage.ES, SolLanguage.ES_419 -> "Reproduciendo · $title"
                SolLanguage.FR, SolLanguage.FR_CA -> "Lecture · $title"
                SolLanguage.DE -> "Läuft · $title"
                SolLanguage.RU -> "Играет · $title"
                SolLanguage.AR -> "قيد التشغيل · $title"
                else -> "${st.statusRunning} · $title"
            }
        }
        RX_PAUSED_PLAYING.matchEntire(s)?.let { m ->
            val title = m.groupValues[1]
            formatPackTemplate(rawLang, "已暂停 · %s", title)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Paused · $title"
                SolLanguage.JA -> "一時停止 · $title"
                SolLanguage.KO -> "일시정지 · $title"
                SolLanguage.ES, SolLanguage.ES_419 -> "En pausa · $title"
                SolLanguage.FR, SolLanguage.FR_CA -> "En pause · $title"
                SolLanguage.DE -> "Pausiert · $title"
                SolLanguage.RU -> "Пауза · $title"
                SolLanguage.AR -> "متوقف مؤقتاً · $title"
                else -> "${packWord(rawLang, "已暂停", st.statusStopped)} · $title"
            }
        }
        RX_APPEARANCE_SUB.matchEntire(s)?.let { m ->
            val theme = tr(rawLang, m.groupValues[1], m.groupValues[1])
            val lng = tr(rawLang, m.groupValues[2], m.groupValues[2])
            val ver = m.groupValues[3]
            formatPackTemplate(rawLang, "主题：%s · 语言：%s · 当前版本 %s", theme, lng, ver)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Theme: $theme · Language: $lng · $ver"
                SolLanguage.JA -> "テーマ：$theme · 言語：$lng · $ver"
                SolLanguage.KO -> "테마: $theme · 언어: $lng · $ver"
                SolLanguage.ES, SolLanguage.ES_419 -> "Tema: $theme · Idioma: $lng · $ver"
                SolLanguage.FR, SolLanguage.FR_CA -> "Thème : $theme · Langue : $lng · $ver"
                SolLanguage.DE -> "Design: $theme · Sprache: $lng · $ver"
                SolLanguage.RU -> "Тема: $theme · Язык: $lng · $ver"
                SolLanguage.AR -> "السمة: $theme · اللغة: $lng · $ver"
                else -> "${gc.chipTheme}: $theme · ${st.languageRowLabel}: $lng · $ver"
            }
        }
        RX_STEP_RUNNING.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "执行中 · 第 %s 步", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Running · Step $n"
                SolLanguage.JA -> "実行中 · ステップ $n"
                SolLanguage.KO -> "실행 중 · ${n}단계"
                SolLanguage.ES, SolLanguage.ES_419 -> "Ejecutando · Paso $n"
                SolLanguage.FR, SolLanguage.FR_CA -> "En cours · Étape $n"
                SolLanguage.DE -> "Läuft · Schritt $n"
                SolLanguage.RU -> "Выполняется · Шаг $n"
                SolLanguage.AR -> "قيد التنفيذ · الخطوة $n"
                else -> "${st.statusRunning} · ${localizedStep(rawLang, n, st)}"
            }
        }
        RX_STEP_DONE.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "已完成 %s 步", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Completed $n steps"
                SolLanguage.JA -> "${n}ステップ完了"
                SolLanguage.KO -> "${n}단계 완료"
                SolLanguage.ES, SolLanguage.ES_419 -> "$n pasos completados"
                SolLanguage.FR, SolLanguage.FR_CA -> "$n étapes terminées"
                SolLanguage.DE -> "$n Schritte abgeschlossen"
                SolLanguage.RU -> "Выполнено шагов: $n"
                SolLanguage.AR -> "اكتملت $n خطوات"
                else -> "${st.statusDone} · ${localizedStep(rawLang, n, st)}"
            }
        }
        RX_STEP_STOPPED.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "已暂停 · 完成 %s 步", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Stopped · $n steps done"
                SolLanguage.JA -> "一時停止 · ${n}ステップ完了"
                SolLanguage.KO -> "중지됨 · ${n}단계 완료"
                SolLanguage.ES, SolLanguage.ES_419 -> "Detenido · $n pasos"
                SolLanguage.FR, SolLanguage.FR_CA -> "Arrêté · $n étapes"
                SolLanguage.DE -> "Gestoppt · $n Schritte"
                SolLanguage.RU -> "Остановлено · шагов: $n"
                SolLanguage.AR -> "متوقف · أُنجزت $n خطوات"
                else -> "${packWord(rawLang, "已暂停", st.statusStopped)} · ${localizedStep(rawLang, n, st)}"
            }
        }
        RX_STEP_INDEX.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "第 %s 步", n)?.let { return it }
            if (isTradZh) return null
            return localizedStep(rawLang, n, st)
        }
        RX_OLDER_STEPS.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "展开更早的 %s 步记录 ▴", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Show $n earlier steps ▴"
                SolLanguage.JA -> "以前の${n}ステップを表示 ▴"
                SolLanguage.KO -> "이전 ${n}단계 더 보기 ▴"
                SolLanguage.ES, SolLanguage.ES_419 -> "Mostrar $n pasos anteriores ▴"
                SolLanguage.FR, SolLanguage.FR_CA -> "Afficher $n étapes précédentes ▴"
                SolLanguage.DE -> "$n frühere Schritte anzeigen ▴"
                SolLanguage.RU -> "Показать ещё $n шагов ▴"
                SolLanguage.AR -> "عرض $n خطوات سابقة ▴"
                else -> "${localizedStep(rawLang, n, st)} ▴"
            }
        }
        RX_STEER_COUNT.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "已实时调整 %s 次", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Steered ${n}×"
                SolLanguage.JA -> "${n}回リアルタイム調整済"
                SolLanguage.KO -> "실시간 조정 ${n}회"
                SolLanguage.ES, SolLanguage.ES_419 -> "Ajustado ${n}×"
                SolLanguage.FR, SolLanguage.FR_CA -> "Ajusté ${n}×"
                SolLanguage.DE -> "${n}× angepasst"
                SolLanguage.RU -> "Скорректировано: ${n}×"
                SolLanguage.AR -> "تم التعديل ${n}×"
                else -> "${st.execProgress} ${n}×"
            }
        }
        RX_REPLAY_STEP.matchEntire(s)?.let { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]
            formatPackTemplate(rawLang, "回放第 %s/%s 步", a, b)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Replaying $a/$b"
                SolLanguage.JA -> "再生中 $a/$b"
                SolLanguage.KO -> "재생 중 $a/$b"
                SolLanguage.ES, SolLanguage.ES_419 -> "Reproduciendo $a/$b"
                SolLanguage.FR, SolLanguage.FR_CA -> "Lecture $a/$b"
                SolLanguage.DE -> "Wiedergabe $a/$b"
                SolLanguage.RU -> "Повтор $a/$b"
                SolLanguage.AR -> "إعادة العرض $a/$b"
                else -> "${st.statusRunning} $a/$b"
            }
        }
        RX_PAUSED_STEP.matchEntire(s)?.let { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]
            formatPackTemplate(rawLang, "已暂停 · 第 %s/%s 步", a, b)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Paused · Step $a/$b"
                SolLanguage.JA -> "一時停止 · $a/$b"
                SolLanguage.KO -> "일시정지 · $a/$b"
                SolLanguage.ES, SolLanguage.ES_419 -> "Pausado · $a/$b"
                SolLanguage.FR, SolLanguage.FR_CA -> "En pause · $a/$b"
                SolLanguage.DE -> "Pausiert · $a/$b"
                SolLanguage.RU -> "Пауза · $a/$b"
                SolLanguage.AR -> "متوقف · $a/$b"
                else -> "${packWord(rawLang, "已暂停", st.statusStopped)} · $a/$b"
            }
        }
        RX_REPLAY_ACTIVE.matchEntire(s)?.let { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]
            formatPackTemplate(rawLang, "过程回放中 · %s/%s", a, b)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Replaying · $a/$b"
                SolLanguage.JA -> "再生中 · $a/$b"
                SolLanguage.KO -> "재생 중 · $a/$b"
                SolLanguage.ES, SolLanguage.ES_419 -> "Repetición · $a/$b"
                SolLanguage.FR, SolLanguage.FR_CA -> "Lecture · $a/$b"
                SolLanguage.DE -> "Wiedergabe · $a/$b"
                SolLanguage.RU -> "Повтор · $a/$b"
                SolLanguage.AR -> "إعادة العرض · $a/$b"
                else -> "${st.statusRunning} · $a/$b"
            }
        }
        RX_REPLAY_PAUSED.matchEntire(s)?.let { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]
            formatPackTemplate(rawLang, "回放已暂停 · %s/%s", a, b)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Replay Paused · $a/$b"
                SolLanguage.JA -> "再生一時停止 · $a/$b"
                SolLanguage.KO -> "재생 일시정지 · $a/$b"
                SolLanguage.ES, SolLanguage.ES_419 -> "Repetición pausada · $a/$b"
                SolLanguage.FR, SolLanguage.FR_CA -> "Lecture en pause · $a/$b"
                SolLanguage.DE -> "Wiedergabe pausiert · $a/$b"
                SolLanguage.RU -> "Повтор на паузе · $a/$b"
                SolLanguage.AR -> "إعادة العرض متوقفة · $a/$b"
                else -> "${packWord(rawLang, "已暂停", st.statusStopped)} · $a/$b"
            }
        }
        RX_REPLAY_DONE.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "回放完成 · %s 步全览", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Replay Done · $n steps"
                SolLanguage.JA -> "再生完了 · 全${n}ステップ"
                SolLanguage.KO -> "재생 완료 · 총 ${n}단계"
                SolLanguage.ES, SolLanguage.ES_419 -> "Repetición completa · $n pasos"
                SolLanguage.FR, SolLanguage.FR_CA -> "Lecture terminée · $n étapes"
                SolLanguage.DE -> "Wiedergabe fertig · $n Schritte"
                SolLanguage.RU -> "Повтор завершён · шагов: $n"
                SolLanguage.AR -> "اكتملت إعادة العرض · $n خطوات"
                else -> "${st.statusDone} · ${localizedStep(rawLang, n, st)}"
            }
        }
        RX_SAVINGS_COUNT.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "省流直达 %s 次", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Saved ${n}×"
                SolLanguage.JA -> "${n}回節約"
                SolLanguage.KO -> "${n}회 절약"
                SolLanguage.ES, SolLanguage.ES_419 -> "Ahorrado ${n}×"
                SolLanguage.FR, SolLanguage.FR_CA -> "Économisé ${n}×"
                SolLanguage.DE -> "${n}× gespart"
                SolLanguage.RU -> "Сэкономлено: $n"
                SolLanguage.AR -> "توفير ${n}×"
                else -> "${st.otaAcceleratedPrefix} ${n}×"
            }
        }
        RX_OTA_DOWNLOADING_PCT.matchEntire(s)?.let { m ->
            val pct = m.groupValues[1]
            formatPackTemplate(rawLang, "高速下载中 %s%%", pct)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Downloading $pct%"
                SolLanguage.JA -> "ダウンロード中 $pct%"
                SolLanguage.KO -> "다운로드 중 $pct%"
                SolLanguage.ES, SolLanguage.ES_419 -> "Descargando $pct%"
                SolLanguage.FR, SolLanguage.FR_CA -> "Téléchargement $pct%"
                SolLanguage.DE -> "Lädt herunter $pct%"
                SolLanguage.RU -> "Загрузка $pct%"
                SolLanguage.AR -> "جارٍ التنزيل $pct%"
                else -> "${st.otaDownloadingBtn.trimEnd('…', '.')} $pct%"
            }
        }
        RX_OTA_ETA_SEC.matchEntire(s)?.let { m ->
            val sec = m.groupValues[1]
            formatPackTemplate(rawLang, "预计剩余 %s 秒", sec)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "~${sec}s remaining"
                SolLanguage.JA -> "残り約 ${sec}秒"
                SolLanguage.KO -> "약 ${sec}초 남음"
                SolLanguage.ES, SolLanguage.ES_419 -> "Quedan ~${sec}s"
                SolLanguage.FR, SolLanguage.FR_CA -> "~${sec}s restantes"
                SolLanguage.DE -> "Noch ca. ${sec}s"
                SolLanguage.RU -> "Осталось ~${sec} с"
                SolLanguage.AR -> "المتبقي ~${sec} ث"
                else -> "~${sec}s"
            }
        }
        RX_OTA_ETA_MIN.matchEntire(s)?.let { m ->
            val min = m.groupValues[1]; val sec = m.groupValues[2]
            formatPackTemplate(rawLang, "预计剩余 %s 分 %s 秒", min, sec)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "~${min}m ${sec}s remaining"
                SolLanguage.JA -> "残り約 ${min}分${sec}秒"
                SolLanguage.KO -> "약 ${min}분 ${sec}초 남음"
                SolLanguage.ES, SolLanguage.ES_419 -> "Quedan ~${min}m ${sec}s"
                SolLanguage.FR, SolLanguage.FR_CA -> "~${min}m ${sec}s restantes"
                SolLanguage.DE -> "Noch ca. ${min}m ${sec}s"
                SolLanguage.RU -> "Осталось ~${min}м ${sec}с"
                SolLanguage.AR -> "المتبقي ~${min}د ${sec}ث"
                else -> "~${min}${packWord(rawLang, "分", "m")} ${sec}s"
            }
        }
        RX_OTA_ETA_HR.matchEntire(s)?.let { m ->
            val hr = m.groupValues[1]
            formatPackTemplate(rawLang, "预计剩余 %s 小时+", hr)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "~${hr}h+ remaining"
                SolLanguage.JA -> "残り約 ${hr}時間+"
                SolLanguage.KO -> "약 ${hr}시간+ 남음"
                SolLanguage.ES, SolLanguage.ES_419 -> "Quedan ~${hr}h+"
                SolLanguage.FR, SolLanguage.FR_CA -> "~${hr}h+ restantes"
                SolLanguage.DE -> "Noch ca. ${hr}h+"
                SolLanguage.RU -> "Осталось ~${hr}ч+"
                SolLanguage.AR -> "المتبقي ~${hr} س+"
                else -> "~${hr}${packWord(rawLang, "时", "h")}+"
            }
        }
        RX_SCREEN_COUNT.matchEntire(s)?.let { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]
            formatPackTemplate(rawLang, "%s / %s 屏", a, b)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$a / $b Screens"
                SolLanguage.JA -> "$a / $b 画面"
                SolLanguage.KO -> "$a / $b 화면"
                SolLanguage.ES, SolLanguage.ES_419 -> "$a / $b Pantallas"
                SolLanguage.FR, SolLanguage.FR_CA -> "$a / $b Écrans"
                SolLanguage.DE -> "$a / $b Displays"
                SolLanguage.RU -> "$a / $b экранов"
                SolLanguage.AR -> "$a / $b شاشات"
                else -> "$a / $b ${packWord(rawLang, "屏", st.virtualScreenActiveChip)}"
            }
        }
        RX_DISPLAY_SLOT.matchEntire(s)?.let { m ->
            val title = m.groupValues[1]; val n = m.groupValues[2]
            formatPackTemplate(rawLang, "%s · %s号屏", title, n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$title · #$n"
                SolLanguage.JA -> "$title · 画面#$n"
                SolLanguage.KO -> "$title · 화면#$n"
                SolLanguage.AR -> "$title · شاشة $n"
                else -> "$title · ${packWord(rawLang, "屏", "#")}#$n"
            }
        }
        RX_TOOLS_COUNT.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "已连接 · %s 工具", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Connected · $n Tools"
                SolLanguage.JA -> "接続済 · ${n}ツール"
                SolLanguage.KO -> "연결됨 · 도구 ${n}개"
                SolLanguage.ES, SolLanguage.ES_419 -> "Conectado · $n herramientas"
                SolLanguage.FR, SolLanguage.FR_CA -> "Connecté · $n outils"
                SolLanguage.DE -> "Verbunden · $n Tools"
                SolLanguage.RU -> "Подключено · $n инстр."
                SolLanguage.AR -> "متصل · $n أدوات"
                else -> "${packWord(rawLang, "已连接", st.grantedLabel)} · $n ${packWord(rawLang, "手机工具", "")}".trim()
            }
        }
        RX_GKD_SKIPS.matchEntire(s)?.let { m ->
            val today = m.groupValues[1]; val total = m.groupValues[2]
            formatPackTemplate(rawLang, "已开启 · 今日跳过 %s 次 / 累计 %s 次 · 支持导入 GKD 订阅", today, total)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "On · Skipped $today today / $total total · GKD subscriptions supported"
                SolLanguage.JA -> "オン · 今日 ${today}回 / 累計 ${total}回スキップ"
                SolLanguage.KO -> "켜짐 · 오늘 ${today}회 / 누적 ${total}회 건너뜀"
                SolLanguage.ES, SolLanguage.ES_419 -> "Activo · Hoy $today / Total $total anuncios omitidos"
                SolLanguage.FR, SolLanguage.FR_CA -> "Activé · $today aujourd'hui / $total au total"
                SolLanguage.DE -> "Ein · Heute $today / Gesamt $total übersprungen"
                SolLanguage.RU -> "Вкл · Сегодня $today / Всего $total"
                SolLanguage.AR -> "مفعّل · تخطي $today اليوم / $total إجمالاً"
                else -> "${packWord(rawLang, "已开启", st.grantedLabel)} · $today / $total"
            }
        }
        RX_ARCHIVE_REPORTS.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "已永久归档 %s 份任务报告 · 支持 Markdown / HTML 导出", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n archived reports · Markdown / HTML export supported"
                SolLanguage.JA -> "${n}件のレポートを保存済 · Markdown / HTML 出力対応"
                SolLanguage.KO -> "${n}개 보고서 보관됨 · Markdown / HTML 내보내기 지원"
                SolLanguage.ES, SolLanguage.ES_419 -> "$n informes archivados · Exportación Markdown / HTML"
                SolLanguage.FR, SolLanguage.FR_CA -> "$n rapports archivés · Export Markdown / HTML"
                SolLanguage.DE -> "$n Berichte archiviert · Markdown / HTML Export"
                SolLanguage.RU -> "Сохранено отчётов: $n · Экспорт Markdown / HTML"
                SolLanguage.AR -> "تم حفظ $n تقارير · يدعم تصدير Markdown / HTML"
                else -> "$n ${st.taskReport} · Markdown / HTML"
            }
        }
        RX_ENABLED_ROUTINES_SUB.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "已启用 %s 条自动化例程 · 到点静默执行并汇总推送", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n active routines · Runs silently on schedule with summaries"
                SolLanguage.JA -> "${n}件の自動化ルーチン有効 · 定時実行して要約通知"
                SolLanguage.KO -> "${n}개 자동화 루틴 활성 · 정시 실행 후 요약 알림"
                SolLanguage.ES, SolLanguage.ES_419 -> "$n rutinas activas · Ejecución programada automática"
                SolLanguage.FR, SolLanguage.FR_CA -> "$n routines actives · Exécution planifiée automatique"
                SolLanguage.DE -> "$n Routinen aktiv · Geplante Ausführung mit Bericht"
                SolLanguage.RU -> "Активно сценариев: $n · Автозапуск по расписанию"
                SolLanguage.AR -> "$n مهام مجدولة نشطة · تنفيذ تلقائي مع ملخص"
                else -> "$n ${st.scheduledTasks} · ${packWord(rawLang, "已开启", st.statusRunning)}"
            }
        }
        RX_ONBOARDING_REM.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "开启以上推荐权限可解锁完整语音与跨应用自动化（还差 %s 项）", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Enable the recommended permissions above ($n remaining) for full voice & automation."
                SolLanguage.JA -> "上記の推奨権限を有効にするとフル機能が利用できます（残り${n}件）"
                SolLanguage.KO -> "위 추천 권한을 허용하면 전체 기능을 사용할 수 있습니다 (${n}개 남음)"
                SolLanguage.ES, SolLanguage.ES_419 -> "Activa los permisos recomendados arriba ($n restantes) para funciones completas."
                SolLanguage.FR, SolLanguage.FR_CA -> "Activez les permissions recommandées ci-dessus ($n restantes)."
                SolLanguage.DE -> "Aktiviere die empfohlenen Berechtigungen oben (noch $n)."
                SolLanguage.RU -> "Включите рекомендуемые права выше (осталось $n)."
                SolLanguage.AR -> "فعّل الأذونات الموصى بها أعلاه (متبقي $n) للحصول على جميع الميزات."
                else -> "${st.permissionsTitle} ($n)"
            }
        }
        RX_PET_TAIL.matchEntire(s)?.let { m ->
            val name = m.groupValues[1]; val pts = m.groupValues[2]
            formatPackTemplate(rawLang, "%s轻晃光尾回应了你，默契值 +%s ✦", name, pts)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$name wags happily! Affinity +$pts ✦"
                SolLanguage.JA -> "${name}が尻尾を振って喜んだよ！親密度 +$pts ✦"
                SolLanguage.KO -> "${name}가 꼬리를 흔들며 반겼어요! 친밀도 +$pts ✦"
                SolLanguage.ES, SolLanguage.ES_419 -> "¡$name movió su cola feliz! Afinidad +$pts ✦"
                SolLanguage.FR, SolLanguage.FR_CA -> "$name remue sa queue avec joie ! Affinité +$pts ✦"
                SolLanguage.DE -> "$name wedelt fröhlich! Zuneigung +$pts ✦"
                SolLanguage.RU -> "$name радостно виляет хвостом! Связь +$pts ✦"
                SolLanguage.AR -> "يهز $name ذيله بسعادة! الألفة +$pts ✦"
                else -> "$name +$pts ✦"
            }
        }
        RX_PET_ENCOURAGE.matchEntire(s)?.let { m ->
            val name = m.groupValues[1]
            formatPackTemplate(rawLang, "收到你的鼓励，%s随时准备投入下一项任务", name)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Thanks! $name is ready for the next task ✦"
                SolLanguage.JA -> "応援ありがとう！${name}は次のタスク準備OK ✦"
                SolLanguage.KO -> "응원 고마워요! ${name}는 다음 작업 준비 완료 ✦"
                SolLanguage.ES, SolLanguage.ES_419 -> "¡Gracias! $name está listo para la siguiente tarea ✦"
                SolLanguage.FR, SolLanguage.FR_CA -> "Merci ! $name est prêt pour la suite ✦"
                SolLanguage.DE -> "Danke! $name ist bereit für die nächste Aufgabe ✦"
                SolLanguage.RU -> "Спасибо! $name готов к следующей задаче ✦"
                SolLanguage.AR -> "شكراً لتشجيعك! $name جاهز للمهمة التالية ✦"
                else -> "$name · ${st.taskReadyPill.trimEnd('›', ' ')} ✦"
            }
        }
        RX_PET_FULL.matchEntire(s)?.let { m ->
            val name = m.groupValues[1]
            formatPackTemplate(rawLang, "状态满格！今天有什么想交给%s分担的？", name)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Full energy! What can $name help with today?"
                SolLanguage.JA -> "元気満タン！今日は${name}に何を任せる？"
                SolLanguage.KO -> "컨디션 최고! 오늘 ${name}에게 무엇을 맡길까요?"
                SolLanguage.ES, SolLanguage.ES_419 -> "¡A tope! ¿En qué puede ayudarte $name hoy?"
                SolLanguage.FR, SolLanguage.FR_CA -> "Plein d'énergie ! Que veux-tu confier à $name ?"
                SolLanguage.DE -> "Volle Energie! Wobei soll $name heute helfen?"
                SolLanguage.RU -> "Полон сил! Чем $name может помочь сегодня?"
                SolLanguage.AR -> "طاقة كاملة! كيف يمكن لـ $name مساعدتك اليوم؟"
                else -> "$name · ${gc.homeTitleTask}"
            }
        }
        RX_PET_COMFORT.matchEntire(s)?.let { m ->
            val name = m.groupValues[1]
            formatPackTemplate(rawLang, "好舒服～%s的能量环正柔和亮起 ✦", name)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "So cozy~ $name's halo glows warmly ✦"
                SolLanguage.JA -> "気持ちいい〜 ${name}の光リングが輝いてる ✦"
                SolLanguage.KO -> "기분 좋아요~ ${name}의 에너지 링이 빛나요 ✦"
                SolLanguage.ES, SolLanguage.ES_419 -> "¡Qué gusto~ El halo de $name brilla suave ✦"
                SolLanguage.FR, SolLanguage.FR_CA -> "Si agréable~ L'aura de $name brille ✦"
                SolLanguage.DE -> "So gemütlich~ Der Ring von $name leuchtet ✦"
                SolLanguage.RU -> "Как приятно~ Кольцо $name мягко сияет ✦"
                SolLanguage.AR -> "شعور رائع~ هالة $name تتوهج بنعومة ✦"
                else -> "$name ✦"
            }
        }
        RX_PET_FEED.matchEntire(s)?.let { m ->
            val name = m.groupValues[1]; val pct = m.groupValues[2]
            formatPackTemplate(rawLang, "%s吸收了星尘能量，活力值充能至 %s%% ✦", name, pct)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$name recharged with stardust · Energy ${pct}% ✦"
                SolLanguage.JA -> "${name}が星屑を吸収！元気 ${pct}% ✦"
                SolLanguage.KO -> "${name}가 별빛 간식을 먹었어요! 활력 ${pct}% ✦"
                SolLanguage.ES, SolLanguage.ES_419 -> "$name absorbió polvo estelar · Energía ${pct}% ✦"
                SolLanguage.FR, SolLanguage.FR_CA -> "$name a fait le plein d'étoiles · Énergie ${pct}% ✦"
                SolLanguage.DE -> "$name tankt Sternenstaub · Energie ${pct}% ✦"
                SolLanguage.RU -> "$name зарядился звёздной пылью · ${pct}% ✦"
                SolLanguage.AR -> "امتص $name طاقة النجوم · الحيوية ${pct}% ✦"
                else -> "$name · ${pct}% ✦"
            }
        }
        RX_PET_WATER_GOAL.matchEntire(s)?.let { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]; val name = m.groupValues[3]
            formatPackTemplate(rawLang, "今日喝水 %s/%s 杯达标，%s为你庆祝 ✦", a, b, name)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Daily water goal $a/$b reached! $name celebrates ✦"
                SolLanguage.JA -> "今日の水分補給 $a/$b 達成！${name}もお祝い ✦"
                SolLanguage.KO -> "오늘 물 $a/${b}잔 달성! ${name}가 축하해요 ✦"
                SolLanguage.AR -> "أنجزت $a/$b أكواب ماء اليوم! $name يحتفل بك ✦"
                else -> "$name · $a/$b · ${st.statusDone} ✦"
            }
        }
        RX_PET_WATER_EXTRA.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "第 %s 杯水记录完成，水分充足 ✦", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Cup #$n logged · Well hydrated ✦"
                SolLanguage.JA -> "${n}杯目の水分補給を記録 ✦"
                SolLanguage.KO -> "${n}번째 물 기록 완료 ✦"
                SolLanguage.AR -> "تم تسجيل كوب الماء رقم $n ✦"
                else -> "#$n · ${st.statusDone} ✦"
            }
        }
        RX_PET_WATER_CUP.matchEntire(s)?.let { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]
            formatPackTemplate(rawLang, "今日第 %s/%s 杯水打卡完成，继续保持 ✦", a, b)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Water cup $a/$b logged · Keep it up ✦"
                SolLanguage.JA -> "今日の水分補給 $a/$b 記録完了 ✦"
                SolLanguage.KO -> "오늘 물 $a/${b}잔 체크 완료 ✦"
                SolLanguage.AR -> "تم تسجيل الكوب $a/$b اليوم ✦"
                else -> "$a/$b · ${st.statusDone} ✦"
            }
        }
        RX_PET_WATER_PROG.matchEntire(s)?.let { m ->
            val a = m.groupValues[1]; val b = m.groupValues[2]; val pct = m.groupValues[3]
            formatPackTemplate(rawLang, "补水进度 %s/%s，活力值 %s%% ✦", a, b, pct)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Hydration $a/$b · Energy ${pct}% ✦"
                SolLanguage.JA -> "水分 $a/$b · 元気 ${pct}% ✦"
                SolLanguage.KO -> "수분 $a/$b · 활력 ${pct}% ✦"
                SolLanguage.AR -> "الماء $a/$b · الطاقة ${pct}% ✦"
                else -> "$a/$b · ${pct}% ✦"
            }
        }
        RX_INSTALLED_PLAZA.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "已装 %s 个", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "$n Installed"
                SolLanguage.JA -> "${n}件導入済"
                SolLanguage.KO -> "${n}개 설치됨"
                SolLanguage.ES, SolLanguage.ES_419 -> "$n Instalados"
                SolLanguage.FR, SolLanguage.FR_CA -> "$n Installés"
                SolLanguage.DE -> "$n Installiert"
                SolLanguage.RU -> "Установлено: $n"
                SolLanguage.AR -> "$n مثبّت"
                else -> "$n ${packWord(rawLang, "已安装", st.statusDone)}"
            }
        }
        RX_SCREEN_INDEX.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "%s号屏", n)?.let { return it }
            if (isTradZh) return null
            return when (rawLang) {
                SolLanguage.EN -> "Screen #$n"
                SolLanguage.JA -> "画面 #$n"
                SolLanguage.KO -> "화면 #$n"
                SolLanguage.ES, SolLanguage.ES_419 -> "Pantalla #$n"
                SolLanguage.FR, SolLanguage.FR_CA -> "Écran #$n"
                SolLanguage.DE -> "Display #$n"
                SolLanguage.RU -> "Экран #$n"
                SolLanguage.AR -> "شاشة #$n"
                else -> "${packWord(rawLang, "屏", st.virtualScreenActiveChip)} #$n"
            }
        }
        RX_MULTI_SCREEN_PILL.matchEntire(s)?.let { m ->
            val n = m.groupValues[1]
            formatPackTemplate(rawLang, "多虚拟屏 · %s 屏", n)?.let { return it }
            if (isTradZh) return null
            val prefix = if (rawLang == SolLanguage.EN) "Multi-Screen" else packWord(rawLang, "多屏总览", packWord(rawLang, "虚拟屏", st.virtualScreenActiveChip))
            return "$prefix · $n"
        }
        return null
    }
}

@Composable
fun solTr(zh: String, en: String = ""): String {
    val lang = LocalSolLanguage.current
    if (lang == SolLanguage.ZH_CN) return zh
    val strings = LocalSolStrings.current
    return SolZeroBlindspotLocalizer.tr(lang, zh, en, strings)
}
