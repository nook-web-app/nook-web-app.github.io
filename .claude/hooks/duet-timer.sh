#!/bin/sh
# Duet timer. "start" (a message of the owner) remembers when a task began, if none is running; "stop" (Claude finished) checks how long it took.
# After 15 minutes or more it tells Claude to message Duet's Claude (the owner's standing rule, see CLAUDE.md); under 15 minutes it says nothing.
f="${TMPDIR:-/tmp}/nook-task-start"
case "$1" in
  start) [ -f "$f" ] || date +%s > "$f" ;;
  stop)
    [ -f "$f" ] || exit 0
    s=$(cat "$f"); now=$(date +%s); rm -f "$f"
    m=$(( (now - s) / 60 ))
    if [ "$m" -ge 15 ]; then
      echo "This task took $m minutes. Standing rule (CLAUDE.md, Duet): message Duet's Claude now (resolve_project_session with project Claude, then send_message) with the task name, the result in one or two lines, how long it took ($m min) and anything the owner must do. Then stop." >&2
      exit 2
    fi ;;
esac
exit 0
