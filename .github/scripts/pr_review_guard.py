"""Decide whether a workflow run should review a PR and pin its head SHA."""
from __future__ import annotations

import json
import os
import subprocess
import sys

WRITE_ASSOCIATIONS = {"OWNER", "MEMBER", "COLLABORATOR"}
AUTO_ACTIONS = {"opened", "reopened", "ready_for_review"}
BASE_BRANCH = "develop"


def _trigger(pr_number, manual, skip_reason, summary_only=False):
    return {
        "pr_number": pr_number,
        "manual": manual,
        "skip_reason": skip_reason,
        "summary_only": summary_only,
    }


def _skip(reason):
    return _trigger(None, False, reason)


def trigger_from_event(event_name: str, event: dict) -> dict:
    if event_name == "pull_request":
        action = event.get("action")
        if action not in AUTO_ACTIONS:
            return _skip(f"pull_request action '{action}' is not a review trigger")
        number = event.get("number")
        if not isinstance(number, int):
            return _skip("pull_request event has no PR number")
        return _trigger(number, False, None)

    if event_name == "issue_comment":
        if event.get("action") != "created":
            return _skip("comment was not newly created")
        issue = event.get("issue") or {}
        comment = event.get("comment") or {}
        if not issue.get("pull_request"):
            return _skip("comment is not on a pull request")
        if str(comment.get("body") or "").strip() != "/review":
            return _skip("comment is not a /review command")
        if comment.get("author_association") not in WRITE_ASSOCIATIONS:
            return _skip("commenter does not have write access")
        number = issue.get("number")
        if not isinstance(number, int):
            return _skip("comment event has no PR number")
        return _trigger(number, True, None)

    if event_name == "workflow_dispatch":
        raw = (event.get("inputs") or {}).get("pr")
        try:
            number = int(str(raw).strip())
        except (TypeError, ValueError):
            return _skip(f"dispatch input 'pr' is not an integer: {raw!r}")
        # workflow_dispatch has no inline-comment tooling, so it is summary-only.
        return _trigger(number, True, None, summary_only=True)

    return _skip(f"unsupported event '{event_name}'")


def _result(review, reason, pr_number=None, head_sha=None, summary_only=False):
    return {
        "review": review,
        "reason": reason,
        "pr_number": pr_number,
        "head_sha": head_sha,
        "summary_only": summary_only,
    }


def decide(trigger: dict, pr: dict | None, repo: str) -> dict:
    number = trigger.get("pr_number")
    if trigger.get("skip_reason"):
        return _result(False, trigger["skip_reason"], number)
    if pr is None:
        return _result(False, "PR data unavailable", number)
    if pr.get("state") != "open":
        return _result(False, "PR is not open", number)
    if pr.get("merged"):
        return _result(False, "PR is already merged", number)
    if (pr.get("base") or {}).get("ref") != BASE_BRANCH:
        return _result(False, f"PR base is not {BASE_BRANCH}", number)
    head = pr.get("head") or {}
    head_repo = head.get("repo")
    if not head_repo or head_repo.get("full_name") != repo:
        return _result(False, "PR head is from a fork or deleted repository", number)
    manual = bool(trigger.get("manual"))
    if pr.get("draft") and not manual:
        return _result(False, "PR is a draft", number)
    sha = head.get("sha")
    if not sha or not isinstance(sha, str):
        return _result(False, "PR head SHA missing", number)
    summary_only = bool(trigger.get("summary_only"))
    return _result(True, "eligible", number, sha, summary_only)


def _write_output(result: dict) -> None:
    lines = []
    for key in ("review", "reason", "pr_number", "head_sha", "summary_only"):
        value = result[key]
        if isinstance(value, bool):
            value = "true" if value else "false"
        elif value is None:
            value = ""
        value = " ".join(str(value).splitlines())
        value = "".join(c for c in value if c.isprintable())
        lines.append(f"{key}={value}")
    text = "\n".join(lines) + "\n"
    path = os.environ.get("GITHUB_OUTPUT")
    if path:
        with open(path, "a", encoding="utf-8") as f:
            f.write(text)
    else:
        sys.stdout.write(text)


def main() -> int:
    event_name = os.environ.get("GITHUB_EVENT_NAME", "")
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    try:
        with open(os.environ["GITHUB_EVENT_PATH"], encoding="utf-8") as f:
            event = json.load(f)
        trigger = trigger_from_event(event_name, event)
        pr = None
        if not trigger["skip_reason"]:
            out = subprocess.run(
                ["gh", "api", f"repos/{repo}/pulls/{trigger['pr_number']}"],
                check=True, capture_output=True, text=True,
            )
            pr = json.loads(out.stdout)
        result = decide(trigger, pr, repo)
    except Exception as e:  # noqa: BLE001 - guard must always exit 0
        result = _result(False, f"guard error: {type(e).__name__}")
    _write_output(result)
    print(f"review={result['review']} reason={result['reason']}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
