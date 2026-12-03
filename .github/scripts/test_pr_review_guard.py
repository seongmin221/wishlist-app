import contextlib
import io
import os
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import pr_review_guard
from pr_review_guard import decide, trigger_from_event  # noqa: E402

REPO = "seongmin221/wishlist-app"


def comment_event(body, assoc, number=7):
    return {
        "action": "created",
        "issue": {"number": number, "pull_request": {"url": "x"}},
        "comment": {"body": body, "author_association": assoc},
    }


def pr_json(state="open", merged=False, base="develop", head_repo=REPO, draft=False, sha="abc123"):
    return {
        "state": state,
        "merged": merged,
        "draft": draft,
        "base": {"ref": base},
        "head": {"sha": sha, "repo": {"full_name": head_repo} if head_repo else None},
    }


def auto(n):
    return {"pr_number": n, "manual": False, "skip_reason": None}


def manual(n):
    return {"pr_number": n, "manual": True, "skip_reason": None}


class GuardTest(unittest.TestCase):
    def test_auto_trigger_types(self):
        for action in ("opened", "reopened", "ready_for_review"):
            t = trigger_from_event("pull_request", {"action": action, "number": 7})
            self.assertEqual((t["pr_number"], t["manual"], t["skip_reason"]), (7, False, None))
        self.assertIsNotNone(trigger_from_event("pull_request", {"action": "synchronize", "number": 7})["skip_reason"])

    def test_review_comment_accepted_with_whitespace(self):
        t = trigger_from_event("issue_comment", comment_event(" /review\n", "OWNER"))
        self.assertEqual((t["pr_number"], t["manual"]), (7, True))

    def test_comment_from_outsider_is_ignored(self):
        for assoc in ("CONTRIBUTOR", "NONE", "FIRST_TIME_CONTRIBUTOR"):
            self.assertIsNotNone(trigger_from_event("issue_comment", comment_event("/review", assoc))["skip_reason"])

    def test_other_comments_are_ignored(self):
        for body in ("/reviewer", "please /review", "/review now"):
            self.assertIsNotNone(trigger_from_event("issue_comment", comment_event(body, "OWNER"))["skip_reason"])
        ev = comment_event("/review", "OWNER"); del ev["issue"]["pull_request"]
        self.assertIsNotNone(trigger_from_event("issue_comment", ev)["skip_reason"])
        ev = comment_event("/review", "OWNER"); ev["action"] = "edited"
        self.assertIsNotNone(trigger_from_event("issue_comment", ev)["skip_reason"])

    def test_dispatch_is_manual_summary_only(self):
        t = trigger_from_event("workflow_dispatch", {"inputs": {"pr": "29"}})
        self.assertEqual((t["pr_number"], t["manual"]), (29, True))
        d = decide(t, pr_json(), REPO)
        self.assertTrue(d["review"]); self.assertTrue(d["summary_only"])

    def test_dispatch_malformed_pr_is_skipped(self):
        for ev in ({"inputs": {"pr": "abc"}}, {"inputs": {}}, {}):
            t = trigger_from_event("workflow_dispatch", ev)
            self.assertIsNotNone(t["skip_reason"])

    def test_unknown_event_is_skipped(self):
        self.assertIsNotNone(trigger_from_event("push", {})["skip_reason"])

    def test_open_same_repo_pr_is_reviewed(self):
        d = decide(auto(7), pr_json(sha="abc123"), REPO)
        self.assertEqual((d["review"], d["head_sha"], d["summary_only"]), (True, "abc123", False))

    def test_closed_merged_or_other_base_is_skipped(self):
        for pr in (pr_json(state="closed"), pr_json(merged=True), pr_json(base="main")):
            self.assertFalse(decide(auto(7), pr, REPO)["review"])

    def test_fork_or_deleted_head_repo_is_skipped(self):
        self.assertFalse(decide(auto(7), pr_json(head_repo="someone/wishlist-app"), REPO)["review"])
        self.assertFalse(decide(auto(7), pr_json(head_repo=None), REPO)["review"])

    def test_draft_skips_auto_but_not_manual(self):
        self.assertFalse(decide(auto(7), pr_json(draft=True), REPO)["review"])
        self.assertTrue(decide(manual(7), pr_json(draft=True), REPO)["review"])

    def test_skipped_trigger_passes_reason_through(self):
        d = decide({"pr_number": None, "manual": False, "skip_reason": "nope"}, None, REPO)
        self.assertEqual((d["review"], d["reason"]), (False, "nope"))

    def test_missing_head_sha_is_skipped(self):
        for sha in (None, ""):
            d = decide(auto(7), pr_json(sha=sha), REPO)
            self.assertEqual((d["review"], d["reason"]), (False, "PR head SHA missing"))

    def test_output_is_single_line_per_key(self):
        result = {"review": False, "reason": "a\r\nb\x00c\x1bd", "pr_number": None,
                  "head_sha": None, "summary_only": False}
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "out")
            with mock.patch.dict(os.environ, {"GITHUB_OUTPUT": out}):
                pr_review_guard._write_output(result)
            lines = open(out).read().splitlines()
        self.assertEqual(len(lines), 5)
        self.assertEqual(lines[1], "reason=a bcd")

    def test_cli_malformed_event_exits_zero(self):
        with tempfile.TemporaryDirectory() as d:
            ev = os.path.join(d, "ev.json"); out = os.path.join(d, "out")
            for payload in ("[]", "not json", "null"):
                open(ev, "w").write(payload)
                env = {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_EVENT_PATH": ev,
                       "GITHUB_REPOSITORY": REPO, "GITHUB_OUTPUT": out}
                with mock.patch.dict(os.environ, env), contextlib.redirect_stderr(io.StringIO()):
                    self.assertEqual(pr_review_guard.main(), 0)
                self.assertIn("review=false", open(out).read())


if __name__ == "__main__":
    unittest.main()
