import unittest
from run_spatial_quality_checks import parse_result


class RunnerTests(unittest.TestCase):
    def test_requires_completed_tests_and_success_code(self):
        good = ("INSTRUMENTATION_STATUS_CODE: 1\nINSTRUMENTATION_STATUS: spatial_quality=p99=1.2\n"
                "INSTRUMENTATION_STATUS_CODE: 2\nINSTRUMENTATION_STATUS_CODE: 0\nINSTRUMENTATION_CODE: -1\n")
        result = parse_result(good, 0, 1)
        self.assertTrue(result["passed"])
        self.assertEqual(["p99=1.2"], result["metrics"])
        self.assertFalse(parse_result(good, 0, 2)["passed"])
        self.assertFalse(parse_result(good, 1, 1)["passed"])
        self.assertFalse(parse_result(good.replace("CODE: -1", "CODE: 0"), 0, 1)["passed"])

    def test_rejects_skips_and_failures(self):
        good = "INSTRUMENTATION_STATUS_CODE: 0\nINSTRUMENTATION_CODE: -1\n"
        for code in (-1, -2, -3, -4):
            self.assertFalse(parse_result("INSTRUMENTATION_STATUS_CODE: %d\n" % code + good, 0, 1)["passed"])
        self.assertFalse(parse_result(good + "FAILURES!!!", 0, 1)["passed"])
        self.assertFalse(parse_result("OK (1 test)", 0, 1)["passed"])


if __name__ == "__main__":
    unittest.main()
