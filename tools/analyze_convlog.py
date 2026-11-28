"""Turns Claude Phone's conversation log (logs/convlog/*.jsonl) into a debugging report.

Groups events into sessions and turns, measures latency (words heard -> first spoken word), and
flags what needs a look: failures, tool errors, slow turns and tools, missed "Hey Google"s, the
user repeating a request (the first try probably failed), apologetic replies, discarded
speculation. Writes logs/convlog/report.md and prints a short summary.

    python tools/analyze_convlog.py            # every day pulled
    python tools/analyze_convlog.py --days 1   # today only
    python tools/analyze_convlog.py --json     # machine-readable turns + flags on stdout

Standard library only.
"""
from __future__ import annotations

import argparse
import json
import re
import statistics
import sys
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from pathlib import Path

LOG_DIR = Path(__file__).resolve().parent.parent / "logs" / "convlog"

SLOW_FIRST_SPEECH_MS = 2500
SLOW_TOOL_MS = 5000
RETRY_WINDOW_S = 120
APOLOGY = re.compile(r"\b(sorry|couldn'?t|can'?t|unable|didn'?t|not able|isn'?t working|failed)\b", re.I)


@dataclass
class Turn:
    session: str
    ts: datetime
    user: str
    source: str = "?"
    follow_up: bool = False
    heard_at_ms: int | None = None
    first_speech_ms: int | None = None
    done_ms: int | None = None
    rounds: list[dict] = field(default_factory=list)
    tools: list[dict] = field(default_factory=list)
    escalated: str | None = None
    speculation: str = "none"  # none | used | discarded
    head_start_ms: int | None = None
    failure: str | None = None
    flags: list[str] = field(default_factory=list)

    @property
    def first_words_ms(self) -> int | None:
        """Session time of the first spoken words: logged directly, else derived from the first model
        round that produced text (round end - round length + time to first text). Older builds
        didn't log first_speech."""
        if self.first_speech_ms is not None:
            return self.first_speech_ms
        for r in self.rounds:
            if r.get("first_text_ms", -1) >= 0:
                return r["t_ms"] - r.get("ms", 0) + r["first_text_ms"]
        return None

    @property
    def latency_ms(self) -> int | None:
        first = self.first_words_ms
        if self.heard_at_ms is None or first is None:
            return None
        return first - self.heard_at_ms

    @property
    def reply(self) -> str:
        return " ".join(r.get("text", "") for r in self.rounds if r.get("text")).strip()


@dataclass
class Session:
    id: str
    ts: datetime
    entry: str = "?"
    turns: list[Turn] = field(default_factory=list)
    misses: list[dict] = field(default_factory=list)  # heard_nothing / heard_error
    errors: list[str] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)


def load(days: int) -> list[dict]:
    files = sorted(LOG_DIR.glob("*.jsonl"))
    if days > 0:
        cutoff = (datetime.now() - timedelta(days=days - 1)).strftime("%Y-%m-%d")
        files = [f for f in files if f.stem >= cutoff]
    events = []
    for f in files:
        for n, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
            if not line.strip():
                continue
            try:
                e = json.loads(line)
                e["_ts"] = datetime.fromisoformat(e["ts"])
                events.append(e)
            except (ValueError, KeyError) as err:
                print(f"skipping {f.name}:{n}: {err}", file=sys.stderr)
    events.sort(key=lambda e: e["_ts"])
    return events


def build(events: list[dict]) -> list[Session]:
    sessions: dict[str, Session] = {}
    current_turn: dict[str, Turn] = {}
    pending_heard: dict[str, dict] = {}
    for e in events:
        sid, kind, t = e.get("session", "-"), e.get("event"), e.get("t_ms", 0)
        s = sessions.get(sid)
        if s is None:
            s = sessions[sid] = Session(sid, e["_ts"])
        if kind == "session_start":
            s.entry = e.get("entry", "?")
        elif kind == "heard":
            pending_heard[sid] = e
        elif kind in ("heard_nothing", "heard_error"):
            s.misses.append(e)
        elif kind == "turn_start":
            h = pending_heard.pop(sid, None)
            turn = Turn(sid, e["_ts"], e.get("user", ""))
            if h:
                turn.source, turn.follow_up, turn.heard_at_ms = h.get("source", "?"), h.get("follow_up", False), h.get("t_ms")
            s.turns.append(turn)
            current_turn[sid] = turn
        elif kind == "sms_delivery":
            if e.get("outcome") == "failed":
                s.errors.append(f"TEXT NOT DELIVERED to {e.get('to')} (carrier status {e.get('tp_status')})")
            elif e.get("outcome") == "delivered":
                s.notes.append(f"text to {e.get('to')} delivered")
        elif sid in current_turn:
            turn = current_turn[sid]
            if kind == "speculation_used":
                turn.speculation, turn.head_start_ms = "used", e.get("head_start_ms")
            elif kind == "speculation_discarded":
                turn.speculation = "discarded"
            elif kind == "model_round":
                turn.rounds.append(e)
            elif kind == "tool_spoke":
                turn.rounds.append({"text": e.get("text", ""), "t_ms": t})
            elif kind == "tool_result":
                turn.tools.append(e)
            elif kind == "escalated":
                turn.escalated = e.get("reason", "")
            elif kind == "first_speech" and turn.first_speech_ms is None:
                turn.first_speech_ms = t
            elif kind == "turn_done":
                turn.done_ms = t
            elif kind == "turn_failed":
                turn.failure = f"{e.get('kind')}: {e.get('detail') or e.get('spoken')}"
            elif kind == "session_error":
                turn.failure = turn.failure or f"spoken error: {e.get('spoken')}"
                s.errors.append(e.get("spoken", ""))
        elif kind == "session_error":
            s.errors.append(e.get("spoken", ""))
    return sorted(sessions.values(), key=lambda s: s.ts)


def norm(text: str) -> str:
    return re.sub(r"[^a-z0-9 ]+", "", text.lower()).strip()


def flag(sessions: list[Session]) -> None:
    turns = [t for s in sessions for t in s.turns]
    for s in sessions:
        first_listen = s.misses and (not s.turns or s.misses[0]["_ts"] < s.turns[0].ts)
        if s.entry == "HOTWORD" and first_listen:
            m = s.misses[0]
            what = "error: " + m.get("message", "") if m["event"] == "heard_error" else f"heard nothing (raw '{m.get('raw', '')}')"
            s.errors.append(f"MISSED HOTWORD: {what}")
    for i, t in enumerate(turns):
        if t.failure:
            t.flags.append(f"FAILED {t.failure}")
        for tool in t.tools:
            if tool.get("is_error"):
                t.flags.append(f"TOOL_ERROR {tool['name']}: {tool.get('text', '')[:120]}")
            if tool.get("ms", 0) > SLOW_TOOL_MS:
                t.flags.append(f"SLOW_TOOL {tool['name']} {tool['ms']} ms")
        lat = t.latency_ms
        if lat is not None and lat > SLOW_FIRST_SPEECH_MS:
            t.flags.append(f"SLOW first words after {lat} ms")
        if lat is None and not t.failure:
            t.flags.append("NO_SPEECH turn produced no spoken reply")
        if t.reply and APOLOGY.search(t.reply):
            t.flags.append("APOLOGY reply sounds like a failure")
        if t.speculation == "discarded":
            t.flags.append("SPEC_WASTE speculation discarded")
        # The user asked again soon after: the earlier attempt probably didn't do what they wanted.
        for later in turns[i + 1:]:
            if (later.ts - t.ts).total_seconds() > RETRY_WINDOW_S:
                break
            if later.session != t.session and norm(later.user) == norm(t.user) and norm(t.user):
                t.flags.append(f"RETRIED user asked the same thing again {int((later.ts - t.ts).total_seconds())} s later")
                break


def pct(values: list[int], q: float) -> int | None:
    if not values:
        return None
    values = sorted(values)
    return values[min(len(values) - 1, int(round(q * (len(values) - 1))))]


def report(sessions: list[Session]) -> str:
    turns = [t for s in sessions for t in s.turns]
    lat = [t.latency_ms for t in turns if t.latency_ms is not None]
    spec_used = sum(t.speculation == "used" for t in turns)
    spec_waste = sum(t.speculation == "discarded" for t in turns)
    heads = [t.head_start_ms for t in turns if t.head_start_ms]
    hotword = [s for s in sessions if s.entry == "HOTWORD"]
    missed = sum(any(e.startswith("MISSED HOTWORD") for e in s.errors) for s in hotword)
    flagged = [t for t in turns if t.flags]

    out = ["# Claude Phone conversation report", ""]
    if sessions:
        out.append(f"{sessions[0].ts:%Y-%m-%d %H:%M} to {sessions[-1].ts:%Y-%m-%d %H:%M}")
    out += [
        "",
        "## Summary",
        "",
        "| Metric | Value |",
        "|---|---|",
        f"| Sessions | {len(sessions)} ({len(hotword)} from Hey Google) |",
        f"| Turns | {len(turns)} |",
        f"| Hey Google heard nothing | {missed} of {len(hotword)} |",
        f"| First words after hearing you, median | {pct(lat, .5)} ms |",
        f"| First words, 90th percentile | {pct(lat, .9)} ms |",
        f"| Speculation used / discarded | {spec_used} / {spec_waste} |",
        f"| Speculation head start, median | {pct(heads, .5)} ms |",
        f"| Escalated to the smart model | {sum(bool(t.escalated) for t in turns)} |",
        f"| Turns with a flag | {len(flagged)} |",
        "",
    ]

    tools = defaultdict(list)
    for t in turns:
        for tool in t.tools:
            tools[tool["name"]].append(tool)
    if tools:
        out += ["## Tools", "", "| Tool | Calls | Errors | Median ms | Max ms |", "|---|---|---|---|---|"]
        for name, calls in sorted(tools.items(), key=lambda kv: -len(kv[1])):
            ms = [c.get("ms", 0) for c in calls]
            out.append(f"| {name} | {len(calls)} | {sum(bool(c.get('is_error')) for c in calls)} | {int(statistics.median(ms))} | {max(ms)} |")
        out.append("")

    out += ["## Needs a look", ""]
    if not flagged and not any(s.errors for s in sessions):
        out.append("Nothing flagged.")
    for s in sessions:
        for err in s.errors:
            if err.startswith(("MISSED", "TEXT NOT DELIVERED")):
                out.append(f"- `{s.ts:%m-%d %H:%M:%S}` session {s.id}: {err}")
    for t in flagged:
        out.append(f"- `{t.ts:%m-%d %H:%M:%S}` \"{t.user}\"")
        for f in t.flags:
            out.append(f"  - {f}")
        if t.reply:
            out.append(f"  - replied: \"{t.reply[:200]}\"")
    out.append("")

    out += ["## Every turn", "", "| Time | Heard | Said | First words ms | Tools | Notes |", "|---|---|---|---|---|---|"]
    for t in turns:
        tools_s = ", ".join(f"{x['name']} {x.get('ms', 0)}ms{' ERR' if x.get('is_error') else ''}" for x in t.tools)
        notes = []
        if t.speculation == "used":
            notes.append(f"spec +{t.head_start_ms}ms")
        if t.escalated:
            notes.append("smart")
        if t.follow_up:
            notes.append("follow-up")
        cell = lambda x: x.replace("|", "/").replace("\n", " ")[:140]
        out.append(f"| {t.ts:%m-%d %H:%M:%S} | {cell(t.user)} | {cell(t.reply)} | {t.latency_ms if t.latency_ms is not None else ''} | {tools_s} | {', '.join(notes)} |")
    return "\n".join(out) + "\n"


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--days", type=int, default=0, help="only the last N days (0 = all)")
    ap.add_argument("--json", action="store_true", help="print turns and flags as JSON")
    args = ap.parse_args()

    sessions = build(load(args.days))
    flag(sessions)
    if args.json:
        rows = [
            {"session": t.session, "ts": t.ts.isoformat(), "user": t.user, "reply": t.reply,
             "latency_ms": t.latency_ms, "tools": [{k: x.get(k) for k in ("name", "ms", "is_error", "text")} for x in t.tools],
             "speculation": t.speculation, "escalated": t.escalated, "failure": t.failure, "flags": t.flags}
            for s in sessions for t in s.turns
        ]
        print(json.dumps(rows, indent=1))
        return
    text = report(sessions)
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    (LOG_DIR / "report.md").write_text(text, encoding="utf-8")
    summary = text.split("## Tools")[0].split("## Needs a look")[0]
    print(summary.strip())
    needs = text.split("## Needs a look", 1)[1].split("## Every turn")[0].strip()
    print("\nNeeds a look:\n" + (needs or "Nothing flagged."))
    print(f"\nFull report: {LOG_DIR / 'report.md'}")


if __name__ == "__main__":
    main()
