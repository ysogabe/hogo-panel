# Muse 直結 実装タスクと検証記録

PRD: [prd.md](prd.md) / 設計: [design.md](design.md)

## タスク一覧

- [x] **Stage 0:** リポジトリ文書（`prd.md` / `design.md` / `tasks.md` / `docs/README.md`）を作成し、衛生チェック後にコミット
- [x] **Stage 1:** `off` 既定の土台（`VoiceRoute` / `MuseCrashGuard` / `VoiceOverlayState` / `MuseSettingsBridge` / `SettingsActivity` / `ContrastPalette` / `PanelLayout` / `PanelController` / `PanelView` / `PanelRoot`）と単体テスト、Claude Opus レビュー（Medium 4・Low 5 を修正済み）
- [x] **Stage 2:** 依存追加（OkHttp / Bouncy Castle / coroutines）・`gradle/verification-metadata.xml`・`THIRD_PARTY_NOTICES.md`・`LICENSES/Apache-2.0.txt`・`main`/`debug` Manifest & NSC・`panel.muse` プロトコル移植＆適合テスト、Claude Opus 監査（B-1/H-1/H-2/M-1〜M-3/Low 群を修正済み）
- [ ] **Stage 3:** `MuseStore` / `BtNameGuard` / `MuseTokenKeeper` / `MuseCall` / `MuseAudio` / `MuseRuntimeController` / 結線 / `scripts/install.sh` + `scripts/test-install.sh`、Claude Opus & Codex Sol 最終クロスレビュー
- [ ] **Stage 4:** 全体検証（Gradle 4 タスク、Mock API `unittest`、`test-install.sh`、`aapt2` 権限・NSC 検査）、関連文書更新・コミット

## 検証状態（開発機 vs 実機）

- **開発機:**
  - Stage 1: `testDebugUnitTest assembleDebug lintDebug assembleRelease` 成功。単体テスト 335 件（失敗 0・エラー 0）、lint 0 errors / 4 warnings（既存 3 + `SettingsActivity` の `DiscouragedApi`）。Claude Opus レビュー指摘（Medium 4・Low 5）反映済み。
  - Stage 2: `testDebugUnitTest assembleDebug lintDebug assembleRelease` 成功。単体テスト 359 件（失敗 0・エラー 0。適合テスト＋堅牢化テスト 24 件を含む）、lint 0 errors / 4 warnings。`ACCESS_NETWORK_STATE` 追加、`*.hatch.metaaivm.com` 単一ラベル許可、`DuplexNoiseStream` 1 MiB バイト上限、`Reset.reason` 遮蔽、暗号化 Request 拒否実経路テスト、`executeWithinOrigin` リダイレクト試験、`LICENSES/Apache-2.0.txt` 全文と推移依存一覧を反映済み。
- **実機（Echo Show 5）:** 未実施（ペアリング・強制終了後 BT 名復元・Keystore `isInsideSecureHardware`・半二重通話と字幕・パルス併用負荷・音切れ・離脱直後の `dumpsys audio`・O-20/O-21/O-26 の確認が必要）。
