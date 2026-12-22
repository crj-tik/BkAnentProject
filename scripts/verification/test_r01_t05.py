"""T05 的参数检查不能访问 Docker 或解析运行凭据。"""
from pathlib import Path
import runpy
import unittest


tool = runpy.run_path(str(Path(__file__).with_name("r01-t05.py")))


class T05PermitTest(unittest.TestCase):
    def setUp(self):
        self.sha = "a" * 40
        self.record = dict(task="RAG-T05-001", base=tool["BASE"], tools=self.sha, window="test-1",
                           r01Exclusive=True, restoreVerified=True, index=True, lag=True, stale=True,
                           devExport=True, embedding=True, rerank=True, freeQuota=True, twoModes=True,
                           maxAttempts=1300, expiresEpoch=7300)

    def test_each_approval_required(self):
        self.assertEqual(tool["permit"](self.record, self.sha, 100)[1:5], ["test-1", self.sha, "1300", "7300"])
        for key in self.record:
            with self.subTest(key=key), self.assertRaises(SystemExit):
                tool["permit"]({k: v for k, v in self.record.items() if k != key}, self.sha, 100)

    def test_no_truthy_strings_traversal_or_revision_and_budget_drift(self):
        for change in (dict(lag="true"), dict(embedding=1), dict(maxAttempts=True), dict(maxAttempts=1301),
                       dict(maxAttempts=0), dict(expiresEpoch=100), dict(expiresEpoch=7301),
                       dict(window="../other"), dict(tools="b" * 40), dict(base=self.sha)):
            with self.subTest(change=change), self.assertRaises(SystemExit):
                tool["permit"](self.record | change, self.sha, 100)


if __name__ == "__main__":
    unittest.main()
