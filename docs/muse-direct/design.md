# Muse 直結 設計（最小初版 v1）

PRD: [prd.md](prd.md) / タスク・検証記録: [tasks.md](tasks.md)

2026-12-19 版。基準は `hogo-panel` `0.6.0`（960×480、minSdk 30、compileSdk 35）および `echo-muse` コミット `a3bbd45`（MIT）。

## 1. 全体構成

- **単一ビルド（flavor 分離なし）**、`voice_route` 既定 `off`。
- `off` のときは `MuseRuntimeController` などの Muse 関連クラスを生成・初期化しない（例外は `BtNameGuard` の退避済み名復元リトライのみ）。
- 予定取得（`ScheduleFetcher` / `HttpScheduleSource`）は `hogo-meter`（評価時は Mock API）と接続し、Muse の有効・無効から完全に独立させる。
- 制御リンクは張らず、ツール呼び出し（`display.card` / `device.health` / 予定照会 / `device.guide`）はすべて拒否する。

```mermaid
flowchart LR
    subgraph HM["hogo-meter（正本）"]
        API["機器向け API（HTTPS）"]
    end

    subgraph HP["hogo-panel（単一 APK / 960x480）"]
        SF["ScheduleFetcher"]
        PM["PanelModel / ReminderPolicy"]
        UI["PanelView / FlipClockView / SettingsActivity"]
        CG["MuseCrashGuard"]
        MC["MuseCall（半二重・ツール全拒否）"]
        MS["MuseStore（Keystore AES-GCM）"]
        BG["BtNameGuard"]
        SF --> PM --> UI
        CG --> MC
        MC --> UI
        MC --> MS
    end

    subgraph MU["Muse クラウド / スマホ"]
        MAPI["api.muse.ai / hatch-api.meta.ai"]
        MWSS["hatch.metaaivm.com:443 (wss + Noise XX)"]
        APP["スマホ Muse アプリ"]
    end

    API -->|"GET /medications（独立）"| SF
    APP <-->|"BLE Pairing v5（3分・1台固定）"| BG
    BG --> MS
    MS <-->|"トークン更新（3h毎・確認直後1回）"| MAPI
    MC <-->|"24kHz PCM・字幕（手動タップ時のみ）"| MWSS
```

## 2. 960×480 レイアウト・当たり判定・コントラスト

既存の `clockButton`（`874..934, 8..68`）は動かさず、左隣に独立したボタンを置く。

| 要素 | 矩形（基準座標 960×480） | 備考 |
|---|---|---|
| `clockButton` | `(874, 8, 60×60)` | 既存のまま |
| `settingsButton` | `(806, 8, 60×60)` | 常時表示（API モードでも利用可能）。`!model.apiMode` のモック長押しから独立 |
| `micButton` | `(738, 8, 60×60)` | `voice_route = muse` かつ確認済み・有効時のみ表示 |
| 時刻右端 | `852f` / `792f` / `724f` | 非表示 / 設定のみ / 設定＋マイクで動的に左へずらす |
| 状態右端 | `752f` / `692f` / `624f` | 時刻に追従して左へずらす |
| `voiceBar` | `(24, 304, 912×158)` | 状態チップ、クラウド送信表記、サニタイズ済み字幕 |
| `voiceEndButton` | `(812, 343, 104×80)` | 音声終了ボタン |

当たり判定優先順位（`PanelHits.at`）:
1. `voiceActive == true`: `voiceEndButton` → `VoiceEndButton`、`voiceBar` → `VoiceOverlayBody`（返答中タップ割り込み）、それ以外 → `Swallow`（背面タップ遮断）。
2. `homeHit`: `clockButton` →（`settingsVisible` 時）`settingsButton` →（`micVisible` 時）`micButton` → `headerHold` → `medBoxes` → `careBoxes`。
3. 既存単体テスト互換のため、新規引数（`micVisible`, `voiceActive`, `settingsVisible`）はすべて `false` デフォルトにする。

コントラスト・描画負荷:
- `ContrastPalette.kt` に音声オーバーレイ用ロール色（暗所・明所ともテキスト 7:1 以上）を追加し、既存の照度センサー購読と共有する。
- 警告カードの約 30fps `PULSE` とは別に音声側フレームタイマーを増やさず、字幕更新を最小 200ms 間隔（最大 5 Hz）に間引く。

## 3. 画面遷移・通話状態機械

```mermaid
stateDiagram-v2
    [*] --> Home: 起動（CrashGuard・BtNameGuard確認）
    Home --> Clock: 無操作3分（通話中は停止） / 時計ボタン
    Clock --> Home: 最初のタッチ消費

    Home --> Confirm: カードタップ
    Confirm --> Home: 戻る / 外側 / Back
    Confirm --> Toast: やった（450ms後）
    Toast --> Home: 8秒 / 取消

    Home --> NoticeWait: マイクタップ（muse & 確認済）
    NoticeWait --> Connecting: 「クラウド送信」描画完了（1.5s以内）
    Connecting --> Listening: トークン確認・wss接続・チャイム300ms
    Listening --> Waiting: 発話終了
    Waiting --> Replying: 返答音声・字幕
    Replying --> Listening: 再生完了 / タップ割り込み（最大2往復）
    Replying --> Home: 上限到達 / 終了ボタン
    Listening --> Home: 無音 / 終了ボタン
    NoticeWait --> Error: 描画期限超過 / 権限拒否
    Connecting --> Error: 接続失敗 / 401
    Waiting --> Error: 通信断 / 応答待ち45s
    Replying --> Error: 通信断
    Error --> Home: 8秒 / タップ（最新状態で再描画）

    NoticeWait --> Clock: 背面 / 消灯 / 時計 / 設定 / off切替（即停止）
    Connecting --> Clock: 背面 / 消灯 / 時計 / 設定 / off切替（即停止）
    Listening --> Clock: 背面 / 消灯 / 時計 / 設定 / off切替（即停止）
    Waiting --> Clock: 背面 / 消灯 / 時計 / 設定 / off切替（即停止）
    Replying --> Clock: 背面 / 消灯 / 時計 / 設定 / off切替（即停止）

    Home --> Settings: 設定ボタン（exported=false）
    Settings --> BlePairing: ペアリング開始（3分・1台固定）
    BlePairing --> PairConfirm: Pairing v5完了（2台目で打切）
    PairConfirm --> Settings: 「この相手でよい」→ 更新1回 → 登録済み
    BlePairing --> Settings: 失敗 / 時間切れ / 停止 / 離脱（BT名復元）
    Settings --> Home: 戻る
```

単調時計の上限（相手の値では延ばせない）:
- `NOTICE_WAIT`: 1.5 秒
- `PREPARING`（更新・VM 起床・リンク）: 60 秒
- 初回無音: 10 秒 / 発話後無音: 15 秒（質問後 30 秒）
- 応答待ち: 45 秒
- 最大往復: 2 往復 / 通話全体: 120 秒（どの状態からでも終了）

停止の安全性:
- `voiceActive` 中は `IDLE` 3 分タイマーを予約せず、終了時に `markInteraction` から数え直す。
- 時計切替・`onPause`・`detach`・設定画面遷移・`off` 切替時は同期的に関所を閉じて `AudioRecord` を停止・解放し、その後リンクを閉じる。
- 遅延コールバックは通話ごとのセッション ID で破棄する。`onPause` と `detach` の連続呼び出しは冪等。

## 4. `panel.muse` 移植仕様（`echo-muse` `a3bbd45` からの変更点）

パッケージは `io.github.ysogabe.hogo.panel.muse`。各ファイル先頭に MIT 出典ヘッダーを記載する。

| 領域 | 移植元 | 本実装 |
|---|---|---|
| Bouncy Castle | プロバイダー扱い | インスタンス利用のみ（`Security.insertProviderAt` 禁止） |
| BLE 相手固定 | `activeDevice` を上書き | 最初の RX 書込アドレスに固定し全コールバック分離。2 台目 RX 書込で打切 |
| BLE 途中切断 | 続行可能 | `pairing_confirmed` 後・保存前の切断で打切＋再発行案内 |
| BLE 完了・停止 | 1.5 秒待機、`stop()` 未リセット | 完了即広告停止、`stop()` 先頭で世代更新・状態リセットし遅延保存拒否 |
| BLE 受付・出力 | 10 分 / HIGH | 3 分 / MEDIUM |
| Bluetooth ON | 切れていれば自動で入れる | 自動 ON しない。案内を表示 |
| SSID 応答 | 実 SSID 返却 | 常に `"Use current connection"`（`secure: false`）。位置情報権限なし |
| HTTP / WS | 本文無制限 | 専用 `OkHttpClient`（自動リダイレクト無効・HTTP のみ同一オリジン 5 回・WS 非追従・独自 `TrustManager` なし）。本文上限 `1 MiB` |
| 受信バッファ | 制御 4 MiB / Noise 16 MiB × 16 | 制御 `256 KiB` / Noise 再構成 `1 MiB` / 同時ストリーム `4` |
| ツール | `device.health` 等を登録 | `registerDevice = false`、コマンド未登録、`link.invoke` 全拒否 |
| 通話 | `speech_started` で再生破棄あり | 半二重（`halfDuplex = true`）、`REPLYING` 中の `speech_started` は無視。応答終了通知と PCM 応答 ID タグ付けを追加 |
| 秘密・例外 | `data class` に中身、`toString` 露出 | `toString()` 遮蔽、ログから秘密・字幕・SSID・VM 名/ID 除去、JSON 例外ラップ、終了理由は固定 enum 語彙 |

## 5. 永続データ・クラッシュ退避・NSC

### 5.1 永続データ（`files/muse/`、`allowBackup="false"`）
- `identity.json`: 自作識別子（平文、秘密ではない）。
- `pairing.bin`: アクセストークン、リフレッシュトークン、接続先、ノード ID、保存時刻、ペアリング ID、VM 情報（名前は 40 文字・制御文字除去）、確認印・確認時刻、無効印（Keystore AES-256-GCM 暗号化: `ver(1) + iv(12) + ct+tag`、一時ファイル→`rename`）。
- `sdk_token.bin`: SDK トークン（同上。先頭文字列は保存せず SHA-256 先頭 8 桁指紋のみ表示）。
- `rotation.json`: 更新中リフレッシュトークンの SHA-256（平文）。
- `sdk_token.in`: `scripts/install.sh` が配置する一時平文。通常ファイル・256B 以下・正規表現検証ののち、**成否を問わず必ず削除**。

### 5.2 設定（`SharedPreferences("hogo_panel")`）
- `voice_route`: `off`（既定） / `muse`（未知値は `off`）
- `muse_bt_name_backup`: `BtNameGuard` の退避 BT 名
- `crash_count` / `auto_disabled_after_crash`: `MuseCrashGuard` 用（連続クラッシュ 2 回で `off` へ自動退避、15 秒安定または正常 `onPause` でリセット）
- `sdk_token_error`: トークン取り込み失敗コード

### 5.3 Manifest・Network Security Config
- `app/src/main/AndroidManifest.xml`: `INTERNET`, `ACCESS_NETWORK_STATE`, `RECORD_AUDIO`, `BLUETOOTH` (`maxSdkVersion="30"`), `BLUETOOTH_ADMIN` (`maxSdkVersion="30"`), `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`。`ACCESS_FINE_LOCATION` は宣言しない。`SettingsActivity` は `android:exported="false"`。
- `app/src/main/res/xml/network_security_config.xml`: `base-config cleartextTrafficPermitted="false"` ＋ Muse 3 ホストの `domain-config`（平文禁止・`certificates src="system"`）。
- `app/src/debug/res/xml/network_security_config.xml`: `127.0.0.1` の平文許可を維持しつつ、**上記 3 ホストの `domain-config` を重複記載**（`debug` が `main` を上書きするため）。`debug-overrides` やユーザー CA は入れない。

## 6. テスト計画

1. **Stage 1（外部依存ゼロ）**: `VoiceRoute`、`MuseCrashGuard`、`VoiceTextSanitizer`、`PanelHits`（マイク/設定/`headerHold` 優先度・オーバーレイ背面遮断）、`PanelController`（通話中 3 分停止・各種即停止）、`ContrastPalette`（追加ロールのコントラスト比）。
2. **Stage 2（プロトコル移植）**: `echo-muse` 適合テスト（Pairing v5・VM 選択・BLE フレーミング・Noise XX 往復）に加え、2 台目 RX 書込打切、`pairing_confirmed` 後切断、完了後書込拒否、`stop()` 後遅延保存拒否、ツール全拒否、`toString`/ログ非露出、バッファ上限。
3. **Stage 3（結合）**: `MuseStore`（暗号化・復号失敗・`sdk_token.in` 削除全経路・排他競合）、`BtNameGuard`（6 経路・不一致時キー保持）、`MuseTokenKeeper`（3 時間超過・時計逆行・401・24 時間専用文言・`off` 停止）、`MuseCall`（描画関所 1.5 秒・半二重・タップ割り込み・2 往復/120 秒上限・セッション ID 破棄・`MockWebServer`＋Noise 通し）、`scripts/test-install.sh`。
4. **Stage 4（検査）**: `./gradlew testDebugUnitTest assembleDebug lintDebug assembleRelease`、Mock API `unittest`、`aapt2` 権限・NSC 検査。
5. **実機（後日・Show 5）**: AC16 に記載のペアリング・強制終了後 BT 名復元・半二重通話・描画負荷・音切れ・録音停止。

## 7. 受容リスク・運用メモ

- **debug ビルド＋Wi-Fi ADB（受容済み・2026-12-19）**: 家庭内運用で閉じずに運用する。漏洩を疑う場合は Muse アプリから操作盤を削除し、SDK トークンを再発行する。
- **BLE community ペアリング残存 MITM（受容済み・2026-12-19）**: 受付は近くに不要な機器がないときに行い、スマホ側完了と VM 名を確認する。
- **依存の更新手順**: 版を固定し、更新時は `gradle/verification-metadata.xml` と `THIRD_PARTY_NOTICES.md`、セキュリティアドバイザリ確認をセットで行う。
