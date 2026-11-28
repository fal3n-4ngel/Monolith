#!/usr/bin/env python3
"""Update src/main/resources/apps.json for a new app or new events on an existing app."""

import argparse
import json
import re
import sys
from pathlib import Path


def split_items(raw: str) -> list[str]:
    if not raw:
        return []
    parts = re.split(r"[,\n]+", raw)
    return [p.strip() for p in parts if p.strip() and p.strip() != "_No response_"]


def parse_issue_body(body: str) -> dict[str, str]:
    """Extract ### Heading -> value pairs from a GitHub Issue Form body."""
    sections: dict[str, list[str]] = {}
    current: str | None = None
    for line in body.splitlines():
        if line.startswith("### "):
            current = line[4:].strip().lower()
            sections[current] = []
        elif current is not None:
            sections[current].append(line)
    return {k: "\n".join(v).strip() for k, v in sections.items()}


def update_apps_json(
    apps_path: Path,
    app_id: str,
    domain: str,
    events: list[str],
    readback_reports: list[str],
) -> bool:
    data = json.loads(apps_path.read_text(encoding="utf-8"))
    apps: list[dict] = data.setdefault("apps", [])

    app_id_clean = app_id.strip().lower()
    domain_clean = domain.strip().lower()
    if not app_id_clean or not domain_clean or not events:
        raise ValueError("app_id, domain, and at least one event are required")

    target = next((a for a in apps if a.get("id") == app_id_clean), None)
    if target is None:
        target = {"id": app_id_clean}
        if readback_reports:
            target["readback"] = {"reports": list(dict.fromkeys(readback_reports))}
        target["events"] = {domain_clean: list(dict.fromkeys(events))}
        apps.append(target)
        changed = True
    else:
        changed = False
        if readback_reports:
            readback = target.setdefault("readback", {})
            existing_reports = readback.setdefault("reports", [])
            for r in readback_reports:
                if r not in existing_reports:
                    existing_reports.append(r)
                    changed = True

        app_events = target.setdefault("events", {})
        domain_events = app_events.setdefault(domain_clean, [])
        existing_names = {e.split(":", 1)[0].strip().upper() for e in domain_events}
        for ev in events:
            ev_name = ev.split(":", 1)[0].strip().upper()
            if ev_name not in existing_names:
                domain_events.append(ev)
                existing_names.add(ev_name)
                changed = True

    if changed:
        apps_path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    return changed


def main() -> int:
    parser = argparse.ArgumentParser(description="Register an app or events in apps.json")
    parser.add_argument("--apps-file", default="src/main/resources/apps.json")
    parser.add_argument("--app-id", default="")
    parser.add_argument("--domain", default="")
    parser.add_argument("--events", default="")
    parser.add_argument("--readback-reports", default="")
    parser.add_argument("--issue-body-file", default="")
    args = parser.parse_args()

    app_id = args.app_id
    domain = args.domain
    events_raw = args.events
    reports_raw = args.readback_reports

    if args.issue_body_file:
        body = Path(args.issue_body_file).read_text(encoding="utf-8")
        fields = parse_issue_body(body)
        app_id = fields.get("app id", app_id)
        domain = fields.get("domain", domain)
        events_raw = fields.get("events", events_raw)
        reports_raw = fields.get("readback reports", reports_raw)

    events = split_items(events_raw)
    reports = split_items(reports_raw)

    changed = update_apps_json(Path(args.apps_file), app_id, domain, events, reports)
    print(f"app_id={app_id.strip().lower()} domain={domain.strip().lower()} changed={changed}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"Error: {exc}", file=sys.stderr)
        raise SystemExit(1)
