<div align="center">

<a href="https://chongyangzhang92-hub.github.io/Sol-Next/">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="../media/v030/hero-v030-dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="../media/v030/hero-v030-light.png" />
    <img src="../media/v030/hero-v030-light.png" alt="Sol Next v0.3.0" width="100%" />
  </picture>
</a>

<br/>
<br/>

### メイン画面を使いながら、裏側で4台の仮想スマートフォンが動く。

Sol Next v0.3.0 は、Android 10–17 向けに100%自社開発した端末内の自律型モバイルAI OSです。画面を読み、実際のアプリを操作し、結果を確かめます。ハードウェア支援の独立した1080p仮想端末を最大4台使えます。声で次の手順を伝えたり、拡大したピクチャーインピクチャーで一緒に遊んだりできます。

**汎用ゲームエンジン** · 初めて見るゲームでも画面上の描画領域を捉え、縦横の切り替えを追います。対応端末では5本指・120 Hzの入力が可能。左手でスティックを倒したまま右手でスキルを発動できます。

**高速タスクエンジン** · メッセージから会場名を拾い、地図で探して予定に保存。アプリをまたいで40ステップ分の作業内容を保持し、入力結果を読み返してから完了を報告します。画面の安定待ちは180–260 msが目標です。

アプリとログイン情報は手元の端末に残ります。クラウド端末の月額料金はなく、使うモデルも選べます。 [4つの方式を比較](#why)

<br/>

<sub><b>v0.3.0</b> &nbsp;·&nbsp; Android 10–17 &nbsp;·&nbsp; 100% 自社開発 &nbsp;·&nbsp; Source-Available License v1.0</sub>

[ARM64 APK](https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.0/Sol-Next-v0.3.0-arm64.apk) · [汎用 APK](https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.0/Sol-Next-v0.3.0-universal.apk) · [リリースページ](https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.3.0)

<sub>パッケージ公開後、以下のリンクからダウンロードできます。</sub>

<br/>
<br/>

<sub><a href="README.en.md">English</a> · <a href="README.zh-CN.md">简体中文</a> · <a href="README.zh-TW.md">繁體中文</a> · <b>日本語</b> · <a href="README.ko.md">한국어</a> · <a href="README.es.md">Español</a> · <a href="README.fr.md">Français</a> · <a href="README.de.md">Deutsch</a> · <a href="README.pt.md">Português</a> · <a href="README.it.md">Italiano</a> · <a href="README.ru.md">Русский</a> · <a href="README.ar.md">العربية</a> · <a href="README.hi.md">हिन्दी</a> · <a href="README.id.md">Bahasa Indonesia</a> · <a href="README.vi.md">Tiếng Việt</a> · <a href="README.th.md">ไทย</a> · <a href="README.tr.md">Türkçe</a> · <a href="README.nl.md">Nederlands</a> · <a href="README.pl.md">Polski</a> · <a href="README.ms.md">Bahasa Melayu</a> · <a href="README.uk.md">Українська</a> · <a href="README.sv.md">Svenska</a> · <a href="README.bn.md">বাংলা</a> · <a href="README.ur.md">اردو</a> · <a href="README.fa.md">فارسی</a> · <a href="README.fil.md">Filipino</a></sub>

<br/>
<br/>

| **4×** | **460+** | **1.0×** | **36** | **54+** |
| :---: | :---: | :---: | :---: | :---: |
| 1080p 仮想画面 | アプリ・ミニアプリ・ゲーム | トークン消費、厳密に | 言語 + RTL | オフライン零トークンツール |

<br/>

[ライブデモ](#demo) &nbsp;·&nbsp; [Sol Next の理由](#why) &nbsp;·&nbsp; [スクリーンショット](#screens) &nbsp;·&nbsp; [全機能](#features) &nbsp;·&nbsp; [Grants](#grants) &nbsp;·&nbsp; [リリース](#release) &nbsp;·&nbsp; [English](../../README.md)

</div>

<br/>

---

<a name="demo"></a>
## ライブデモ

> すべて実機の録画と実機スクリーンショットです。倍速編集もコンセプト画像もありません。

<table>
  <tr>
    <td width="52%" valign="top">
      <a href="https://chongyangzhang92-hub.github.io/Sol-Next/media/demo/sol-next-demo.mp4">
        <img src="../media/demo/sol-next-demo-preview.gif" alt="Sol Next 26.2s 20-step Taobao live run" width="286" />
      </a>
      <h3>26.2 秒、20 ステップ、未加速</h3>
      <p><sub>ひとつの指示：「Taobao を開いて、5090 を売っている店を探して値段交渉して。」Sol Next はバックグラウンド仮想画面で Taobao を開き、条件で商品を絞り込み、販売店チャットに入り、価格を踏まえた交渉文を作成します。送信と取引の前に 2 回、人が確認するまで停止。2 回のタップを含めて 26.2 秒、未加速です。</sub></p>
      <p><sub>v0.1.0 · 26.2 s</sub></p>
    </td>
    <td width="48%" valign="top">
      <img src="../media/v030/demo-v030-walkthrough.gif" alt="Sol Next 0.3.0 live walkthrough" width="286" />
      <h3>Sol Next 0.3.0 の実機画面</h3>
      <p><sub> の暖かな桜のホームとピンクのキツネアイコン<br/>· Flash ミニアプリ工房で一文から独立アプリを生成・実行<br/>· 最大 4 つの 1080p 仮想画面を同時稼働<br/>· 36 言語の検索切替と RTL ミラーリング<br/>· WeChat / Feishu / Telegram / WhatsApp の 4 チャネル接続<br/>· ホームの UNICEF 入口と ¥5.00 公的支援クォータ</sub></p>
    </td>
  </tr>
</table>

<br/>

---

<a name="why"></a>
## 4種類のアシスタントと比較


| 方式 | 一般的な使い方 | Sol Next v0.3.0 |
| --- | --- | --- |
| **対話専用のクラウドAI** | 手順を返し、アプリの操作は利用者が担います。 | 端末上でアプリを開き、画面を操作して結果まで確認します。ゲームも操作できます。 |
| **単一画面のマクロ／アクセシビリティRPA** | メイン画面を占有し、座標が動くWeb画面やゲームに弱い方式です。 | 4つの背景画面でネイティブ、Flutter、WebView、ミニアプリ、ゲームに対応し、表示停止からの復帰を試みます。 |
| **有料クラウド端末** | 月額料金と通信遅延があり、ログイン先は遠隔端末です。 | アプリとログイン状態は手元の端末に残り、仮想端末の月額費用はかかりません。 |
| **単一ベンダーの助手** | 利用できるモデルと価格は事業者が決めます。 | 自分のAPIキー、非公開の推論サーバー、独立した体験枠から選択。54以上の端末内ツールはトークン不要です。 |



<br/>

---

<a name="screens"></a>
## スクリーンショット

<p align="center">
  <img src="../media/v030/showcase-workbench-miniapps.png" alt="Sol Next 0.3.0 Home, Flash Mini-App Studio, and a running mini-app" width="100%" />
</p>
<p align="center"><sub>左：暖かな桜のホームと 36 言語切替 · 中：Flash ミニアプリ工房 · 右：生成したミニアプリの全画面実行。</sub></p>

<p align="center">
  <img src="../media/v030/showcase-game-multiscreen.png" alt="Sol Next 0.3.0 UNICEF entry, 36-language picker, and welfare quota" width="100%" />
</p>
<p align="center"><sub>左：ホームの UNICEF 子ども支援入口 · 中：36 言語検索と RTL ミラーリング · 右：¥5.00 支援クォータと無償算力申請。</sub></p>

<br/>

---

<a name="features"></a>
## 全機能

通常の操作は自動で進みます。支払い・送金・決済時のみスライドで確認し、本人確認画像は利用者に引き渡します。ゲーム内チャージはロックされます。

- **1080p 仮想画面と 460+ アプリ** — 最大 4 つの独立 1080p バックグラウンド画面を同時に動かし、メイン画面は自由なまま。460+ のアプリ、ミニアプリ、Web アプリ、ゲームをタップ、スワイプ、長押し、ピンチ、連打、方向ジェスチャーで操作します。
- **現在画面のフローティング引き継ぎ** — アプリを切り替えず、目の前の画面をそのまま操作。オーバーレイは上端で自動退避する細長いピルに縮み、キャプチャ中は自身を隠し、アプリに応じたクイック操作とインライン Q&A を出し、ワンタップで返却します。
- **サンドボックス作業台とインストール可能な Flash ミニアプリ** — 通常チャットで手順を計画し、ローカルファイルを読み書き・検索し、粗利と税を正確に計算。正式な PDF 見積書、契約書、プレゼン、48 関数シートを生成します。一文でミニアプリを生成してオフライン実行、ホーム画面に固定、ネイティブ Android プロジェクトとして書き出し、PC 作業台経由で APK 化まで可能。タスクモードの速度は落ちません。
- **5 コア編成と 1.0× トークン** — 知覚、計画、並列ワーカー、実行、検証が端末上で協調。複数モデルを得意分野と遅延で振り分け、同じリクエストを重複送信せず、消費量を厳密に 1.0× に保ちます。クラウド、カスタム、キー不要のローカル／LAN 端点に対応。
- **オンデバイス視覚と長距離記憶** — 多言語並列 OCR、レイアウト・物体検出、QR 解読を端末内で実行し、画面を構造化。純テキストモデルでも正確に操作できます。無忘却チェックポイント、多段リトライ、システム通知からの直接返信で、数時間・数日・数カ月の作業を支えます。
- **オフィス、財務、知識、オフライン套件** — PDF 見積書、契約書、スライド、48 関数シートを生成。ローカル精密エンジンが粗利、返品、損益分岐の広告費、税を計算し、暗号化台帳に記録します。双方向ナレッジグラフ、間隔反復フラッシュカード、共有取り込みの文書 Q&A、二人語りのポッドキャスト、54 の零トークンオフラインツール、32 のオリジナルテンプレート、オフラインベクター地図、10 バンド EQ と USB-C DAC パススルー対応の 64-bit Hi-Res プレーヤーも搭載。
- **リアルタイム音声、AI 通話、車載モード** — 音声で仮想画面を共同操作し、実際の電話を発着信・選別できます。対応環境では録音・再生や車載画面への投影も可能です。
- **グローバル 4 チャネルと遠隔作業台** — ハードウェア暗号化の WeChat、Feishu、Telegram、WhatsApp 接続でタスク報告を送信し、遠隔から指示できます。端末間暗号化のデスクトップ遠隔作業台と GitHub 連携でプロジェクト、Issue、PR を管理。モデル経路は柔軟で、画像・動画はインライン表示、インスタント検索は既定でオフです。

<br/>

---

<a name="grants"></a>
## Global Access & Grants
Sol Next は、特定の地域や生態系ではなく、世界中の普通の人のために作られています。

- 長時間の読書に耐える暖かな桜のライト／ダークテーマと、ピンクのキツネの製品マーク。
- アプリ内 36 言語、検索切替、自動 RTL ミラーリング、32 の国番号に対応。
- ホームに UNICEF の子ども支援入口を内蔵し、追跡は一切ありません。
- 任意で選べる ¥5.00 の公益体験枠は、自分のAPIキーとは別会計です。
- 公益助成の対象は、世界各地の経済的に恵まれない16歳未満の子ども、ならびに教員・学生に限られます。 [chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com)

<br/>

---

<a name="release"></a>
## リリース

- 現在のバージョン：Sol Next 0.3.0（Sol Next）· Android 10–17 · HarmonyOS と iOS は非対応。
- パッケージ公開後、以下のリンクからダウンロードできます。 [ARM64 APK](https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.0/Sol-Next-v0.3.0-arm64.apk) · [汎用 APK](https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.0/Sol-Next-v0.3.0-universal.apk) · [リリースページ](https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.3.0)
- 作者・支援窓口：重阳（Chongyang）· chongyangzhang92@gmail.com

<br/>

<sub>Sol Next Source-Available License v1.0 に基づいて公開されています。個人の非商業利用、公式ビルドのインストール、学習、プライバシー／セキュリティ監査は無償。派生開発、再配布、製品統合、商業利用には作者の事前の書面同意が必要です。</sub>

<br/>

<div align="center">
  <sub>地球のすべての人のために、丁寧に作りました。</sub>
</div>
