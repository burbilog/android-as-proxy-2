"""Unit tests for the bounded process-churn trend analyzer."""
import unittest

from analyze_transport_churn import analyze_rows


def make_rows(cycles, parent_rss, child_rss=None, parent_threads=None, parent_fds=None):
    rows = []
    for cycle in range(cycles + 1):
        rows.append({
            "cycle": str(cycle),
            "parent_pid": "100",
            "parent_rss_kb": str(parent_rss(cycle)),
            "parent_threads": str(parent_threads(cycle) if parent_threads else 23),
            "parent_fds": str(parent_fds(cycle) if parent_fds else 56),
            "child_pid": str(200 + cycle),
            "child_rss_kb": str(child_rss(cycle) if child_rss else 110000),
            "child_threads": "30",
            "child_fds": "53",
        })
    return rows


class TransportChurnAnalysisTests(unittest.TestCase):
    def test_warmup_growth_followed_by_plateau_passes(self):
        rows = make_rows(100, lambda cycle: 100000 + min(cycle, 20) * 300)
        lines, failures = analyze_rows(rows, 100, require_plateau=True)
        self.assertEqual(failures, [])
        self.assertTrue(any("RSS PLATEAU=PASS" in line for line in lines))

    def test_linear_parent_growth_fails_plateau(self):
        rows = make_rows(100, lambda cycle: 100000 + cycle * 300)
        lines, failures = analyze_rows(rows, 100, require_plateau=True)
        self.assertTrue(any("RSS PLATEAU=FAIL" in line for line in lines))
        self.assertTrue(any("still trends upward" in item for item in failures))

    def test_25_cycle_pr_run_does_not_claim_plateau(self):
        rows = make_rows(25, lambda cycle: 100000 + cycle * 300)
        lines, failures = analyze_rows(rows, 25, require_plateau=False)
        self.assertEqual(failures, [])
        self.assertTrue(any("RSS PLATEAU=NOT_CHECKED" in line for line in lines))

    def test_thread_and_fd_high_water_limits_are_preserved(self):
        rows = make_rows(
            100,
            lambda cycle: 100000,
            parent_threads=lambda cycle: 33 if cycle > 0 else 23,
            parent_fds=lambda cycle: 81 if cycle > 0 else 56,
        )
        _, failures = analyze_rows(rows, 100, require_plateau=True)
        self.assertTrue(any("parent_threads high-water" in item for item in failures))
        self.assertTrue(any("parent_fds high-water" in item for item in failures))

    def test_missing_cycle_is_rejected(self):
        rows = make_rows(100, lambda cycle: 100000)
        rows.pop(50)
        with self.assertRaises(ValueError):
            analyze_rows(rows, 100, require_plateau=True)


if __name__ == "__main__":
    unittest.main()
