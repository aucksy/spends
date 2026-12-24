"""python -m unittest discover -s scripts/ci -p 'test_release_preflight.py'   (no network, under a second)"""
import unittest

from release_preflight import problems, version_of

SHA = "a" * 40


def facts(**change):
    f = {
        "sha": SHA, "version": "2.0.0", "code": 10, "on_main": True, "last_code": 9, "local_tag_sha": SHA,
        "ci_runs": [{"databaseId": 1, "status": "completed", "conclusion": "success", "createdAt": "2026-01-01T00:00:00Z"}],
        "remote_tags": {"v1.9.0"}, "whatsnew": "Version: 2.0.0\n• One.\n• Two.\n",
        "progress": '- **v2.0.0** — versionCode **10**. Owner said "Release" on 1 Jan 2026, 11:01 IST.\n',
        "secrets": ["KEYSTORE_BASE64", "KEYSTORE_PASSWORD"],
    }
    f.update(change)
    return f


def ci(status, conclusion, at="2026-01-02T00:00:00Z"):
    return {"databaseId": 2, "status": status, "conclusion": conclusion, "createdAt": at}


class Preflight(unittest.TestCase):
    def test_good_release_passes(self):
        self.assertEqual([], problems(facts()))

    def test_each_fault_is_refused(self):
        green = facts()["ci_runs"][0]
        cases = {
            "not on main": ({"on_main": False}, "origin/main"),
            "no CI": ({"ci_runs": []}, "never ran"),
            "red CI": ({"ci_runs": [ci("completed", "failure")]}, "failure"),
            "CI still running": ({"ci_runs": [ci("in_progress", "")]}, "in_progress"),
            "newer red run after a green one": ({"ci_runs": [green, ci("completed", "failure")]}, "failure"),
            "already released": ({"remote_tags": {"v2.0.0"}}, "already on GitHub"),
            "no local tag": ({"local_tag_sha": ""}, "missing"),
            "tag on another commit": ({"local_tag_sha": "b" * 40}, "bbbb"),
            "same versionCode": ({"last_code": 10}, "not higher"),
            "old notes": ({"whatsnew": "Version: 1.9.0\n• Old.\n"}, "no notes"),
            "notes too long": ({"whatsnew": "Version: 2.0.0\n• a\n" + "x" * 500}, "cut"),
            "no approval": ({"progress": "- **v2.0.0** — versionCode **10**.\n"}, "Owner said"),
            "approval of another version": ({"progress": facts()["progress"].replace("2.0.0", "1.9.0")}, "Owner said"),
            "no signing key": ({"secrets": ["KEYSTORE_PASSWORD"]}, "KEYSTORE_BASE64"),
            "odd version": ({"version": "2.0"}, "X.Y.Z"),
        }
        for name, (change, word) in cases.items():
            with self.subTest(name):
                self.assertIn(word, " ".join(problems(facts(**change))))

    def test_version_is_read(self):
        self.assertEqual(("1.2.3", 45), version_of('versionCode = 45\n versionName = "1.2.3"'))
        self.assertEqual(("", 0), version_of(""))


if __name__ == "__main__":
    unittest.main()
