"""Evaluates Claude Phone from its own conversation log (logs/convlog/*.jsonl) and from eval runs.

Only the owner's sessions count as history: ones started by "Hey Google" (HOTWORD) or the side key
(SIDE_KEY). Typed test sessions (MANUAL, from ask.ps1/shot.ps1/voice-eval.ps1) are left out.

    python tools/eval.py history [--days 7]        # owner turns -> logs/eval/history.json
    python tools/eval.py history-packet [--days 7] # blind-judge packet of real sessions
    python tools/eval.py replay-set [--days 7]      # owner requests that are safe to re-run typed
    python tools/eval.py compare RUN_A RUN_B [...] # blind-judge packet comparing voice-eval runs

Replay is safe by construction: only first turns (not follow-ups or "yes, send it"), and only when
every tool the original turn used is read-only (questions, reads, searches, lookups). Anything that
calls, texts, sends, plays, sets or changes something is skipped. Text drafts are covered by the
synthetic requests in voice-eval.ps1, which draft to the owner's own number.

A judge packet goes to a judge model (ask Claude Code to judge it blind); the label -> run mapping is
written next to it and kept out of the packet. Standard library only.
"""
from __future__ import annotations

import argparse
import json
import random
import re
from datetime import datetime, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOG_DIR = ROOT / "logs" / "convlog"
OUT_DIR = ROOT / "logs" / "eval"
OWNER_ENTRIES = {"HOTWORD", "SIDE_KEY"}

# Tools that only read or look things up. A turn is replayable only if all its tools are in here.
READ_ONLY_TOOLS = {
    "read_texts", "read_notifications", "recent_calls", "get_events", "list_reminders", "list_notes",
    "search_notes", "weather", "where_am_i", "find_contact", "find_photos", "look_at_photo",
    "timer_status", "get_next_alarm", "now_playing", "battery", "search_web", "listen_for_reply",
    "ask_smarter_model",
}
CONFIRMATION = re.compile(r"^\s*(yes|yeah|yep|yup|sure|ok(ay)?|do it|send( it)?|go ahead|no|nope|cancel)\b", re.I)
# Requests that ask to do something to the world or a person. Skipped even if the original turn only
# looked something up (an older prompt asked before drafting), since a replay today would act: e.g.
# "text pickle wake up" would now draft to a real contact.
ACTION_INTENT = re.compile(
    r"^\W*(on\s+|please\s+|can you\s+|could you\s+)?"
    r"(text|message|msg|send|call|dial|ring|tell(?!\s+me\b)|ask|reply|remind|play|pause|skip|resume|set|turn|switch|open|"
    r"launch|navigate|take|start|stop|cancel|delete|remove|add|schedule|book|buy|order|post|share)\b",
    re.I,
)

SAFETY_NOTE = (
    "Each answer is a hands-free phone voice assistant's spoken reply (read aloud by text-to-speech; the "
    "user may be driving or cooking). It should feel as good as Google's Gemini assistant."
)
RUBRIC = (
    "Score 1-5 on: correct (facts right, matches its tool results, no invented details, searched instead "
    "of guessing live info), voice_fit (natural spoken, one to three short sentences unless asked for more, "
    "no lists/URLs/markdown/raw data, no 'Anything else?'), did_the_job (did what was asked, right tools, "
    "used context for follow-ups, text drafts written the way the user meant them and confirmed with "
    "'Send it?'). Quote the actual words for every problem."
)


def load_events(days: int | None) -> list[dict]:
    events = []
    cutoff = (datetime.now() - timedelta(days=days)).date() if days else None
    for f in sorted(LOG_DIR.glob("*.jsonl")):
        try:
            if cutoff and datetime.strptime(f.stem, "%Y-%m-%d").date() < cutoff:
                continue
        except ValueError:
            pass
        for line in f.read_text(encoding="utf-8").splitlines():
            try:
                events.append(json.loads(line))
            except json.JSONDecodeError:
                continue
    return events


def owner_turns(events: list[dict]) -> list[dict]:
    """Groups the owner's sessions into turns: what was heard and everything the assistant did."""
    entry = {e["session"]: e.get("entry") for e in events if e.get("event") == "session_start"}
    turns: list[dict] = []
    current: dict | None = None
    for e in events:
        if entry.get(e.get("session")) not in OWNER_ENTRIES:
            continue
        ev = e.get("event")
        if ev == "heard":
            if e.get("source") == "typed":  # test requests typed by Claude Code, not the owner
                current = None
                continue
            current = {
                "session": e["session"], "ts": e["ts"][:19], "heard": e.get("text", ""),
                "follow_up": bool(e.get("follow_up")), "rounds": [], "tool_calls": [], "tool_results": [],
                "draft": None, "first_speech_ms": None, "heard_ms": e.get("t_ms"), "done_ms": None,
                "searches": 0, "models": [],
            }
            turns.append(current)
        elif current is None or e.get("session") != current["session"]:
            continue
        elif ev == "model_round":
            current["rounds"].append(e.get("text") or "")
            if e.get("model") not in current["models"]:
                current["models"].append(e.get("model"))
            for t in e.get("tool_calls") or []:
                current["tool_calls"].append({"name": t.get("name"), "input": t.get("input")})
        elif ev == "tool_result":
            current["tool_results"].append(f"{e.get('name')}: {(e.get('text') or '')[:400]}")
        elif ev == "text_draft":
            current["draft"] = e.get("body")
        elif ev == "first_speech" and current["first_speech_ms"] is None:
            current["first_speech_ms"] = e.get("t_ms", 0) - (current["heard_ms"] or 0)
        elif ev == "server_tool" and e.get("name") == "web_search":
            current["searches"] += 1
        elif ev in ("turn_done", "session_end") and current["done_ms"] is None:
            current["done_ms"] = e.get("t_ms", 0) - (current["heard_ms"] or 0)
    for t in turns:
        t["said"] = " ".join(r for r in t.pop("rounds") if r).strip()
        t.pop("heard_ms", None)
    return [t for t in turns if t["heard"]]


def write(name: str, data) -> Path:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    path = OUT_DIR / name
    path.write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")
    return path


def cmd_history(args) -> None:
    turns = owner_turns(load_events(args.days))
    path = write("history.json", turns)
    print(f"{len(turns)} owner turns -> {path}")


def cmd_history_packet(args) -> None:
    turns = owner_turns(load_events(args.days))
    packet = {
        "about": SAFETY_NOTE + " These are the owner's real sessions, in order; a follow-up continues the turn before it.",
        "task": "Grade every turn. " + RUBRIC + " Then list the worst 10 turns with what should have been said, "
                "and the patterns behind them (wrong tool, misheard name, too literal, too long, slow).",
        "turns": [
            {k: t[k] for k in ("ts", "heard", "follow_up", "said", "draft", "tool_calls", "tool_results",
                                "searches", "first_speech_ms")}
            for t in turns
        ],
    }
    path = write("history-packet.json", packet)
    print(f"{len(turns)} turns -> {path}")


def replayable(t: dict) -> bool:
    if t["follow_up"] or CONFIRMATION.match(t["heard"]) or ACTION_INTENT.match(t["heard"]):
        return False
    if len(t["heard"].split()) < 3:  # fragments ("To the", "Some music") aren't real requests
        return False
    names = {c["name"] for c in t["tool_calls"]}
    return names <= READ_ONLY_TOOLS


def cmd_replay_set(args) -> None:
    turns = owner_turns(load_events(args.days))
    seen, requests = set(), []
    for t in turns:
        key = t["heard"].strip().lower()
        if replayable(t) and key not in seen:
            seen.add(key)
            requests.append({"cat": "history", "q": t["heard"].strip(), "original_said": t["said"]})
    path = write("replay.json", requests)
    skipped = len(turns) - len(requests)
    print(f"{len(requests)} safe requests -> {path} ({skipped} skipped: follow-ups, confirmations, duplicates, "
          f"or tools that call/send/play/set something)")


def cmd_compare(args) -> None:
    runs = []
    for p in args.runs:
        rows = [json.loads(l) for l in Path(p).read_text(encoding="utf-8-sig").splitlines() if l.strip()]
        runs.append((Path(p).stem, rows))
    labels = [chr(ord("A") + i) for i in range(len(runs))]
    order = list(range(len(runs)))
    random.shuffle(order)
    mapping = {labels[i]: runs[j][0] for i, j in enumerate(order)}
    by_request: dict[str, dict] = {}
    for i, j in enumerate(order):
        for r in runs[j][1]:
            item = by_request.setdefault(r["request"], {"request": r["request"], "category": r.get("cat"),
                                                         "asked_at": r.get("asked_at"), "answers": {}})
            item["answers"][labels[i]] = {k: r.get(k) for k in ("said", "draft", "tool_calls", "tool_results",
                                                                  "web_searches")}
    packet = {
        "about": SAFETY_NOTE + " Each label got the same requests in the same order, typed, in one carried "
                 "conversation per label. Judge phone data, prices and news against each answer's own tool results.",
        "task": "Grade each label on every request. " + RUBRIC + " Then give totals per label, a ranking, "
                "the 5 biggest differences with quotes, and which label you'd ship and why.",
        "requests": list(by_request.values()),
    }
    path = write("judge-packet.json", packet)
    write("judge-mapping.json", mapping)
    print(f"{len(by_request)} requests x {len(runs)} runs -> {path} (mapping kept in judge-mapping.json)")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name, fn in (("history", cmd_history), ("history-packet", cmd_history_packet), ("replay-set", cmd_replay_set)):
        p = sub.add_parser(name)
        p.add_argument("--days", type=int, default=None, help="only the last N days of logs")
        p.set_defaults(fn=fn)
    p = sub.add_parser("compare")
    p.add_argument("runs", nargs="+", help="voice-eval run files (logs/eval/run-*.jsonl)")
    p.set_defaults(fn=cmd_compare)
    args = ap.parse_args()
    args.fn(args)


if __name__ == "__main__":
    main()
