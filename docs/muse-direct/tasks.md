# Muse 直結 実装タスクと検証記録

PRD: [prd.md](prd.md) / 設計: [design.md](design.md)

## タスク一覧

- [x] **Stage 0:** リポジトリ文書（`prd.md` / `design.md` / `tasks.md` / `docs/README.md`）を作成し、衛生チェック後にコミット
- [x] **Stage 1:** `off` 既定の土台（`VoiceRoute` / `MuseCrashGuard` / `VoiceOverlayState` / `MuseSettingsBridge` / `SettingsActivity` / `ContrastPalette` / `PanelLayout` / `PanelController` / `PanelView` / `PanelRoot`）と単体テスト、Claude Opus レビュー（Medium 4・Low 5 を修正済み）
- [x] **Stage 2:** 依存追加（OkHttp / Bouncy Castle / coroutines）・`gradle/verification-metadata.xml`・`THIRD_PARTY_NOTICES.md`・`LICENSES/Apache-2.0.txt`・`main`/`debug` Manifest & NSC・`panel.muse` プロトコル移植＆適合テスト、Claude Opus 監査（B-1/H-1/H-2/M-1〜M-3/Low 群を修正済み）
- [x] **Stage 3:** `MuseStore` / `BtNameGuard` / `MuseTokenKeeper` / `MuseCall` / `MuseAudio` / `MuseLiveBackend` / `MuseRuntimeController` / UI 結線 / `scripts/install.sh` + `scripts/test-install.sh`、Claude Opus & Codex Sol 並列クロスレビューと指摘修正
- [x] **Stage 4:** 全体検証（Gradle 4 タスク、Mock API `unittest`、`test-install.sh`、`aapt2` 権限・NSC 検査）、関連文書更新・コミット

## 検証状態（開発機 vs 実機）

- **開発機:**
  - Stage 1: `testDebugUnitTest assembleDebug lintDebug assembleRelease` 成功。単体テスト 335 件（失敗 0・エラー 0）、lint 0 errors / 4 warnings（既存 3 + `SettingsActivity` の `DiscouragedApi`）。Claude Opus レビュー指摘（Medium 4・Low 5）反映済み。
  - Stage 2: `testDebugUnitTest assembleDebug lintDebug assembleRelease` 成功。単体テスト 359 件（失敗 0・エラー 0。適合テスト＋堅牢化テスト 24 件を含む）、lint 0 errors / 4 warnings。`ACCESS_NETWORK_STATE` 追加、`*.hatch.metaaivm.com` 単一ラベル許可、`DuplexNoiseStream` 1 MiB バイト上限、`Reset.reason` 遮蔽、暗号化 Request 拒否実経路テスト、`executeWithinOrigin` リダイレクト試験、`LICENSES/Apache-2.0.txt` 全文と推移依存一覧を反映済み。
  - Stage 3: `testDebugUnitTest assembleDebug lintDebug assembleRelease` 成功。単体テスト **383 件**（失敗 0・エラー 0・スキップ 0）、lint 0 errors / 4 warnings（既存 `AndroidManifest.xml` のみ）。`scripts/test-install.sh` 全 10 ケース通過。
    - 並列クロスレビュー（Claude Opus: Blocker 0 / High 1 / Medium 3 / Low 8、Codex Sol: Blocker 0 / High 3 / Medium 6 / Low 1）の主要指摘を反映済み:
      - `scripts/install.sh`: `exec-in`/`exec-out` の `sh -c '...'` 単一引数クォート化とサンドボックス内検証、`--muse-sdk-token-file` は `--voice-route muse` 必須、既存 prefs 読取・解析失敗で中止（`__HOGO_ABSENT__` 時のみ新規作成）、`muse` 設定時に `auto_disabled_after_crash=false`/`crash_count=0` を解除。
      - `MuseStore`: ディレクトリ単位のプロセス内共有ロック、`sdk_token.in` / `sdk_token.in.tmp` 削除の例外隔離、`off`/退避経路での平文トークン掃除。
      - `RealtimeVoiceCall` / `MuseCall` / `MuseLiveBackend`: `turnEpoch`/`inputEpoch` による同期マイク遮断と割り込み後の遅延イベント破棄、`directAudioDelivery` での `heldResponseDone` 順序保証（`Audio → Transcript → ResponseDone`）と完了後同一応答音声の破棄、`interruptSync()`。
      - `MuseAudio`: `drain` 例外保護、`stopPlaybackAndFlush()` 解放の専用スレッド化、再生ヘッド停滞上限。
      - `BleGattPairingServer`: BT 名変更失敗時はペアリング中止、広告開始前の名前反映確認、接続スロット枯渇防止（`connectedAddresses` と 4 枠 `peers` を分離）。
      - `MuseRuntimeController` / `MainActivity` / `SettingsActivity` / `PanelRoot`: 共有ランタイム化（Activity 再生成時のロック分離防止）、前面状態と経路変更の分離（設定画面滞在中は周期 `tokenKeeper` を起動しない）、`off` 切替・離脱時の完全解放、権限結果の保留操作紐付け、`PairingEnd.DISCONNECTED_AFTER_SDK_TOKEN` の再発行案内、`LinkSession.testWsUrl` の `127.0.0.1` 限定。
  - Stage 4（全体検証・2026-12-19）:
    - Gradle 4 タスク（`testDebugUnitTest assembleDebug lintDebug assembleRelease`）: 成功。単体テスト **383 件**（失敗 0・エラー 0・スキップ 0）、lint **0 errors / 4 warnings**（既存 `AndroidManifest.xml` の `DiscouragedApi` × 2、`DataExtractionRules`、`MissingApplicationIcon`）。
    - `tools/mock-hogo-meter` (`PYTHONDONTWRITEBYTECODE=1 python3 -m unittest`): **167 件成功**（8.276s）。
    - `bash scripts/test-install.sh`: `PASS: all install.sh tests passed`（実 `adb` のスペース結合クォート検査・`--voice-route muse` 必須チェック・読取失敗/破損 XML 中止・`auto_disabled_after_crash` 解除・検証失敗検知を含む全 10 ケース）。
    - APK サイズ: `app-debug.apk` **12M**、`app-release-unsigned.apk` **10M**。
    - `aapt2 dump permissions`: debug・release ともに exact 7 権限（`INTERNET`, `ACCESS_NETWORK_STATE`, `RECORD_AUDIO`, `BLUETOOTH` maxSdk 30, `BLUETOOTH_ADMIN` maxSdk 30, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`）。`ACCESS_FINE_LOCATION` なし。
    - `aapt2 dump xmltree`:
      - debug（`res/xml/network_security_config.xml`）: `base-config cleartextTrafficPermitted=false`、`127.0.0.1`（`includeSubdomains=false`）のみ平文許可、Muse 3 ホスト（`api.muse.ai`, `hatch-api.meta.ai`, `hatch.metaaivm.com`）は平文禁止＋`certificates src="system"`。
      - release（AGP 最適化後 `res/8G.xml`）: `base-config cleartextTrafficPermitted=false`、Muse 3 ホストは平文禁止＋`certificates src="system"`。`127.0.0.1` 平文許可なし。
      - マニフェスト属性: `versionCode=9`, `versionName=0.6.0`, `allowBackup=false`, `SettingsActivity` `exported=false`。
- **実機（Echo Show 5、2026-12-21 一部確認済み）:**
  - **確認済み（開発機から Wi-Fi ADB で実施）:**
    - `scripts/install.sh`: `adb exec-in` が stdin EOF で `mv` 前に切断する実機不具合を特定し、`adb shell -T` ＋ `am force-stop` に修正（`b1155ba`）。`shared_prefs/hogo_panel.xml` 更新、`files/muse/sdk_token.bin`（Keystore AES-GCM 77B）取り込み、`sdk_token.in` 自動削除を確認。
    - ホーム 960×480 レイアウト（ヘッダー重なりなし、`TOKEN_SAVED` 中はマイク非表示）、設定画面（指紋 8 桁表示・平文非露出・`off` 切替でトークン保持・`解除` 確認ダイアログで `files/muse/` 全削除・`未登録` 遷移）を確認。
    - BLE ペアリング受付開始（アダプタ改名・広告開始 180s タイマー・`muse_bt_name_backup` 退避・カウントダウン）、通常停止と AC6 強制終了後の再起動による BT 名復元と `muse_bt_name_backup` 自動クリアを確認。
    - フリップ時計・復帰タップ消費、`MuseCrashGuard` の 15 秒安定による `crash_count` リセット、`dumpsys audio` で録音セッションなし、`AndroidRuntime:E` なしを確認。
    - 実機で見つかった 2 点を修正し再確認済み:
      1. Android 11 の `BluetoothAdapter.setName()` が非同期のため、停止・再起動直後に `muse_bt_name_backup` が残る挙動を `MuseRuntimeController` の上限付き再試行（150ms × 最大 10 回）で解消（単体テスト 384 件・lint 0 errors / 4 warnings）。
      2. `SettingsActivity` のシステムバー非表示化、ボタン横並び化（`受付を停止` を含む全操作がスクロール不要で 960×480 内に収まる）、カウントダウン秒数更新時の View 再構築廃止。
  - **未実施（スマホ Muse アプリが必要）:** BLE 相手確認（「この相手でよい」）、初回トークン更新、手動マイクタップ → 「クラウド送信」表示 → チャイム → 半二重通話と字幕・タップ割り込み・2 往復 / 120 秒上限、警告パルス併用負荷・音切れ・通話離脱直後の `dumpsys audio`、Keystore `isInsideSecureHardware` の確認。
