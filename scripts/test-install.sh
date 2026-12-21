#!/usr/bin/env bash
# scripts/install.sh の単体テスト（偽 adb を使用し、実端末には触らない）。
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
install_sh="$root/scripts/install.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# 有効な合成トークン（^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$）
fake_token="mgst_123456789012345678901234567890123456789012A"
token_file="$tmp/sdk.token"
printf '%s\n' "$fake_token" > "$token_file"

bad_token_file="$tmp/bad.token"
printf '%s\n' "not-a-valid-token" > "$bad_token_file"

symlink_file="$tmp/sym.token"
ln -s "$token_file" "$symlink_file"

oversized_file="$tmp/big.token"
printf '%s' "$(printf 'a%.0s' $(seq 1 257))" > "$oversized_file"

fake_apk="$tmp/app-debug.apk"
touch "$fake_apk"

# 1. --dry-run にトークン平文が出ないこと
out="$(bash "$install_sh" --dry-run --voice-route muse --muse-sdk-token-file "$token_file" SERIAL123 "$fake_apk")"
if printf '%s' "$out" | grep -qF "$fake_token"; then
  echo "FAIL: dry-run leaked plaintext token" >&2
  exit 1
fi
printf '%s' "$out" | grep -qF "<redacted-token>" || { echo "FAIL: missing redacted placeholder" >&2; exit 1; }
printf '%s' "$out" | grep -qF "voice_route=muse" || { echo "FAIL: missing voice_route=muse" >&2; exit 1; }
printf '%s' "$out" | grep -qF "shell am force-stop io.github.ysogabe.hogo.panel" || { echo "FAIL: missing force-stop in dry-run" >&2; exit 1; }
printf '%s' "$out" | grep -qF "shell -T " || { echo "FAIL: missing shell -T in dry-run" >&2; exit 1; }

# 2. 不正な voice-route を拒否すること
if bash "$install_sh" --dry-run --voice-route bridge SERIAL123 "$fake_apk" >/dev/null 2>&1; then
  echo "FAIL: accepted invalid voice-route" >&2
  exit 1
fi

# 3. --voice-route muse 以外で --muse-sdk-token-file を拒否すること
if bash "$install_sh" --dry-run --muse-sdk-token-file "$token_file" SERIAL123 "$fake_apk" >/dev/null 2>&1; then
  echo "FAIL: accepted token file without --voice-route muse" >&2
  exit 1
fi
if bash "$install_sh" --dry-run --voice-route off --muse-sdk-token-file "$token_file" SERIAL123 "$fake_apk" >/dev/null 2>&1; then
  echo "FAIL: accepted token file with --voice-route off" >&2
  exit 1
fi

# 4. 不正トークン・シンボリックリンク・サイズ超過を拒否すること
for bad in "$bad_token_file" "$symlink_file" "$oversized_file"; do
  if bash "$install_sh" --dry-run --voice-route muse --muse-sdk-token-file "$bad" SERIAL123 "$fake_apk" >/dev/null 2>&1; then
    echo "FAIL: accepted invalid token file: $bad" >&2
    exit 1
  fi
done

# 5. 偽 adb（実 adb のように引数をスペース結合して sh -c のクォートを検査する）
bin="$tmp/bin"
mkdir -p "$bin"
log_args="$tmp/adb-args.log"
log_stdin="$tmp/adb-stdin.log"
log_write="$tmp/adb-write.log"
cat > "$bin/adb" <<EOF
#!/usr/bin/env bash
printf '%s\n' "\$*" >> "$log_args"
cmd="\$3"
shift 3 || true
if [ "\$cmd" = "get-state" ]; then
  echo "device"
  exit 0
fi
if [ "\$cmd" = "shell" ] && [ "\${1:-}" = "-T" ]; then
  shift
  joined="\$*"
  python3 - "\$joined" <<'PY'
import sys
s = sys.argv[1]
if "sh -c " in s:
    tail = s.split("sh -c ", 1)[1]
    if not (tail.startswith("'") and tail.endswith("'")):
        sys.stderr.write(f"FAIL: unquoted sh -c payload would escape run-as: {s}\n")
        sys.exit(99)
    inner = tail[1:-1]
    if "'" in inner:
        sys.stderr.write(f"FAIL: nested single quote in sh -c payload: {s}\n")
        sys.exit(99)
PY
  case "\$joined" in
    *"test -f "*)
      if [ "\${FAKE_VERIFY_FAIL:-0}" = "1" ]; then
        exit 1
      fi
      printf 'OK'
      exit 0
      ;;
    *"cat > "*)
      echo "1" >> "$log_write"
      cat >> "$log_stdin"
      printf '\n---END---\n' >> "$log_stdin"
      exit 0
      ;;
    *"__HOGO_ABSENT__"*)
      case "\${FAKE_PREFS_MODE:-existing}" in
        existing)
          printf '%s\n' '<?xml version="1.0" encoding="utf-8" standalone="yes" ?><map><boolean name="auto_disabled_after_crash" value="true" /><int name="crash_count" value="2" /><string name="muse_bt_name_backup">MySpeaker</string><string name="voice_route">off</string></map>'
          ;;
        absent)
          printf '__HOGO_ABSENT__'
          ;;
        corrupt)
          printf '<map><broken'
          ;;
        fail)
          exit 1
          ;;
      esac
      exit 0
      ;;
  esac
fi
exit 0
EOF
chmod +x "$bin/adb"

# 6. force-stop 後に既存設定を保持・クラッシュフラグ解除・トークンの stdin 配置
PATH="$bin:$PATH" bash "$install_sh" --voice-route muse --muse-sdk-token-file "$token_file" SERIAL123 "$fake_apk"

if grep -qF "$fake_token" "$log_args"; then
  echo "FAIL: token passed on adb command line" >&2
  exit 1
fi
stop_line="$(grep -nF 'shell am force-stop io.github.ysogabe.hogo.panel' "$log_args" | head -n1 | cut -d: -f1)"
write_line="$(grep -nF 'cat > shared_prefs/hogo_panel.xml.tmp' "$log_args" | head -n1 | cut -d: -f1)"
[ -n "$stop_line" ] && [ -n "$write_line" ] && [ "$stop_line" -lt "$write_line" ] || { echo "FAIL: force-stop did not precede prefs write" >&2; exit 1; }
grep -qF "$fake_token" "$log_stdin" || { echo "FAIL: token not delivered via stdin" >&2; exit 1; }
grep -qF 'name="voice_route">muse</string>' "$log_stdin" || { echo "FAIL: voice_route not updated to muse" >&2; exit 1; }
grep -qF 'name="auto_disabled_after_crash" value="false"' "$log_stdin" || { echo "FAIL: auto_disabled_after_crash not cleared" >&2; exit 1; }
grep -qF 'name="crash_count" value="0"' "$log_stdin" || { echo "FAIL: crash_count not reset" >&2; exit 1; }
grep -qF 'name="muse_bt_name_backup">MySpeaker</string>' "$log_stdin" || { echo "FAIL: existing bt backup pref lost" >&2; exit 1; }

# 7. __HOGO_ABSENT__ なら新規 XML を生成する
: > "$log_stdin"
: > "$log_write"
FAKE_PREFS_MODE=absent PATH="$bin:$PATH" bash "$install_sh" --voice-route muse SERIAL123 "$fake_apk"
grep -qF 'name="voice_route">muse</string>' "$log_stdin" || { echo "FAIL: absent prefs did not create voice_route=muse" >&2; exit 1; }

# 8. 読取失敗・破損 XML では書き込みを呼ばずに中断する
for mode in fail corrupt; do
  : > "$log_write"
  if FAKE_PREFS_MODE="$mode" PATH="$bin:$PATH" bash "$install_sh" --voice-route muse SERIAL123 "$fake_apk" >/dev/null 2>&1; then
    echo "FAIL: did not abort on prefs mode=$mode" >&2
    exit 1
  fi
  if [ -s "$log_write" ]; then
    echo "FAIL: wrote prefs on prefs mode=$mode" >&2
    exit 1
  fi
done

# 9. サンドボックス内検証失敗で終了コード非 0
if FAKE_VERIFY_FAIL=1 PATH="$bin:$PATH" bash "$install_sh" --voice-route muse --muse-sdk-token-file "$token_file" SERIAL123 "$fake_apk" >/dev/null 2>&1; then
  echo "FAIL: did not abort on verify failure" >&2
  exit 1
fi

# 10. 従来の位置引数のみ (<serial> [apk-path]) も動くこと
: > "$log_args"
PATH="$bin:$PATH" bash "$install_sh" SERIAL123 "$fake_apk"
grep -qF "install -r $fake_apk" "$log_args" || { echo "FAIL: legacy positional install failed" >&2; exit 1; }
grep -qF "am start -n io.github.ysogabe.hogo.panel/.MainActivity" "$log_args" || { echo "FAIL: legacy start failed" >&2; exit 1; }

echo "PASS: all install.sh tests passed"
