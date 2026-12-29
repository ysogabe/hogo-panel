#!/usr/bin/env bash
# Hogo Panel の debug APK を、シリアルを明示した 1 台の端末へ導入して起動する。
# 使い方:
#   scripts/install.sh [options] <serial> [apk-path]
#   options:
#     --voice-route off|muse            shared_prefs/hogo_panel.xml の voice_route を更新
#     --muse-sdk-token-file <file>      SDK トークンを標準入力経由で files/muse/sdk_token.in へ配置
#     --dry-run                         実行せずコマンドを表示（トークンは伏せ字）
set -euo pipefail

usage() {
  echo "usage: $0 [--voice-route off|muse] [--muse-sdk-token-file <file>] [--dry-run] <adb-serial> [apk-path]" >&2
  echo "serial is required. List candidates with: adb devices -l" >&2
  exit 2
}

voice_route=""
token_file=""
dry_run=0
positionals=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --voice-route)
      [ "$#" -ge 2 ] || usage
      voice_route="$2"
      shift 2
      ;;
    --muse-sdk-token-file)
      [ "$#" -ge 2 ] || usage
      token_file="$2"
      shift 2
      ;;
    --dry-run)
      dry_run=1
      shift
      ;;
    --help|-h)
      usage
      ;;
    --)
      shift
      while [ "$#" -gt 0 ]; do
        positionals+=("$1")
        shift
      done
      ;;
    -*)
      echo "unknown option: $1" >&2
      usage
      ;;
    *)
      positionals+=("$1")
      shift
      ;;
  esac
done

if [ "${#positionals[@]}" -lt 1 ] || [ "${#positionals[@]}" -gt 2 ] || [ -z "${positionals[0]}" ]; then
  usage
fi

if [ -n "$voice_route" ] && [ "$voice_route" != "off" ] && [ "$voice_route" != "muse" ]; then
  echo "invalid --voice-route: must be 'off' or 'muse'" >&2
  exit 2
fi

if [ -n "$token_file" ] && [ "$voice_route" != "muse" ]; then
  echo "--muse-sdk-token-file requires --voice-route muse" >&2
  exit 2
fi

serial="${positionals[0]}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
apk="${positionals[1]:-$root/app/build/outputs/apk/debug/app-debug.apk}"
package="io.github.ysogabe.hogo.panel"

token_value=""
if [ -n "$token_file" ]; then
  if [ -L "$token_file" ] || [ ! -f "$token_file" ]; then
    echo "token file must be a regular non-symlink file: $token_file" >&2
    exit 2
  fi
  size="$(wc -c < "$token_file" | tr -d '[:space:]')"
  if [ "$size" -gt 256 ]; then
    echo "token file exceeds 256 bytes" >&2
    exit 2
  fi
  token_value="$(tr -d '\r\n' < "$token_file")"
  if ! printf '%s' "$token_value" | grep -Eq '^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$'; then
    echo "token file does not match expected SDK token format" >&2
    exit 2
  fi
fi

prefs_read_cmd="run-as $package sh -c 'if [ -f shared_prefs/hogo_panel.xml ]; then cat shared_prefs/hogo_panel.xml; else printf __HOGO_ABSENT__; fi'"
prefs_write_cmd="run-as $package sh -c 'umask 077; mkdir -p shared_prefs && cat > shared_prefs/hogo_panel.xml.tmp && mv shared_prefs/hogo_panel.xml.tmp shared_prefs/hogo_panel.xml'"
prefs_verify_cmd="run-as $package sh -c 'test -f shared_prefs/hogo_panel.xml && printf OK'"
token_write_cmd="run-as $package sh -c 'umask 077; mkdir -p files/muse && cat > files/muse/sdk_token.in.tmp && mv files/muse/sdk_token.in.tmp files/muse/sdk_token.in'"
token_verify_cmd="run-as $package sh -c 'test -f files/muse/sdk_token.in && printf OK'"

if [ "$dry_run" -eq 1 ]; then
  echo "[dry-run] adb -s $serial get-state"
  echo "[dry-run] adb -s $serial install -r $apk"
  if [ -n "$voice_route" ] || [ -n "$token_file" ]; then
    echo "[dry-run] adb -s $serial shell am force-stop $package"
  fi
  if [ -n "$voice_route" ]; then
    echo "[dry-run] adb -s $serial shell -T \"$prefs_write_cmd\" (voice_route=$voice_route)"
  fi
  if [ -n "$token_file" ]; then
    echo "[dry-run] adb -s $serial shell -T \"$token_write_cmd\" < <redacted-token>"
  fi
  echo "[dry-run] adb -s $serial shell am start -n $package/.MainActivity"
  exit 0
fi

command -v adb >/dev/null 2>&1 || { echo "adb not found in PATH" >&2; exit 1; }
[ -f "$apk" ] || { echo "APK not found: $apk (run ./gradlew assembleDebug first)" >&2; exit 1; }

state="$(adb -s "$serial" get-state 2>&1 || true)"
if [ "$state" != "device" ]; then
  echo "device '$serial' is not ready (state: $state)" >&2
  exit 1
fi

adb -s "$serial" install -r "$apk"

if [ -n "$voice_route" ] || [ -n "$token_file" ]; then
  adb -s "$serial" shell am force-stop "$package" < /dev/null
fi

if [ -n "$voice_route" ]; then
  existing_xml="$(adb -s "$serial" shell -T "$prefs_read_cmd" < /dev/null)"
  updated_xml="$(EXISTING_XML="$existing_xml" VOICE_ROUTE="$voice_route" python3 - <<'PY'
import os
import sys
import xml.etree.ElementTree as ET

raw = os.environ.get("EXISTING_XML", "").strip()
route = os.environ["VOICE_ROUTE"]
if raw == "__HOGO_ABSENT__":
    root = ET.Element("map")
else:
    if not raw:
        sys.stderr.write("failed to read existing shared_prefs/hogo_panel.xml (empty output)\n")
        sys.exit(1)
    try:
        root = ET.fromstring(raw)
    except ET.ParseError as exc:
        sys.stderr.write(f"failed to parse existing shared_prefs/hogo_panel.xml: {exc}\n")
        sys.exit(1)
    if root.tag != "map":
        sys.stderr.write(f"unexpected root tag in shared_prefs/hogo_panel.xml: {root.tag}\n")
        sys.exit(1)

def set_string(name: str, value: str) -> None:
    for elem in root.findall("string"):
        if elem.attrib.get("name") == name:
            elem.text = value
            return
    elem = ET.SubElement(root, "string", {"name": name})
    elem.text = value

def set_bool(name: str, value: bool) -> None:
    text = "true" if value else "false"
    for elem in root.findall("boolean"):
        if elem.attrib.get("name") == name:
            elem.attrib["value"] = text
            return
    ET.SubElement(root, "boolean", {"name": name, "value": text})

def set_int(name: str, value: int) -> None:
    text = str(value)
    for elem in root.findall("int"):
        if elem.attrib.get("name") == name:
            elem.attrib["value"] = text
            return
    ET.SubElement(root, "int", {"name": name, "value": text})

set_string("voice_route", route)
if route == "muse":
    set_bool("auto_disabled_after_crash", False)
    set_int("crash_count", 0)

print('<?xml version="1.0" encoding="utf-8" standalone="yes" ?>')
print(ET.tostring(root, encoding="unicode"))
PY
)"
  # adb exec-in は stdin EOF で接続を閉じて mv 前に中断するため shell -T を使う。
  printf '%s\n' "$updated_xml" | adb -s "$serial" shell -T "$prefs_write_cmd"
  verify_prefs="$(adb -s "$serial" shell -T "$prefs_verify_cmd" < /dev/null)"
  if [ "$verify_prefs" != "OK" ]; then
    echo "failed to verify shared_prefs/hogo_panel.xml inside app sandbox" >&2
    exit 1
  fi
fi

if [ -n "$token_file" ]; then
  # コマンド行へトークンを載せず、標準入力経由で一時ファイルへ書いてから mv する。
  printf '%s' "$token_value" | adb -s "$serial" shell -T "$token_write_cmd"
  verify_token="$(adb -s "$serial" shell -T "$token_verify_cmd" < /dev/null)"
  if [ "$verify_token" != "OK" ]; then
    echo "failed to verify files/muse/sdk_token.in inside app sandbox" >&2
    exit 1
  fi
fi

adb -s "$serial" shell am start -n "$package/.MainActivity"
