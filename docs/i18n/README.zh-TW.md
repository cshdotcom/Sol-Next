<div align="center">

<a href="https://chongyangzhang92-hub.github.io/Sol-Next/">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="../media/v030/hero-v030-zh-dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="../media/v030/hero-v030-zh-light.png" />
    <img src="../media/v030/hero-v030-zh-light.png" alt="Sol Next v0.3.0" width="100%" />
  </picture>
</a>

<br/>
<br/>

### 四部虛擬手機在背景做事，主畫面照常用。

Sol Next v0.3.0 是 100% 自主研發、在裝置上執行的行動 AI 作業系統與智慧夥伴。它讀取畫面，操作真正的 App，在最多四部硬體加速的 1080p 獨立虛擬手機間分配工作。你可以用語音改變任務，也能放大子母畫面一起玩遊戲。

**全遊戲通用引擎** · 新遊戲也能依畫布辨識。直向、橫向與遊戲中旋轉都能跟上，最多五指以 120 Hz 操作，左手壓住搖桿時右手仍能放技能。

**全場景極速任務引擎** · 從訊息取出地址、切換地圖、存進行程，40 步工作記憶一路保留線索。輸入後回讀，完成前再核對實際畫面。介面穩定時間目標為 180–260 ms。

App 與登入狀態留在本機，免雲手機月租，模型也可自行選擇。 [四類方案比較](#why)

<br/>

<sub><b>v0.3.0</b> &nbsp;·&nbsp; Android 10–17 &nbsp;·&nbsp; 100% 純自研 &nbsp;·&nbsp; Source-Available License v1.0</sub>

[ARM64 APK](https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.0/Sol-Next-v0.3.0-arm64.apk) · [通用 APK](https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.0/Sol-Next-v0.3.0-universal.apk) · [版本發佈頁](https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.3.0)

<sub>安裝包會在本版公開發佈後開放下載。</sub>

<br/>
<br/>

<sub><a href="README.en.md">English</a> · <a href="README.zh-CN.md">简体中文</a> · <b>繁體中文</b> · <a href="README.ja.md">日本語</a> · <a href="README.ko.md">한국어</a> · <a href="README.es.md">Español</a> · <a href="README.fr.md">Français</a> · <a href="README.de.md">Deutsch</a> · <a href="README.pt.md">Português</a> · <a href="README.it.md">Italiano</a> · <a href="README.ru.md">Русский</a> · <a href="README.ar.md">العربية</a> · <a href="README.hi.md">हिन्दी</a> · <a href="README.id.md">Bahasa Indonesia</a> · <a href="README.vi.md">Tiếng Việt</a> · <a href="README.th.md">ไทย</a> · <a href="README.tr.md">Türkçe</a> · <a href="README.nl.md">Nederlands</a> · <a href="README.pl.md">Polski</a> · <a href="README.ms.md">Bahasa Melayu</a> · <a href="README.uk.md">Українська</a> · <a href="README.sv.md">Svenska</a> · <a href="README.bn.md">বাংলা</a> · <a href="README.ur.md">اردو</a> · <a href="README.fa.md">فارسی</a> · <a href="README.fil.md">Filipino</a></sub>

<br/>
<br/>

| **4×** | **460+** | **1.0×** | **36** | **54+** |
| :---: | :---: | :---: | :---: | :---: |
| 1080p 虛擬螢幕 | 應用程式、閃應用與遊戲 | 模型用量，嚴格不增耗 | 種語言 + RTL | 項離線零流量工具 |

<br/>

[實機演示](#demo) &nbsp;·&nbsp; [為什麼選 Sol Next](#why) &nbsp;·&nbsp; [實機畫面](#screens) &nbsp;·&nbsp; [完整能力](#features) &nbsp;·&nbsp; [Grants](#grants) &nbsp;·&nbsp; [版本發布](#release) &nbsp;·&nbsp; [English](../../README.md)

</div>

<br/>

---

<a name="demo"></a>
## 實機演示

> 全部來自真實手機錄影與實機截圖。沒有加速剪輯，沒有概念渲染圖。

<table>
  <tr>
    <td width="52%" valign="top">
      <a href="https://chongyangzhang92-hub.github.io/Sol-Next/media/demo/sol-next-demo.mp4">
        <img src="../media/demo/sol-next-demo-preview.gif" alt="Sol Next 26.2s 20-step Taobao live run" width="286" />
      </a>
      <h3>26.2 秒，20 步，全程未加速</h3>
      <p><sub>一句話任務：「打開淘寶找個賣 5090 的商家和他講價。」Sol Next 在背景虛擬螢幕開啟淘寶、依條件篩選商品、進入商家客服，並結合標價擬好講價話術；送出訊息與交易前兩次主動停下等待人工確認。含兩次點擊在內，全程 26.2 秒，未加速。</sub></p>
      <p><sub>v0.1.0 · 26.2 s</sub></p>
    </td>
    <td width="48%" valign="top">
      <img src="../media/v030/demo-v030-walkthrough.gif" alt="Sol Next 0.3.0 live walkthrough" width="286" />
      <h3>Sol Next 0.3.0 實機畫面</h3>
      <p><sub>暖櫻首頁與粉色靈狐圖示<br/>· 閃應用工坊一句話生成並執行獨立小應用<br/>· 最多 4 個 1080p 並行虛擬螢幕<br/>· 36 種語言搜尋切換與 RTL 鏡像<br/>· 微信 / 飛書 / Telegram / WhatsApp 四通道連接<br/>· 首頁 UNICEF 入口與 ¥5.00 公益額度中心</sub></p>
    </td>
  </tr>
</table>

<br/>

---

<a name="why"></a>
## 四類方案逐項比較


| 類別 | 一般做法 | Sol Next v0.3.0 |
| --- | --- | --- |
| **純對話雲端 AI** | 提供操作步驟，開 App 和點按仍須自己完成。 | 直接讀屏、點按、跨 App 辦事，也能操控遊戲。 |
| **單螢幕腳本／無障礙 RPA** | 占用主畫面，固定座標遇上網頁或動態遊戲容易失準。 | 四塊背景螢幕可操作原生、Flutter、WebView、小程式和遊戲，畫面停滯時自動恢復。 |
| **付費雲手機** | 要付月租，觸控經網路傳送，帳號工作階段留在遠端。 | App 與登入狀態留在自己的手機，免雲手機月租。 |
| **封閉單模型助手** | 模型與價格由單一供應商決定。 | 可自備金鑰、接私有推理服務或另選公益額度，54+ 項端側工具不耗模型額度。 |



<br/>

---

<a name="screens"></a>
## 實機畫面

<p align="center">
  <img src="../media/v030/showcase-workbench-miniapps.png" alt="Sol Next 0.3.0 Home, Flash Mini-App Studio, and a running mini-app" width="100%" />
</p>
<p align="center"><sub>左：暖櫻首頁與 36 種語言切換 · 中：閃應用工坊 · 右：生成的小應用全螢幕執行。</sub></p>

<p align="center">
  <img src="../media/v030/showcase-game-multiscreen.png" alt="Sol Next 0.3.0 UNICEF entry, 36-language picker, and welfare quota" width="100%" />
</p>
<p align="center"><sub>左：首頁 UNICEF 兒童關懷入口 · 中：36 種語言搜尋與 RTL 鏡像 · 右：¥5.00 公益體驗額度與免費算力申請。</sub></p>

<br/>

---

<a name="features"></a>
## 完整能力

一般任務自動進行。只有付款、轉帳與結帳需要滑動確認，遇到驗證碼會交回給你，遊戲儲值則會鎖住。

- **1080p 虛擬螢幕與 460+ 應用** — 同時執行最多 4 個獨立 1080p 背景虛擬螢幕，主螢幕保持自由；以點擊、滑動、長按、雙指縮放、連擊與方向手勢操作 460+ 應用程式、小程式、網頁應用與遊戲。
- **懸浮窗目前畫面接管** — 不必切換應用，直接操作眼前的畫面。懸浮窗會縮成頂邊自動避讓膠囊，截圖時隱藏自身，依目前應用推薦快捷指令，卡片內直接問答，一鍵交還控制權。
- **沙盒工作台與可安裝閃應用** — 一般對話可規劃步驟、讀寫與搜尋本機檔案、精確計算毛利與稅費，直出正式 PDF 報價單、合約、簡報與 48 函數表格。一句話描述小應用即可離線執行、釘選到桌面、匯出原生 Android 工程，或透過電腦工作台編譯 APK——任務模式速度零損耗。
- **五核排程與 1.0× 用量** — 感知、規劃、並行子任務、執行與安全核驗在裝置端協同。多模型依能力與延遲分流，不重複送出請求，用量嚴格保持 1.0×；支援雲端、自訂與免金鑰的本機／區域網路端點。
- **裝置端視覺與長程記憶** — 內建多語言並行辨識、版面與物件偵測、QR 解碼，先在本地把畫面結構化，純文字模型也能準確操作。零遺忘斷點、多級重試與系統通知欄直接回覆，支撐跨小時、跨天、跨月的工作。
- **辦公、財務、知識與離線套件** — 生成 PDF 報價單、合約、簡報與 48 函數表格；本地精確引擎處理毛利、退貨、保本投流與稅務，並有加密帳本。另含雙向知識圖譜、記憶曲線閃卡、分享即入庫的文件問答、雙人播客、54 項零流量離線工具、32 套原創範本、離線向量地圖，以及支援 10 段均衡與 USB-C 外接解碼的 64 位元 Hi-Res 播放器。
- **即時語音、AI 通話與車載模式** — 用即時語音和虛擬螢幕共駕，可接打、篩選電話，依裝置能力錄音與重播，亦可投影至相容車機。
- **全球四通道與遠端工作台** — 硬體加密的微信、飛書、Telegram、WhatsApp 連接可推送任務報告並接收遠端指令。端對端加密的電腦遠端工作台與 GitHub 協作可管理專案、Issue 與 PR；模型路由靈活，圖片與影片可直接預覽，即時搜尋預設關閉。

<br/>

---

<a name="grants"></a>
## Global Access & Grants
Sol Next 面向世界各地的普通人，而不是某一個地區、某一種生態。

- 暖櫻淺色與深色主題，通過長時間閱讀驗證，並以粉色靈狐作為產品標誌。
- 應用程式內建 36 種語言、可搜尋切換、自動 RTL 鏡像與 32 個國家區號。
- 首頁內建聯合國兒童基金會（UNICEF）兒童關懷入口，不附帶任何追蹤。
- 可選擇 ¥5.00 公益體驗額度，餘額與個人 API 金鑰分開計算。
- 專屬算力補助僅面向全球經濟弱勢的未滿 16 歲兒童，以及全球教師和學生。 [chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com)

<br/>

---

<a name="release"></a>
## 版本發布

- 目前版本：Sol Next 0.3.0（Sol Next）· Android 10–17 · 不支援 HarmonyOS 與 iOS。
- 安裝包會在本版公開發佈後開放下載。 [ARM64 APK](https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.0/Sol-Next-v0.3.0-arm64.apk) · [通用 APK](https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.0/Sol-Next-v0.3.0-universal.apk) · [版本發佈頁](https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.3.0)
- 作者與公益聯絡：重陽（Chongyang）· chongyangzhang92@gmail.com

<br/>

<sub>遵循 Sol Next Source-Available License v1.0。個人非商業使用、安裝官方版本、閱讀學習與隱私安全稽核均免費；衍生開發、再散布、產品整合或商業使用，須事先取得作者書面同意。</sub>

<br/>

<div align="center">
  <sub>為地球上的每一個人認真而作。。</sub>
</div>
