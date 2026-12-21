# ビルドと端末導入

Hogo Panel（applicationId `io.github.ysogabe.hogo.panel`）のビルドと導入の手順です。0.1.0 は時計だけの PoC、0.2.0（versionCode 2）は架空データだけの操作モック（アプリ表示名 Hogo Panel Mock）、0.2.1（versionCode 3）はそれに当日・未確認の薬カードの明滅を足したもの、0.2.2（versionCode 4）は時計の輝度を現地時刻で日中0.60・夜0.20・深夜0.05に切り替えるもの、0.2.3（versionCode 5）は時計を約1.3倍（814×281）にして直下に日付と曜日を同じ幅で出すものです。0.3.0（versionCode 6）は、操作モックに Mock API から投薬予定を取る評価用の API モードを足したものです（debug ビルドだけ。[下記](#api-モードdebug-だけ)）。0.4.0（versionCode 7）は、API の回に当日だけ警告する `dayOnly` とゴミ箱のアイコン `trash` を足したもの（ゴミ収集カレンダーの評価用。当日のカードと確認の画面のアイコン、翌日の予告と前日の持ち越しが無いことを実機で確認済み）で、単体テストは 298 件（0.3.0 の 285 件に 13 件を足した）です。導入手順は同じで、上書きインストールできます。

旧 **0.5.0（versionCode 8）** は、内蔵照度センサーでホーム・確認・時計を共通に自動調光します。window overrideのみで追加権限・システム設定変更はありません。未受信時は時計が従来の時間帯別、ホーム等がシステム輝度です。[センサー確認・手で覆う手順・未検証範囲](AMBIENT_BRIGHTNESS.md)を参照してください。

現行 **0.6.0（versionCode 9）** は、自動輝度に加え描画コントラストをホーム・確認・シナリオ・時計で共有します。20lux相当以下は従来色、100lux相当以上は明所色です。未受信時は従来色を保ちます。対象のShow 5で明所配色・ホーム/確認/時計・背面停止と復帰を確認済みで、以下の旧版実測とは区別します。

### 0.6.0の開発機での検証（2026-11-01）

既存のJDK17とSDK35で `./gradlew testDebugUnitTest assembleDebug lintDebug assembleRelease` が成功。単体テスト324件、失敗0・スキップ0。lintはエラー0・既存警告3件です。releaseはversionCode 9 / versionName 0.6.0、aapt2で権限・ネットワーク属性・debuggableが無いことを確認。debug APKは通常の出力先に生成しています。親担当がShow 5へ導入し、268luxでcontrast=1.0、時計の数字・日付とホーム/確認画面の明所配色を確認しました。[配色・比率・実機の確認方法](AMBIENT_BRIGHTNESS.md)を参照してください。

### Muse 直結連携（単一ビルド・既定 `off`）の開発機検証（2026-12-19）

同一の単一 APK（versionCode 9 / versionName 0.6.0、flavor 分離なし）に Muse 直結機能（既定 `voice_route=off`）を組み込みました。設計・受け入れ条件・段階検証は [muse-direct/prd.md](muse-direct/prd.md)・[muse-direct/design.md](muse-direct/design.md)・[muse-direct/tasks.md](muse-direct/tasks.md) を参照してください。

- `./gradlew testDebugUnitTest assembleDebug lintDebug assembleRelease`: 成功（単体テスト 383 件、失敗 0・エラー 0・スキップ 0、lint 0 errors / 4 warnings）。
- `tools/mock-hogo-meter`: `python3 -m unittest` 167 件成功（8.276s）。
- `bash scripts/test-install.sh`: 全ケース成功。
- APK サイズ: `app-debug.apk` 12M、`app-release-unsigned.apk` 10M。
- `aapt2` 検査: debug・release ともに 7 権限のみ（`ACCESS_FINE_LOCATION` なし）。release は 3 ホストの平文禁止＋system CA のみで、`127.0.0.1` 平文許可は debug のみ。
- 依存関係更新時は `gradle/verification-metadata.xml` と `THIRD_PARTY_NOTICES.md`（および `LICENSES/Apache-2.0.txt`）を同時に更新します。
- Show 5 実機検証（2026-12-21）: `scripts/install.sh` 修正（`adb shell -T` + `am force-stop`）後のトークン暗号化取り込み・自動削除、ホーム/設定レイアウト、BLE ペアリング開始・広告・通常停止および強制終了後の BT 名復元と退避キー自動削除、`off` 切替・`解除`・時計復帰・`dumpsys audio`（録音なし）を確認済み。修正後の単体テストは 384 件（失敗 0・エラー 0・スキップ 0）、lint 0 errors / 4 warnings。スマホ Muse アプリとのペアリング完了・半二重通話・負荷検証は未実施です（[muse-direct/tasks.md](muse-direct/tasks.md)）。

## 必要なもの

- JDK 17
- Android SDK（compileSdk 35）。`ANDROID_HOME` を設定するか、リポジトリ直下の `local.properties` に `sdk.dir=<SDK のパス>` を書く（`local.properties` は Git 管理外）。
- 導入時のみ `adb`（platform-tools）。
- 採用バージョン: Gradle 8.11.1（wrapper）、Android Gradle Plugin 8.7.3、Kotlin 2.1.0、minSdk 30。

## ビルドと検証

```sh
./gradlew testDebugUnitTest assembleDebug lintDebug assembleRelease
```

- 時刻境界（`09:59 → 10:00`、`23:59 → 00:00`）、時刻・タイムゾーン補正、フリップする桁の判定、移動範囲などの時計の単体テスト（16件）に加えて、操作モックの単体テスト（2暦日前の判定と月・年・うるう日の境界、別の回の識別、記録・取消の独立性、450msの誤記録防止、時計復帰のジェスチャー消費、切替境界、マルチタッチ、ライフサイクル、レイアウトの枠内収まり）を実行します。0.2.1では明滅の対象・周期・開始停止の9件も加え、合計101件です。0.2.2では輝度の時間帯の境界・日跨ぎ・タイムゾーン・時刻補正と、予約の開始・停止・二重予約・停止後コールバックの9件を加え、合計110件です。0.2.3では日付の暦年・曜日・日跨ぎの2件を追加し、合計112件です。0.3.0では API モード（応答の検証 `MedicationsJson`・接続設定 `ApiConfig`・状態遷移・取得の予約と同時1件・日付またぎ・押している間の保留など）の173件を足し、合計285件です。
- Mock API の単体テスト（Python 標準の `unittest`、120件）は別に実行します（Android のビルドとは独立）。

  ```sh
  cd tools/mock-hogo-meter && PYTHONDONTWRITEBYTECODE=1 python3 -m unittest
  ```

- debug APK は `app/build/outputs/apk/debug/app-debug.apk` に出力されます。APK とビルド出力はコミットしません。
- lint は警告のみで失敗しません（ランチャーアイコン未設定など）。操作モックの追加後もエラー0件で、警告は既存の3件（アイコン未設定、Android 12以降のバックアップ設定、向き固定）です。

### 0.5.0の開発機での検証（2026-10-27）

既存の JDK 17（Temurin 17.0.20.1）と Android SDK 35（build-tools 34.0.0）を使い、上の4タスクが成功しました。単体テスト313件、失敗0・スキップ0、lintはエラー0・既存警告3件です。照度と共通制御の21件＋時間帯判定の3件を含みます。release APKはversionCode 8 / versionName 0.5.0で、下のaapt2検査により権限なし・ネットワーク属性なし・debuggableなしを確認しました。対象のShow 5にも導入し、照度による減光、画面切替での維持、背面での解除と復帰を確認しました（[詳しい範囲](AMBIENT_BRIGHTNESS.md#検証範囲2026-10-27実装時)）。

## APK の権限・Network Security Config 検査

Muse 直結連携を単一ビルド（flavor 分離なし・既定 `voice_route=off`）に統合したため、debug・release の両方に以下の **7 権限** を含みます（位置情報権限 `ACCESS_FINE_LOCATION` は宣言しません）。

- `android.permission.INTERNET`
- `android.permission.ACCESS_NETWORK_STATE`
- `android.permission.RECORD_AUDIO`
- `android.permission.BLUETOOTH`（`maxSdkVersion="30"`）
- `android.permission.BLUETOOTH_ADMIN`（`maxSdkVersion="30"`）
- `android.permission.BLUETOOTH_ADVERTISE`
- `android.permission.BLUETOOTH_CONNECT`

一方、`127.0.0.1` だけに平文 HTTP を許す設定は `app/src/debug/res/xml/network_security_config.xml` にのみ置きます。`debug` と `release` の両方で、Muse の 3 ホスト（`api.muse.ai`、`hatch-api.meta.ai`、`hatch.metaaivm.com`）が平文禁止・`certificates src="system"` であることを `aapt2` で確認します。

```sh
./gradlew assembleDebug assembleRelease
DBG=app/build/outputs/apk/debug/app-debug.apk
REL=app/build/outputs/apk/release/app-release-unsigned.apk

# 1. 両 APK が 7 権限のみであること（ACCESS_FINE_LOCATION が無いこと）
aapt2 dump permissions "$DBG"
aapt2 dump permissions "$REL"

# 2. debug の network_security_config.xml（127.0.0.1 平文許可 + Muse 3 ホスト HTTPS/system CA）
aapt2 dump xmltree --file res/xml/network_security_config.xml "$DBG"

# 3. release の network_security_config（リソース最適化でファイル名が短縮されるため resources で特定する）
aapt2 dump resources "$REL" | grep -A2 "xml/network_security_config"
aapt2 dump xmltree --file <上の出力の res/XX.xml> "$REL"
# -> base-config cleartextTrafficPermitted=false、Muse 3 ホストのみ cleartextTrafficPermitted=false + system CA（127.0.0.1 なし）
```

- 0.3.0〜0.6.0（Muse 統合前）では release APK は権限ゼロでした。当時の記録は [0.6.0 の検証](#060の開発機での検証2026-11-01) を参照してください。
- 2026-12-19 時点の単一ビルド検査では、debug（`res/xml/network_security_config.xml`）・release（`res/8G.xml`）ともに上記 7 権限および NSC の条件を満たすことを確認しています（`allowBackup=false`、`SettingsActivity` `exported=false`）。

## API モード（debug だけ）

アプリのデータ領域に接続設定（`files/api-config.json`）があるときだけ、パネルは 127.0.0.1 の Mock API から投薬予定を取ります（API モード）。無ければ今までのシナリオ選択の操作モックのままです。設定は `tools/mock-hogo-meter/push-config.sh` が `adb shell run-as` で置き、`am force-stop` の後に起動し直して反映します。手順・形式・安全面は [docs/calendar-mock/design.md](calendar-mock/design.md) と `tools/mock-hogo-meter/README.md` を参照してください。API モードではシナリオ選択（ヘッダーの長押し）は使えません。

## 端末への導入

```sh
adb devices -l                                                          # 対象端末のシリアルを確認する
scripts/install.sh <serial>                                             # 上書きインストールして起動する（既存互換）
scripts/install.sh --voice-route off <serial>                           # voice_route を off に設定して導入
scripts/install.sh --voice-route muse --muse-sdk-token-file <f> <serial> # SDK トークンを stdin 経由で配置し muse を有効化
scripts/install.sh --dry-run --voice-route muse --muse-sdk-token-file <f> <serial> # 実行せず確認（トークンは伏せ字）
```

- シリアルは必須です。省略すると何もせず終了します。複数台が接続されていても、指定した 1 台にしか操作しません。
- オプションなしでは `adb -s <serial> install -r` と `am start` だけを行います。HOME 指定、ランタイム権限の付与はしません。
- `--muse-sdk-token-file` は `--voice-route muse` との併用が必須で、通常ファイル（非シンボリックリンク・256B 以下・正規表現一致）のみを受け付けます。コマンドライン引数には載せず、標準入力経由で `files/muse/sdk_token.in` へ配置します。
- `scripts/install.sh` の単体テストは `bash scripts/test-install.sh`（偽 `adb` を使用、実端末には触らない）で実行できます。
- 手動で行う場合は `adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk` の後に `adb -s <serial> shell am start -n io.github.ysogabe.hogo.panel/.MainActivity`。

## Wi-Fi デバッグ（ワイヤレス ADB）

今回の端末は既に TCP ADB が有効で、`adb connect <端末のアドレス>:5555` による接続を確認しました。`adb devices -l` に出るシリアル（`<アドレス>:<ポート>` 形式）を `scripts/install.sh` へ渡せます。TCP ADB の設定変更は行っていません。再起動後の継続性は未検証です。

Android 11 のペアリング式「ワイヤレス デバッグ」は今回無効で、検証していません。これを使用する別の端末では、端末側で表示されるペアリング用アドレスに `adb pair` し、接続用アドレスに `adb connect` します。アドレスやペアリングコードは端末固有の情報なので、公開リポジトリ・ログ・Issue に残さないでください。

## 操作モックの試し方（0.2.0）

導入して起動すると、通常のお世話（ごはん・トイレ・目薬）だけが出ます。薬の画面は、ヘッダー（猫の名前「こむぎ」や現在時刻の付近。時計ボタンの上は除く）を約0.7秒長押しして開く「モック：シナリオ選択」から再現します。

| 項目 | 状態 |
|---|---|
| 普段 | 予定日の3日前。薬は出ない。起動時の既定 |
| 2日前 | 薬カード2枚（フィラリア・フロントライン）が左、お世話が右。琥珀色の「そろそろ」 |
| 当日 | 同じ配置で「今日」 |
| 過ぎたら | 赤系の「未確認」 |
| 実施後 | 両方記録済みの状態。普段の3列 |
| 時計 | 2日前の状態で、低輝度の時計と薬名の札を表示。触れるとホームへ戻る |
| リセット | 全ての記録・取消・経過時間を初期値へ |
| 閉じる | 何も変えずに閉じる（戻るキーも同じ） |

ホームの時計ボタン、または3分の無操作でも時計になります。時計の最初のタッチは、全ての指が離れるまで消費してホームへ戻るだけです。シナリオの日付は固定の架空日で、ヘッダーの時刻と時計だけが実時間です。状態はメモリ内にあり、プロセスの再起動で初期化されます。

### 現行の自動輝度・コントラストの試し方（0.6.0）

[環境光による自動輝度の実機手順](AMBIENT_BRIGHTNESS.md#実機での確認手順担当者が対象端末を選択して実施)に従って、対象のTYPE_LIGHTセンサー、debugログ `HogoBrightness`、手で覆う・外す操作、ホーム・確認・時計の切替、背面停止と復帰、システム設定が同じことを確認します。旧0.5.0では対象のShow 5で照度による減光、画面切替での維持、背面停止と復帰を確認済みです。0.6.0も明所配色と背面停止・復帰を確認済みです。利用者が明所の読みやすさと暗所への切替を確認し、ログでも明暗両方向の追従を確認済みです。手を外した後の照度上昇と長時間の見え方は、上記文書の検証範囲を参照してください。

### 時計の輝度の試し方（0.2.2〜0.4.0の履歴）

時計中のウィンドウ輝度は現地時刻で 06:00–18:00＝0.60、18:00–22:00＝0.20、22:00–06:00＝0.05 です（端末の現在の壁時計とタイムゾーン。モックの日付は無関係）。時計ボタンか3分の無操作で時計に入り、現在の時間帯の明るさで表示されることを見ます。時計を出したまま時間帯の境目を越えても自動で変わります。ホームへ戻る・背面にするとウィンドウの輝度指定は解除されます。`dumpsys window` の `screenBrightness` で指定値を確認できます。夜の0.20と解除・再適用は実機確認済み、全時間帯と境界は単体テストで確認済みです。指定値はバックライトの実測値ではなく、スクリーンショットの画素からも測れません。

### 明滅の試し方（0.2.1）

「当日」「過ぎたら」を選ぶと、薬カードの背景と枠が約2.4秒でゆっくり明暗します（文字は変わらない）。「2日前」「実施後」「時計」は静止です。確認を開くと止まり、戻る・取消で再開、「やった」で記録した薬は消えて動きも止まります。実機での確認は未実施で、親が行います。

## 表示の確認項目

現行の0.6.0も、起動直後と前面復帰はホーム（通常のお世話）です。時計は、ホームの時計ボタンか3分の無操作で入って確認します。

- 起動直後と、背面から前面へ戻った直後は、時計ではなくホームが出ること（時計に入っていた場合も同様）。
- 時計ボタンを押すか3分触れずにおくと、黒背景で横画面全体に `HH:mm`（24 時間）の低輝度の時計が出ること（0.2.3 で約1.3倍）。時刻の直下に `2026/10/19（月）` 形式の日付が時計と同じ幅で出て、その下に薬名の札（2日前などの警告のシナリオ）が添えられます。秒・ロゴ・案内は出ません。日付の左右端と時刻の左右端が揃い、札と重複せず収まることを実機画像で確認済みです。移動全範囲の収まりと日跨ぎは単体テストで確認し、実時刻の0時通過は未確認です（[0.2.3の検証記録](routine-ui/verification.md#時計の拡大と日付曜日023)）。
- 時計の中で、分が変わったとき、変わった桁だけがフリップすること。
- 時計が時間をかけて画面内を動き、端から欠けないこと。
- 時計の最初のタッチはホームへ戻るだけで、その下のボタンは押されないこと。
- 時計の間も画面が点灯し続け、ホーム・確認画面と同じ環境光への輝度追従が続くこと。照度未受信の場合だけ時計が時間帯別（日中0.60・夜0.20・深夜0.05）、ホーム等は指定解除となること（実際のバックライト輝度は目視で確認する）。
- 時計中に背面にしたとき描画が止まり、前面復帰時はホームに合うこと。

0.1.0（時計のみ）は、起動直後から時計が出て、前面復帰時も現在時刻の時計に即時に合う動作でした。その実測は下の「実機検証結果（2026-10-18）」にそのまま残しています。

## 操作モックの検証状況

- **確認済み（開発機）:** 0.2.3で`./gradlew testDebugUnitTest assembleDebug lintDebug`が成功。単体テスト112件（0.2.2の110件に日付関連2件を追加）、lintはエラー0件・警告3件（既存）。
- **確認済み（実機、2026-10-18）:** USB ADBで0.2.0を上書き導入・起動。960×480・density 195で通常3列、2日前の警告2枚、当日、超過、確認、1件だけ記録、取消、全件実施後の3列をスクリーンショットで確認。日本語とカードは枠内に収まっています。
- ADBのタッチ入力でヘッダー長押し、戻る、記録・取消、お世話と投薬の独立を確認。時計は警告2件・1件・なしの表示を確認し、復帰の最初のタッチでは確認を開かずホームへ戻りました。
- 無操作開始直後と約50秒後はホーム、約183秒後は時計。WindowManagerの輝度指定0.05、ホームでの指定解除を確認しました。背面からの復帰はホームで、同じプロセスの記録を保持。プロセス再起動後は記録が初期化されることも確認しました。最終APK（`557140f`）へ更新して主要遷移と再起動を再確認し、当該プロセスのAndroidRuntimeにFATAL EXCEPTIONはありませんでした。
- **0.2.2の実機確認:** 夜の時間帯に導入し、従来のウィンドウ指定0.05から0.20へ変更。WindowManagerとDisplayPowerController（`mScreenBrightness=0.2`）で確認。ホーム・背面・前面復帰したホームでは指定解除、時計再表示で0.20へ戻ることを確認。システムの輝度値・自動調光モードは操作前後で同じ、当該プロセスのAndroidRuntimeにFATAL EXCEPTIONなし。端末時刻やタイムゾーンは変更していません。全時間帯・境界・補正追従は単体テストで検証し、実時刻での境界通過は未検証です。
- **未確認:** 人の指による連打・マルチタッチ・切替境界、肉眼での低輝度の読みやすさと札への気づきやすさ、長時間の残像・消費電力。450msガード、複数指・切替境界・CANCEL後の待機再計測は単体テストで確認しており、人の指の実測と区別します。輝度の値（過去の0.05を含む）はウィンドウの指定値でバックライトの実測値ではなく、スクリーンショットの画素でも測れません。上の0.2.0の実測値は歴史として残します。
- 端末識別子・接続先・スクリーンショット・生ログは公開リポジトリへ入れていません。実接続や実際の投薬記録は行わず、全操作は架空データです。

## 0.3.0（API モード）の検証状況

操作モックの 0.2.3 までの結果とは別です。0.3.0 の変更（API モード）についてだけ書きます。

- **確認済み（開発機）:** `./gradlew testDebugUnitTest assembleDebug lintDebug` が成功。パネルの単体テスト285件（0.2.3 の112件を含む。失敗0・スキップ0）、lint はエラー0件・警告3件（既存と同じ数）。Mock API の単体テスト120件も成功。
- **確認済み（実機、2026-10-22）:** Hogo Panel 用の Show 5 に、Wi-Fi ADB の接続で debug APK を `adb install -r` で上書き導入し、API モードで起動。`adb reverse tcp:8787 tcp:8787` と `push-config.sh`（`files/api-config.json` が `-rw-------` で置かれることを確認）の後、Mock API への最初の要求が 200 になり、普段・2日前・当日・超過・期限切れ・2種類・3種類・長い薬名・古い・更新できない・再接続が必要・未接続・表示オフの各表示、認証エラー・壊れた JSON・サーバーエラーでの前回の予定の保持と回復、警告を始める日数 3、確認と実施済みの保持を、スクリーンショットで確認しました。ブラウザの画面モックのスイッチをクリックして機器の表示をオンにすると、次の取得で警告が戻ることも確認しました。結果の一覧は [評価記録](calendar-mock/verification.md) を参照してください。
- **確認済み（実機、通信の切断と回復）:** `adb reverse --remove` で通信を切ると「予定を取得できません」を出して前回の警告を続け、切ったままアプリを再起動する（初回の失敗）と「予定を未取得（通信できません）」を出して警告なし、`adb reverse` を戻すと次の取得で回復して状態の行が消えて警告が戻りました。
- **確認済み（実機、片付け）:** `adb reverse --remove`、端末の `files/api-config.json` の削除、Mock の停止の後、アプリを再起動してシナリオの操作モックに戻ることを確認しました。
- **確認済み（開発機、release APK）:** 上の「release APK の検査」。
- **注意:** 実機の評価の大半は 0.2.3 のバージョン名のままの debug APK（このブランチの 0.3.0 への変更の前。差は文書とバージョンだけ）で行いました。その後 0.3.0（versionCode 6）の debug APK を Wi-Fi ADB で入れ直し、API モードでの取得、ブラウザの切り替え欄とカレンダー選択の反映を確かめました（[評価記録](calendar-mock/verification.md)）。
- **未確認:** 実際の 0 時またぎ（単体テストだけ）、`fault=slow` の実機での `TIMEOUT`、長時間の連続動作、肉眼での見え方（状態の行の色など）、release APK の実機への導入。端末のアドレス・シリアル・評価用の秘密の値は公開リポジトリへ入れていません。

## 実機検証結果（2026-10-18）

以下はバージョン0.1.0（時計のみ）の結果です。操作モック0.2.0は含みません。

- 対象: Android 化した Echo Show 5、LineageOS 18.1 / Android 11（API 30）、960×480、32ビット ARM。
- Wi-Fi の TCP ADB 経由で debug APK（0.1.0 / versionCode 1）をインストールし、起動に成功しました。USB と同じ端末であることも確認しています。
- スクリーンショットで時計のみの `HH:mm` 表示、黒背景・カード・コロン、画面内に収まる表示を確認しました。初回の Android 全画面案内は閉じています。
- WindowManager で画面領域960×480、システムバー非表示、`KEEP_SCREEN_ON`、輝度指定0.05を確認しました。これはバックライトの実測値ではありません。
- 65秒の画面録画で `11:20 → 11:21` の分更新、変わった最後の桁の約450msのフリップ、時計全体の画面内移動と連続点灯を確認しました。
- HOMEへ戻るとウィンドウ輝度の指定が解除され、アプリに復帰すると現在時刻の時計と輝度0.05に戻ることを確認しました。アプリのクラッシュログはありませんでした。
- Wi-Fi 経由のアプリログ取得、JDWP のハンドシェイクと `VirtualMachine.Version` の応答を確認し、検証用ポート転送は削除しました。IDE のブレークポイント操作は未検証です。
- ビルド・単体テスト16件は成功、lintはエラー0件・警告3件です。警告はアイコン未設定、Android 12以降のバックアップ設定、向き固定に関するものです。

肉眼での低輝度の読みやすさ、長時間の残像・消費電力、再起動後のWi-Fi接続は未検証です。USBを物理的に外す試験は行っていませんが、導入・起動・ログ・JDWPは全てIPアドレスで選択したTCP接続を使用しました。端末の識別子・IP・スクリーンショットはローカルのGit管理外に保存しています。
