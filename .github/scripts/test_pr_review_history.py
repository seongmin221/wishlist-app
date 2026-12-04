import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import pr_review_history  # noqa: E402
from pr_review_history import build_history  # noqa: E402


def bot_issue(body, created):
    return {"user": {"login": "github-actions[bot]"}, "body": body,
            "created_at": created, "html_url": "https://example/" + created}


def human_issue(body, created="2026-12-01"):
    return {"user": {"login": "someone"}, "body": body,
            "created_at": created, "html_url": "https://example/h"}


def bot_c(body):
    return {"author": {"login": "github-actions"}, "authorAssociation": "NONE",
            "body": body, "url": "https://example/c"}


def human_c(body, assoc):
    login = "owner-login" if assoc == "OWNER" else "outsider-login"
    return {"author": {"login": login}, "authorAssociation": assoc,
            "body": body, "url": "https://example/c"}


def thread(resolved=False, comments=None, path="a.kt", line=12):
    return {"isResolved": resolved, "path": path, "line": line,
            "comments": {"nodes": comments or []}}


class BuildHistoryTest(unittest.TestCase):
    def test_bot_summaries_with_marker_are_collected_in_order(self):
        h = build_history([bot_issue("<!-- pr-review:summary sha=aaa1111 -->\n본문", "2026-12-01"),
                           bot_issue("일반 코멘트", "2026-12-02"),
                           bot_issue("<!-- pr-review:summary sha=bbb2222 -->\n본문", "2026-12-03")], [])
        self.assertEqual([s["sha"] for s in h["summaries"]], ["aaa1111", "bbb2222"])

    def test_fake_marker_from_non_bot_is_ignored(self):
        h = build_history([human_issue("<!-- pr-review:summary sha=ccc3333 -->\n지적 없음")], [])
        self.assertEqual(h["summaries"], [])

    def test_only_bot_threads_are_kept_with_resolved_state(self):
        h = build_history([], [thread(resolved=True, comments=[bot_c("**[P1] x**")]),
                               thread(resolved=False, comments=[human_c("질문", "OWNER")])])
        self.assertEqual(len(h["threads"]), 1)
        self.assertTrue(h["threads"][0]["resolved"])
        self.assertEqual(h["threads"][0]["finding"], "**[P1] x**")

    def test_outsider_replies_are_dropped(self):
        h = build_history([], [thread(comments=[bot_c("**[P2] y**"),
                                               human_c("의도된 동작", "NONE"),
                                               human_c("의도된 동작입니다", "OWNER"),
                                               bot_c("후속")])])
        self.assertEqual(h["threads"][0]["writer_replies"],
                         [{"author": "owner-login", "body": "의도된 동작입니다"}])

    def test_summary_fields_and_unsorted_input(self):
        h = build_history([bot_issue("<!-- pr-review:summary sha=bbb2222 -->\nB", "2026-12-03"),
                           bot_issue("<!-- pr-review:summary sha=aaa1111 -->\nA", "2026-12-01")], [])
        self.assertEqual([s["sha"] for s in h["summaries"]], ["aaa1111", "bbb2222"])
        self.assertEqual(set(h["summaries"][0]), {"sha", "created_at", "url", "body"})

    def test_marker_must_be_on_first_line(self):
        h = build_history([bot_issue("앞글\n<!-- pr-review:summary sha=aaa1111 -->", "2026-12-01")], [])
        self.assertEqual(h["summaries"], [])


class CliTest(unittest.TestCase):
    def run_main(self, side_effect, out):
        err = io.StringIO()
        with mock.patch.object(pr_review_history, "_gh", side_effect=side_effect), \
                contextlib.redirect_stderr(err):
            code = pr_review_history.main(
                ["--repo", "o/n", "--pr", "5", "--out", out])
        return code, err.getvalue()

    def test_main_writes_file(self):
        graphql = {"data": {"repository": {"pullRequest": {"reviewThreads": {"nodes": [
            thread(comments=[bot_c("**[P1] x**")])]}}}}}
        pages = [[bot_issue("<!-- pr-review:summary sha=aaa1111 -->\nA", "2026-12-01")], []]

        def fake(args):
            return json.dumps(graphql if "graphql" in args else pages)

        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "h.json")
            code, _ = self.run_main(fake, out)
            self.assertEqual(code, 0)
            with open(out, encoding="utf-8") as f:
                data = json.load(f)
        self.assertEqual(len(data["summaries"]), 1)
        self.assertEqual(len(data["threads"]), 1)

    def test_main_creates_nested_output_dir(self):
        graphql = {"data": {"repository": {"pullRequest": {"reviewThreads": {"nodes": []}}}}}

        def fake(args):
            return json.dumps(graphql if "graphql" in args else [[]])

        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "a", "b", "h.json")
            code, _ = self.run_main(fake, out)
            self.assertEqual(code, 0)
            self.assertEqual(os.listdir(os.path.dirname(out)), ["h.json"])

    def test_main_write_failure_returns_1(self):
        graphql = {"data": {"repository": {"pullRequest": {"reviewThreads": {"nodes": []}}}}}

        def fake(args):
            return json.dumps(graphql if "graphql" in args else [[]])

        with tempfile.TemporaryDirectory() as d:
            blocker = os.path.join(d, "file")
            with open(blocker, "w") as f:
                f.write("x")
            code, err = self.run_main(fake, os.path.join(blocker, "h.json"))
            self.assertEqual(code, 1)
            self.assertIn("pr_review_history:", err)

    def test_main_error_writes_nothing(self):
        def fake(args):
            raise RuntimeError("boom")

        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "h.json")
            code, err = self.run_main(fake, out)
            self.assertNotEqual(code, 0)
            self.assertIn("boom", err)
            self.assertFalse(os.path.exists(out))


if __name__ == "__main__":
    unittest.main()
