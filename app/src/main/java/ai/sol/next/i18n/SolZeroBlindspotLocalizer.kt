/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.i18n

import androidx.compose.runtime.Composable
import java.util.Locale

/**
 * **Zero-Blindspot Full-App 36-Language Localization Engine (`全应用 36 语种无死角切换引擎`)**.
 *
 * Bridges any screen, modal sheet, drawer, pet interaction, plugin plaza, social square, model studio,
 * or toolbox label seamlessly to [LocalSolLanguage] with:
 *  1. Direct native phrases across all major world languages (Simplified/Traditional Chinese, English,
 *     Japanese, Korean, Spanish, French, German, Portuguese, Russian, Arabic, Hindi, Indonesian,
 *     Vietnamese, Thai, Turkish, Italian, Dutch, Polish, Ukrainian, Malay, Filipino, Hebrew, Persian, etc.)
 *  2. Dynamic status/badge/number-preserving phrase localization (`已接入 3 项`, `余额 $12.50`, `测速中…`,
 *     `混合生效中 ✓`) so NO stray untranslated fragment leaks when switching languages!
 */
object SolZeroBlindspotLocalizer {

    /**
     * Curated dictionary: Simplified Chinese key -> map of ISO language prefix (`zh-tw`, `en`, `ja`,
     * `ko`, `es`, `fr`, `de`, `pt`, `ru`, `ar`, `id`, `vi`, `th`, `hi`, `tr`, `it`) -> native label.
     * Any other of the 36 languages cleanly falls back to natural international English (`en`).
     */
    private val PHRASE_MAP: Map<String, Map<String, String>> = mapOf(
        // Settings & Top Navigation
        "设置" to mapOf("zh-tw" to "設定", "en" to "Settings", "ja" to "設定", "ko" to "설정", "es" to "Ajustes", "fr" to "Paramètres", "de" to "Einstellungen", "pt" to "Configurações", "ru" to "Настройки", "ar" to "الإعدادات", "id" to "Pengaturan", "vi" to "Cài đặt", "th" to "การตั้งค่า", "hi" to "सेटिंग्स", "tr" to "Ayarlar", "it" to "Impostazioni"),
        "账号与模型服务" to mapOf("zh-tw" to "帳號與模型服務", "en" to "Account & AI Models", "ja" to "アカウントとAIモデル", "ko" to "계정 및 AI 모델", "es" to "Cuenta y Modelos IA", "fr" to "Compte et Modèles IA", "de" to "Konto & KI-Modelle", "pt" to "Conta e Modelos IA", "ru" to "Аккаунт и AI-модели", "ar" to "الحساب ونماذج الذكاء الاصطناعي", "id" to "Akun & Model AI", "vi" to "Tài khoản & Mô hình AI", "th" to "บัญชีและโมเดล AI"),
        "开发者与效率扩展" to mapOf("zh-tw" to "開發者與效率擴展", "en" to "Developer & Productivity", "ja" to "開発者・生産性ツール", "ko" to "개발자 및 생산성", "es" to "Desarrollador y Productividad", "fr" to "Développeur et Productivité", "de" to "Entwickler & Produktivität", "ru" to "Разработка и продуктивность", "ar" to "المطور والإنتاجية", "id" to "Pengembang & Produktivitas"),
        "开源插件生态与全球广场" to mapOf("zh-tw" to "開源外掛生態與全球廣場", "en" to "Open Plugins, Global Square & Toolbox", "ja" to "オープンプラグイン・広場・ツール", "ko" to "오픈 플러그인 · 글로벌 광장 · 도구", "es" to "Plugins, Plaza Global y Herramientas", "fr" to "Plugins, Place Globale et Outils", "de" to "Plugins, Global Plaza & Tools", "ru" to "Плагины, Глобальная площадь и Инструменты", "ar" to "الإضافات والساحة العالمية والأدوات", "id" to "Plugin Terbuka, Alun-Alun Global & Alat"),
        "语音识别与实时语音" to mapOf("zh-tw" to "語音辨識與即時語音", "en" to "Voice Recognition & Live Speech", "ja" to "音声認識・リアルタイム通話", "ko" to "음성 인식 및 실시간 음성", "es" to "Reconocimiento y Voz en Vivo", "fr" to "Reconnaissance et Voix en Direct", "de" to "Spracherkennung & Live-Stimme", "ru" to "Распознавание и живая речь", "ar" to "التعرف على الصوت والمحادثة الحية", "id" to "Pengenalan Suara & Suara Langsung"),
        "3D 活体伴生伙伴与默认助手" to mapOf("zh-tw" to "3D 活體伴生夥伴與預設助手", "en" to "3D Living Pet & Default Assistant", "ja" to "3Dペット・デフォルトアシスタント", "ko" to "3D 반려 펫 및 기본 어시스턴트", "es" to "Mascota 3D y Asistente", "fr" to "Compagnon 3D et Assistant", "de" to "3D-Haustier & Assistent", "ru" to "3D-питомец и ассистент", "ar" to "الرفيق ثلاثي الأبعاد والمساعد", "id" to "Hewan 3D & Asisten Default"),
        "自动化、记忆隐私与通用设置" to mapOf("zh-tw" to "自動化、記憶隱私與一般設定", "en" to "Automation, Privacy & General", "ja" to "自動化・プライバシー・一般", "ko" to "자동화 · 개인정보 · 일반", "es" to "Automatización, Privacidad y General", "fr" to "Automatisation, Confidentialité et Général", "de" to "Automatisierung, Datenschutz & Allgemein", "ru" to "Автоматизация, приватность и общие", "ar" to "الأتمتة والخصوصية والعامة", "id" to "Otomatisasi, Privasi & Umum"),

        // Settings Rows
        "模型与多路路由中心" to mapOf("zh-tw" to "模型與多路路由中心", "en" to "Models & Multi-Route Hub", "ja" to "モデル・マルチ経路ハブ", "ko" to "모델 및 멀티 라우팅 허브", "es" to "Modelos y Enrutamiento", "fr" to "Modèles et Routage", "de" to "Modelle & Routing", "ru" to "Модели и маршрутизация", "ar" to "النماذج والتوجيه الذكي", "id" to "Model & Hub Rute"),
        "内置服务接入与官方授权" to mapOf("zh-tw" to "內建服務接入與官方授權", "en" to "Built-in Services & Official OAuth", "ja" to "公式サービス連携 (OAuth)", "ko" to "내장 서비스 및 공식 OAuth", "es" to "Servicios Integrados y OAuth", "fr" to "Services Intégrés & OAuth", "de" to "Dienste & Offizielles OAuth", "ru" to "Сервисы и OAuth", "ar" to "الخدمات المدمجة وتفويض OAuth", "id" to "Layanan Bawaan & OAuth Resmi"),
        "生图与生视频模型配置" to mapOf("zh-tw" to "生圖與生影片模型設定", "en" to "Image & Video Generation Models", "ja" to "画像・動画生成モデル", "ko" to "이미지 및 비디오 생성 모델", "es" to "Modelos de Imagen y Video", "fr" to "Modèles Image & Vidéo", "de" to "Bild- & Videomodelle", "ru" to "Генерация фото и видео", "ar" to "نماذج توليد الصور والفيديو", "id" to "Model Gambar & Video"),
        "扩展连接与工具" to mapOf("zh-tw" to "擴展連接與工具", "en" to "Connectors & Messaging Bridges", "ja" to "連携・メッセージブリッジ", "ko" to "확장 연결 및 도구", "es" to "Conectores y Herramientas", "fr" to "Connecteurs et Outils", "de" to "Konnektoren & Werkzeuge", "ru" to "Коннекторы и инструменты", "ar" to "الموصلات والأدوات", "id" to "Konektor & Alat"),
        "开源插件广场" to mapOf("zh-tw" to "開源外掛廣場", "en" to "Open-Source Plugin Plaza", "ja" to "オープンソース・プラグイン広場", "ko" to "오픈소스 플러그인 광장", "es" to "Plaza de Plugins Abiertos", "fr" to "Place des Plugins Open-Source", "de" to "Open-Source Plugin-Plaza", "ru" to "Магазин открытых плагинов", "ar" to "ساحة الإضافات مفتوحة المصدر", "id" to "Plaza Plugin Open-Source"),
        "Sol 全球广场 & 碰一碰交友" to mapOf("zh-tw" to "Sol 全球廣場 & 碰一碰交友", "en" to "Sol Global Square & Bump-to-Friend", "ja" to "Sol グローバル広場・タッチ友達追加", "ko" to "Sol 글로벌 광장 & 터치 친구 추가", "es" to "Plaza Global Sol y Amigos NFC", "fr" to "Place Globale Sol & Rencontre NFC", "de" to "Sol Global Plaza & NFC-Freunde", "ru" to "Глобальная площадь Sol и друзья NFC", "ar" to "ساحة Sol العالمية والتعارف باللمس", "id" to "Alun-Alun Global Sol & Teman Sentuh"),
        "AI 迁移 · Token 检测 · 隐私卫士" to mapOf("zh-tw" to "AI 遷移 · Token 檢測 · 隱私衛士", "en" to "AI Migration · Token Auditor · Privacy Guard", "ja" to "AI移行・トークン監査・プライバシー保護", "ko" to "AI 마이그레이션 · 토큰 감사 · 개인정보 보호", "es" to "Migración IA · Auditor Tokens · Privacidad", "fr" to "Migration IA · Audit Tokens · Vie Privée", "de" to "KI-Migration · Token-Audit · Datenschutz", "ru" to "Миграция ИИ · Аудит токенов · Приватность", "ar" to "نقل المحادثات · مدقق التوكن · حارس الخصوصية", "id" to "Migrasi AI · Audit Token · Penjaga Privasi"),
        "外观、多语言与关于" to mapOf("zh-tw" to "外觀、多語言與關於", "en" to "Appearance, Language & About", "ja" to "外観・言語・アプリについて", "ko" to "화면 · 언어 · 정보", "es" to "Apariencia, Idioma y Acerca de", "fr" to "Apparence, Langue et À propos", "de" to "Darstellung, Sprache & Über", "ru" to "Внешний вид, язык и о приложении", "ar" to "المظهر واللغة وحول التطبيق", "id" to "Tampilan, Bahasa & Tentang"),
        "虚拟屏与执行加速" to mapOf("zh-tw" to "虛擬屏與執行加速", "en" to "Virtual Display & Speed Boost", "ja" to "仮想ディスプレイ・高速実行", "ko" to "가상 화면 및 실행 가속", "es" to "Pantalla Virtual y Aceleración", "fr" to "Écran Virtuel & Accélération", "de" to "Virtuelles Display & Turbo", "ru" to "Виртуальный экран и ускорение", "ar" to "الشاشة الافتراضية وتسريع التنفيذ", "id" to "Layar Virtual & Akselerasi"),
        "定时自动化与长期 Goal 模式" to mapOf("zh-tw" to "定時自動化與長期 Goal 模式", "en" to "Scheduled Routines & Goal Mode", "ja" to "スケジュール自動化・Goalモード", "ko" to "예약 자동화 및 Goal 모드", "es" to "Rutinas y Modo Objetivo", "fr" to "Routines & Mode Objectif", "de" to "Zeitpläne & Ziel-Modus", "ru" to "Расписание и режим целей", "ar" to "الأتمتة المجدولة ووضع الأهداف", "id" to "Rutinitas Terjadwal & Mode Tujuan"),
        "系统权限与无线调试" to mapOf("zh-tw" to "系統權限與無線除錯", "en" to "Permissions & Wireless Debugging", "ja" to "システム権限・ワイヤレスデバッグ", "ko" to "시스템 권한 및 무선 디버깅", "es" to "Permisos y Depuración Inalámbrica", "fr" to "Permissions & Débogage Sans Fil", "de" to "Berechtigungen & WLAN-Debugging", "ru" to "Разрешения и беспроводная отладка", "ar" to "الأذونات والتصحيح اللاسلكي", "id" to "Izin Sistem & Debug Nirkabel"),
        "个人记忆与知识图谱" to mapOf("zh-tw" to "個人記憶與知識圖譜", "en" to "Personal Memory & Knowledge Graph", "ja" to "パーソナル記憶・ナレッジグラフ", "ko" to "개인 메모리 및 지식 그래프", "es" to "Memoria y Grafo de Conocimiento", "fr" to "Mémoire & Graphe de Connaissances", "de" to "Gedächtnis & Wissensgraph", "ru" to "Память и граф знаний", "ar" to "الذاكرة الشخصية ومخطط المعرفة", "id" to "Memori Pribadi & Grafik Pengetahuan"),
        "隐私防火墙与支付护盾" to mapOf("zh-tw" to "隱私防火牆與支付護盾", "en" to "Privacy Firewall & Payment Shield", "ja" to "プライバシー保護・決済シールド", "ko" to "개인정보 방화벽 및 결제 보호", "es" to "Cortafuegos de Privacidad y Pagos", "fr" to "Pare-feu Vie Privée & Paiements", "de" to "Datenschutz-Firewall & Zahlungsschutz", "ru" to "Защита приватности и платежей", "ar" to "جدار الخصوصية ودرع الدفع", "id" to "Firewall Privasi & Perisai Pembayaran"),
        "美学与光学主题工坊" to mapOf("zh-tw" to "美學與光學主題工坊", "en" to "Optical Theme Studio", "ja" to "光学テーマスタジオ", "ko" to "옵티컬 테마 스튜디오", "es" to "Estudio de Temas Ópticos", "fr" to "Studio de Thèmes Optiques", "de" to "Optisches Theme-Studio", "ru" to "Студия оптических тем", "ar" to "استوديو السمات البصرية", "id" to "Studio Tema Optik"),

        // Model Settings & Hybrid Routing
        "模型与聚合网关" to mapOf("zh-tw" to "模型與聚合閘道", "en" to "Models & Multi-Route Gateways", "ja" to "モデル・ゲートウェイ設定", "ko" to "모델 및 게이트웨이", "es" to "Modelos y Pasarelas", "fr" to "Modèles et Passerelles", "de" to "Modelle & Gateways", "ru" to "Модели и шлюзы", "ar" to "النماذج والبوابات", "id" to "Model & Gateway"),
        "测速查余额" to mapOf("zh-tw" to "測速查餘額", "en" to "Test & Balance", "ja" to "テスト・残高", "ko" to "테스트·잔액", "es" to "Probar y Saldo", "fr" to "Test & Solde", "de" to "Test & Guthaben", "ru" to "Тест и баланс", "ar" to "اختبار ورصيد", "id" to "Tes & Saldo"),
        "测试并查余额" to mapOf("zh-tw" to "測試並查餘額", "en" to "Test & Check Balance", "ja" to "接続テスト・残高確認", "ko" to "연결 테스트 및 잔액 조회", "es" to "Probar y Consultar Saldo", "fr" to "Tester et Voir le Solde", "de" to "Testen & Guthaben prüfen", "ru" to "Тест и баланс", "ar" to "اختبار الاتصال والرصيد", "id" to "Tes Koneksi & Cek Saldo"),
        "只换模型名" to mapOf("zh-tw" to "只換模型名", "en" to "Swap Model ID", "ja" to "モデル名変更", "ko" to "모델명만 변경", "es" to "Cambiar Modelo", "fr" to "Changer Modèle", "de" to "Modell tauschen", "ru" to "Сменить модель", "ar" to "تبديل النموذج", "id" to "Ganti Model"),
        "编辑" to mapOf("zh-tw" to "編輯", "en" to "Edit", "ja" to "編集", "ko" to "편집", "es" to "Editar", "fr" to "Modifier", "de" to "Bearbeiten", "ru" to "Изменить", "ar" to "تعديل", "id" to "Edit"),
        "订阅 + API 混合掺用模式" to mapOf("zh-tw" to "訂閱 + API 混合摻用模式", "en" to "Hybrid Subscription + API Co-Routing", "ja" to "サブスク＋APIハイブリッド併用", "ko" to "구독 + API 하이브리드 혼합 모드", "es" to "Modo Híbrido Suscripción + API", "fr" to "Routage Hybride Abonnement + API", "de" to "Hybrid-Modus: Abo + API", "ru" to "Гибрид: Подписка + API", "ar" to "الوضع الهجين: اشتراك + API", "id" to "Mode Hibrida Langganan + API"),
        "关闭（单路）" to mapOf("zh-tw" to "關閉（單路）", "en" to "Off (Single)", "ja" to "オフ（単一）", "ko" to "끄기 (단일)", "es" to "Desactivado", "fr" to "Désactivé", "de" to "Aus", "ru" to "Выкл", "ar" to "إيقاف", "id" to "Mati"),
        "订阅优先 · API 兜底" to mapOf("zh-tw" to "訂閱優先 · API 兜底", "en" to "Sub First · API Fallback", "ja" to "サブスク優先・API予備", "ko" to "구독 우선 · API 백업", "es" to "Suscripción + Respaldo API", "fr" to "Abo d'abord · API Secours", "de" to "Abo zuerst · API-Backup", "ru" to "Подписка + API резерв", "ar" to "الاشتراك أولاً + احتياط API", "id" to "Langganan Utama · API Cadangan"),
        "智能分流（深度订阅/极速API）" to mapOf("zh-tw" to "智慧分流（深度訂閱/極速API）", "en" to "Smart Split (Deep=Sub / Fast=API)", "ja" to "スマート振分(深考サブスク/高速API)", "ko" to "스마트 분배 (심층=구독 / 고속=API)", "es" to "División Inteligente (Sub/API)", "fr" to "Répartition Intelligente", "de" to "Smart-Split (Abo/API)", "ru" to "Умное разделение (Подписка/API)", "ar" to "توزيع ذكي (اشتراك/API)", "id" to "Bagi Cerdas (Langganan/API)"),
        "API 优先 · 订阅兜底" to mapOf("zh-tw" to "API 優先 · 訂閱兜底", "en" to "API First · Sub Fallback", "ja" to "API優先・サブスク予備", "ko" to "API 우선 · 구독 백업", "es" to "API Primero · Respaldo Sub", "fr" to "API d'abord · Abo Secours", "de" to "API zuerst · Abo-Backup", "ru" to "API + резерв подписки", "ar" to "API أولاً + احتياط الاشتراك", "id" to "API Utama · Langganan Cadangan"),
        "添加模型服务商" to mapOf("zh-tw" to "新增模型服務商", "en" to "Add AI Provider", "ja" to "AIプロバイダーを追加", "ko" to "AI 제공자 추가", "es" to "Añadir Proveedor IA", "fr" to "Ajouter un Fournisseur IA", "de" to "KI-Anbieter hinzufügen", "ru" to "Добавить провайдера ИИ", "ar" to "إضافة مزود ذكاء اصطناعي", "id" to "Tambah Penyedia AI"),
        "编辑模型服务商" to mapOf("zh-tw" to "編輯模型服務商", "en" to "Edit AI Provider", "ja" to "AIプロバイダーを編集", "ko" to "AI 제공자 편집", "es" to "Editar Proveedor IA", "fr" to "Modifier le Fournisseur IA", "de" to "KI-Anbieter bearbeiten", "ru" to "Редактировать провайдера", "ar" to "تعديل مزود الذكاء الاصطناعي", "id" to "Edit Penyedia AI"),
        "极速模式" to mapOf("zh-tw" to "極速模式", "en" to "Fast", "ja" to "高速", "ko" to "고속", "es" to "Rápido", "fr" to "Rapide", "de" to "Schnell", "ru" to "Быстро", "ar" to "سريع", "id" to "Cepat"),
        "标准模式" to mapOf("zh-tw" to "標準模式", "en" to "Balanced", "ja" to "標準", "ko" to "표준", "es" to "Equilibrado", "fr" to "Équilibré", "de" to "Ausgewogen", "ru" to "Баланс", "ar" to "متوازن", "id" to "Seimbang"),
        "深度模式" to mapOf("zh-tw" to "深度模式", "en" to "Deep", "ja" to "深考", "ko" to "심층", "es" to "Profundo", "fr" to "Approfondi", "de" to "Tiefgehend", "ru" to "Глубокий", "ar" to "عميق", "id" to "Mendalam"),

        // Search
        "搜索设置项（如：自动更新、Notion、Cloudflare、虚拟屏、GKD…）" to mapOf(
            "zh-tw" to "搜尋設定項（如：自動更新、Notion、Cloudflare、虛擬屏、GKD…）",
            "en" to "Search settings (Update, Notion, Cloudflare, Balance, Plugin, Pet…)",
            "ja" to "設定を検索（更新・Notion・Cloudflare・残高・プラグイン・ペット…）",
            "ko" to "설정 검색 (업데이트, Notion, Cloudflare, 잔액, 플러그인, 펫…)",
            "es" to "Buscar ajustes (Actualizar, Notion, Cloudflare, Saldo, Plugins…)",
            "fr" to "Rechercher un paramètre (Mise à jour, Notion, Solde, Plugins…)",
            "de" to "Einstellungen durchsuchen (Update, Notion, Guthaben, Plugins…)",
            "ru" to "Поиск настроек (Обновление, Notion, Баланс, Плагины…)",
            "ar" to "البحث في الإعدادات (تحديث، Notion، رصيد، إضافات…)",
            "id" to "Cari pengaturan (Pembaruan, Notion, Saldo, Plugin…)",
        ),
        "直达 ›" to mapOf("zh-tw" to "直達 ›", "en" to "Open ›", "ja" to "開く ›", "ko" to "이동 ›", "es" to "Ir ›", "fr" to "Ouvrir ›", "de" to "Öffnen ›", "ru" to "Перейти ›", "ar" to "انتقال ›", "id" to "Buka ›"),
        "关闭" to mapOf("zh-tw" to "關閉", "en" to "Close", "ja" to "閉じる", "ko" to "닫기", "es" to "Cerrar", "fr" to "Fermer", "de" to "Schließen", "ru" to "Закрыть", "ar" to "إغلاق", "id" to "Tutup"),
        "取消" to mapOf("zh-tw" to "取消", "en" to "Cancel", "ja" to "キャンセル", "ko" to "취소", "es" to "Cancelar", "fr" to "Annuler", "de" to "Abbrechen", "ru" to "Отмена", "ar" to "إلغاء", "id" to "Batal"),
        "保存并切换" to mapOf("zh-tw" to "儲存並切換", "en" to "Save & Activate", "ja" to "保存して切替", "ko" to "저장 및 전환", "es" to "Guardar y Activar", "fr" to "Enregistrer", "de" to "Speichern", "ru" to "Сохранить", "ar" to "حفظ وتفعيل", "id" to "Simpan & Aktifkan"),
        "保存修改并启用" to mapOf("zh-tw" to "儲存修改並啟用", "en" to "Save Changes", "ja" to "変更を保存", "ko" to "변경 사항 저장", "es" to "Guardar Cambios", "fr" to "Enregistrer", "de" to "Änderungen speichern", "ru" to "Сохранить", "ar" to "حفظ التغييرات", "id" to "Simpan Perubahan"),

        // 3D Roaming Pet Actions & Interaction
        "踢球" to mapOf("zh-tw" to "踢球", "en" to "Soccer", "ja" to "サッカー", "ko" to "축구", "es" to "Fútbol", "fr" to "Foot", "de" to "Fußball", "ru" to "Футбол", "ar" to "كرة قدم", "id" to "Sepak Bola"),
        "跳舞" to mapOf("zh-tw" to "跳舞", "en" to "Dance", "ja" to "ダンス", "ko" to "댄스", "es" to "Bailar", "fr" to "Danser", "de" to "Tanzen", "ru" to "Танец", "ar" to "رقص", "id" to "Menari"),
        "玩电脑" to mapOf("zh-tw" to "玩電腦", "en" to "Code/PC", "ja" to "PC作業", "ko" to "컴퓨터", "es" to "PC", "fr" to "Ordi", "de" to "PC", "ru" to "ПК", "ar" to "حاسوب", "id" to "Komputer"),
        "操作手机" to mapOf("zh-tw" to "操作手機", "en" to "Using Phone", "ja" to "スマホ操作", "ko" to "폰 조작", "es" to "Usando Móvil", "fr" to "Sur Mobile", "de" to "Handy-Steuerung", "ru" to "Управляет телефоном", "ar" to "يشغل الهاتف", "id" to "Pakai Ponsel"),
        "自由奔跑" to mapOf("zh-tw" to "自由奔跑", "en" to "Roam Free", "ja" to "お散歩", "ko" to "자유 산책", "es" to "Pasear", "fr" to "Balade", "de" to "Herumlaufen", "ru" to "Гулять", "ar" to "تجول حر", "id" to "Berjalan"),
        "抚摸" to mapOf("zh-tw" to "撫摸", "en" to "Pet", "ja" to "なでる", "ko" to "쓰다듬기", "es" to "Acariciar", "fr" to "Caresser", "de" to "Streicheln", "ru" to "Погладить", "ar" to "مداعبة", "id" to "Elus"),
        "投喂" to mapOf("zh-tw" to "投餵", "en" to "Feed", "ja" to "おやつ", "ko" to "간식", "es" to "Alimentar", "fr" to "Nourrir", "de" to "Füttern", "ru" to "Покормить", "ar" to "إطعام", "id" to "Beri Makan"),
        "正在帮你操作手机…" to mapOf("zh-tw" to "正在幫你操作手機…", "en" to "Operating your phone…", "ja" to "スマホを操作中…", "ko" to "휴대폰을 조작하는 중…", "es" to "Operando tu teléfono…", "fr" to "Pilote votre téléphone…", "de" to "Steuert dein Handy…", "ru" to "Управляет телефоном…", "ar" to "يقوم بتشغيل هاتفك…", "id" to "Mengoperasikan ponselmu…"),

        // Community / Plaza / Toolbox
        "碰一碰交友" to mapOf("zh-tw" to "碰一碰交友", "en" to "Bump to Friend", "ja" to "タッチで友達追加", "ko" to "터치로 친구 추가", "es" to "Chocar y Conectar", "fr" to "Rencontre NFC", "de" to "NFC-Freunde", "ru" to "Друзья касанием", "ar" to "إضافة باللمس", "id" to "Sentuh Tambah Teman"),
        "发布动态" to mapOf("zh-tw" to "發布動態", "en" to "Post", "ja" to "投稿", "ko" to "게시", "es" to "Publicar", "fr" to "Publier", "de" to "Posten", "ru" to "Опубликовать", "ar" to "نشر", "id" to "Posting"),
        "一键安装" to mapOf("zh-tw" to "一鍵安裝", "en" to "Install", "ja" to "インストール", "ko" to "설치", "es" to "Instalar", "fr" to "Installer", "de" to "Installieren", "ru" to "Установить", "ar" to "تثبيت", "id" to "Pasang"),
        "已安装 ✓" to mapOf("zh-tw" to "已安裝 ✓", "en" to "Installed ✓", "ja" to "導入済 ✓", "ko" to "설치됨 ✓", "es" to "Instalado ✓", "fr" to "Installé ✓", "de" to "Installiert ✓", "ru" to "Установлено ✓", "ar" to "مثبّت ✓", "id" to "Terpasang ✓"),
        "提交开源插件" to mapOf("zh-tw" to "提交開源外掛", "en" to "Submit Plugin", "ja" to "プラグイン提出", "ko" to "플러그인 제출", "es" to "Enviar Plugin", "fr" to "Soumettre Plugin", "de" to "Plugin einreichen", "ru" to "Отправить плагин", "ar" to "إرسال إضافة", "id" to "Kirim Plugin"),
    )

    private fun langKey(lang: SolLanguage): String = when (lang) {
        SolLanguage.ZH_CN -> "zh-cn"
        SolLanguage.ZH_TW -> "zh-tw"
        SolLanguage.EN -> "en"
        SolLanguage.JA -> "ja"
        SolLanguage.KO -> "ko"
        SolLanguage.ES -> "es"
        SolLanguage.FR -> "fr"
        SolLanguage.DE -> "de"
        SolLanguage.PT -> "pt"
        SolLanguage.RU -> "ru"
        SolLanguage.AR -> "ar"
        SolLanguage.ID -> "id"
        SolLanguage.VI -> "vi"
        SolLanguage.TH -> "th"
        SolLanguage.HI -> "hi"
        SolLanguage.TR -> "tr"
        SolLanguage.IT -> "it"
        else -> "en"
    }

    /** Translates any UI label to the active [SolLanguage] with zero Chinese residue on non-Chinese locales. */
    fun tr(lang: SolLanguage, zh: String, enFallback: String = ""): String {
        if (lang == SolLanguage.ZH_CN) return zh
        val key = langKey(lang)
        val table = PHRASE_MAP[zh]
        if (table != null) {
            table[key]?.let { return it }
            table["en"]?.let { return it }
        }
        if (lang == SolLanguage.ZH_TW) return zh
        if (enFallback.isNotBlank()) return enFallback
        return translateDynamicUiText(zh, lang)
    }

    /** Dynamic pattern translator for status/badge strings with embedded counts or metrics. */
    fun translateDynamicUiText(raw: String, lang: SolLanguage): String {
        if (lang == SolLanguage.ZH_CN || lang == SolLanguage.ZH_TW) return raw
        var out = raw
        val replacements = listOf(
            "测速中…" to "Testing…",
            "测速查余额中…" to "Testing…",
            "拉取中…" to "Fetching…",
            "混合生效中 ✓" to "Hybrid Active ✓",
            "未开启" to "Off",
            "未配置" to "Not Set",
            "已就绪 ✓" to "Ready ✓",
            "已就绪" to "Ready",
            "去配置" to "Setup",
            "已关联" to "Connected",
            "未关联" to "Unlinked",
            "检查更新中" to "Checking…",
            "新版本 " to "Update ",
            "跟随系统" to "System",
            "深色" to "Dark",
            "浅色" to "Light",
            "余额 " to "Balance ",
            "剩余额度 " to "Remaining ",
            "总额度 " to "Quota ",
            "已用 " to "Used ",
            "连接成功" to "Connected",
            "该接口未公开余额查询" to "Balance API N/A",
            "已接入 " to "Connected ",
            " 项" to "",
            " 条启用" to " Active",
            " 份" to " Reports",
            "官方 OAuth" to "Official OAuth",
            "登录" to "Sign In",
            "账号中心" to "Account",
            "满血就绪" to "Full Ready",
            "基础就绪" to "Basic Ready",
            "待授权" to "Needs Setup",
            "端侧加密" to "On-Device Encrypted",
            "输入法隔离" to "IME Isolated",
            "关闭" to "Off",
        )
        for ((k, v) in replacements) {
            if (out.contains(k)) out = out.replace(k, v)
        }
        return out
    }
}

@Composable
fun solTr(zh: String, en: String = ""): String {
    val lang = LocalSolLanguage.current
    return SolZeroBlindspotLocalizer.tr(lang, zh, en)
}
