"""Collect the previous automated PR review into a JSON file for re-review."""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile

WRITE_ASSOCIATIONS = {"OWNER", "MEMBER", "COLLABORATOR"}
BOT_REST = "github-actions[bot]"
BOT_GRAPHQL = "github-actions"
SUMMARY_MARKER = re.compile(r"^<!-- pr-review:summary sha=([0-9a-f]{7,40}) -->")

QUERY = """
query($owner: String!, $name: String!, $number: Int!) {
  repository(owner: $owner, name: $name) {
    pullRequest(number: $number) {
      reviewThreads(first: 100) {
        nodes {
          isResolved
          path
          line
          comments(first: 50) {
            nodes {
              author { login }
              authorAssociation
              body
              url
            }
          }
        }
      }
    }
  }
}
"""


def _login(comment: dict) -> str:
    return str((comment.get("author") or {}).get("login") or "")


def build_history(issue_comments: list, threads: list) -> dict:
    summaries = []
    for c in issue_comments:
        if (c.get("user") or {}).get("login") != BOT_REST:
            continue
        body = c.get("body") or ""
        first_line = body.split("\n", 1)[0].rstrip("\r")
        m = SUMMARY_MARKER.match(first_line)
        if not m:
            continue
        summaries.append({
            "sha": m.group(1),
            "created_at": c.get("created_at"),
            "url": c.get("html_url"),
            "body": body,
        })
    summaries.sort(key=lambda s: s["created_at"] or "")

    out_threads = []
    for t in threads:
        comments = (t.get("comments") or {}).get("nodes") or []
        if not comments or _login(comments[0]) != BOT_GRAPHQL:
            continue
        replies = [
            {"author": _login(c), "body": c.get("body") or ""}
            for c in comments[1:]
            if _login(c) != BOT_GRAPHQL
            and c.get("authorAssociation") in WRITE_ASSOCIATIONS
        ]
        out_threads.append({
            "path": t.get("path"),
            "line": t.get("line"),
            "resolved": bool(t.get("isResolved")),
            "url": comments[0].get("url"),
            "finding": comments[0].get("body") or "",
            "writer_replies": replies,
        })
    return {"summaries": summaries, "threads": out_threads}


def _gh(args: list) -> str:
    result = subprocess.run(["gh", "api", *args], capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"gh api failed: {result.stderr.strip()}")
    return result.stdout


def fetch_issue_comments(repo: str, pr: int) -> list:
    pages = json.loads(_gh(["--paginate", "--slurp", f"repos/{repo}/issues/{pr}/comments"]))
    comments = []
    for page in pages:
        comments.extend(page if isinstance(page, list) else [page])
    return comments


def fetch_threads(repo: str, pr: int) -> list:
    owner, name = repo.split("/", 1)
    raw = _gh(["graphql", "-f", f"query={QUERY}", "-f", f"owner={owner}",
               "-f", f"name={name}", "-F", f"number={pr}"])
    data = json.loads(raw)
    if data.get("errors"):
        raise RuntimeError(f"graphql errors: {data['errors']}")
    return data["data"]["repository"]["pullRequest"]["reviewThreads"]["nodes"]


def _write_atomic(path: str, history: dict) -> None:
    directory = os.path.dirname(os.path.abspath(path))
    os.makedirs(directory, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=directory, prefix=".history-", suffix=".tmp")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(history, f, ensure_ascii=False, indent=2)
        os.replace(tmp, path)
    except BaseException:
        if os.path.exists(tmp):
            os.unlink(tmp)
        raise


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", required=True, help="owner/name")
    parser.add_argument("--pr", required=True, type=int)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    try:
        if "/" not in args.repo:
            raise RuntimeError(f"--repo must be owner/name, got {args.repo!r}")
        history = build_history(
            fetch_issue_comments(args.repo, args.pr),
            fetch_threads(args.repo, args.pr),
        )
        _write_atomic(args.out, history)
    except (RuntimeError, ValueError, KeyError, TypeError, OSError) as exc:
        print(f"pr_review_history: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
