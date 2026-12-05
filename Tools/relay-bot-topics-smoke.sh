#!/usr/bin/env bash
# Bot topics smoke (docs/relay/BOT-TOPICS.md): one "New Chat" send becomes a topic, the scripted bot answers in its
# thread and names it, the bridge applies the title. Debug build on an emulator, Relay logged in as the person.
#
#   Tools/relay-bot-topics-smoke.sh --bot-token-file <tgw-smoke token> [--person bob] [--serial emulator-5554]
#       [--ios-tools ~/Developer/relay-calls-integration/ios-bottopics/tools] [--force] [--text "Plan a trip"]
#
# Before running: open the scripted bot's DM on the device, "New Chat" tab selected, keyboard hidden.
# --force turns the debug override on for that bot (DEBUG_AGENT op=bot-topics), otherwise the learned style decides.
# Tokens are read from files and never printed.
set -euo pipefail

SERIAL=emulator-5554 PERSON=bob TOKEN="" FORCE=0 TEXT="Smoke topic $(date +%H%M%S)"
TOOLS="$HOME/Developer/relay-calls-integration/ios-bottopics/tools"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --bot-token-file) TOKEN="$2"; shift 2 ;;
    --person) PERSON="$2"; shift 2 ;;
    --serial) SERIAL="$2"; shift 2 ;;
    --ios-tools) TOOLS="$2"; shift 2 ;;
    --force) FORCE=1; shift ;;
    --text) TEXT="$2"; shift 2 ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
[[ -n "$TOKEN" ]] || { echo "--bot-token-file is required" >&2; exit 2; }
ADB=(adb -s "$SERIAL")
PKG=org.relaychat.android.debug
pass=0 fail=0
check() { if eval "$2"; then echo "PASS $1"; pass=$((pass + 1)); else echo "FAIL $1"; fail=$((fail + 1)); fi; }

answer() { # DEBUG_AGENT op=bot-topics answer
  local rid="bt$RANDOM"
  "${ADB[@]}" shell am broadcast -a org.relaychat.DEBUG_AGENT -p "$PKG" --es op bot-topics --es rid "$rid" "$@" >/dev/null
  sleep 1.5
  "${ADB[@]}" shell run-as "$PKG" cat "files/relay-agent-$rid.json"
}

if [[ $FORCE -eq 1 ]]; then
  BOT=$(python3 -c "import json,sys,urllib.request;t=open(sys.argv[1]).read().strip();r=urllib.request.Request('http://127.0.0.1:8065/api/v4/users/me',headers={'Authorization':'Bearer '+t});print(json.load(urllib.request.urlopen(r))['username'])" "$TOKEN")
  answer --es mode on --es bot "$BOT" >/dev/null
  sleep 3
fi
STATE=$(answer)
check "the bot's DM is a forum" "echo '$STATE' | grep -q '\"forums\":\\[\"'"

LOG=$(mktemp)
python3 "$TOOLS/relay_bot_topics_smoke.py" serve --bot-token-file "$TOKEN" --person "$PERSON" --serve-for 60 >"$LOG" 2>&1 &
SERVE=$!
trap 'kill $SERVE 2>/dev/null || true; rm -f "$LOG"' EXIT
sleep 2
"${ADB[@]}" logcat -c
"${ADB[@]}" shell input tap 330 1425
sleep 1
"${ADB[@]}" shell input text "$(echo "$TEXT" | sed 's/ /%s/g')"
sleep 0.8
SEND=""
for attempt in 1 2 3; do
  "${ADB[@]}" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  SEND=$("${ADB[@]}" shell cat /sdcard/ui.xml | grep -o 'content-desc="Send"[^>]*bounds="\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]"' | grep -o '\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]' | head -1 || true)
  [[ -n "$SEND" ]] && break
  sleep 1
done
if [[ -z "$SEND" ]]; then
  echo "FAIL no Send button on screen (open the bot's DM, New Chat)"; exit 1
else
  read -r x1 y1 x2 y2 <<<"$(echo "$SEND" | tr '[],' '   ')"
  "${ADB[@]}" shell input tap $((x2 - 46)) $(((y1 + y2) / 2)) # the icon sits at the right edge of the view
fi
sleep 14
LC=$("${ADB[@]}" logcat -d)
check "the send created a topic with the root's id" "echo \"\$LC\" | grep -q 'RelayBotTopics: topic [0-9]* created by sending'"
check "the bot typed into the topic (thread follow mirrored)" "echo \"\$LC\" | grep -q 'RelayThreadFollow: agent: turn on'"
check "the bot's title arrived live" "echo \"\$LC\" | grep -q 'RelayBotTopics: title of '"
check "the bot answered in the topic's thread" "grep -q '\"new_topic\": true' '$LOG'"
TITLES=$(python3 "$TOOLS/relay_bot_topics_smoke.py" titles --bot-token-file "$TOKEN" --person "$PERSON")
FIRST=$(echo "$TEXT" | awk '{print toupper(substr($1,1,1)) substr($1,2)}')
check "the server plugin stores the title" "echo \"\$TITLES\" | grep -q '\"title\": \"$FIRST'"
echo "passed $pass, failed $fail"
[[ $fail -eq 0 ]]
