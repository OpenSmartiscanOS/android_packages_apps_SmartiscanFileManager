#!/usr/bin/env python3
"""Check the application and launcher labels in source and the built APK."""
import argparse
from pathlib import Path
import re
import subprocess
import unittest
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
APP_ROOT = Path(__file__).resolve().parents[1]
EXPECTED_LABEL = "文件管理器"


def launcher_activities(application):
    result = []
    for activity in application.findall("activity"):
        for intent_filter in activity.findall("intent-filter"):
            actions = {item.get(ANDROID + "name") for item in intent_filter.findall("action")}
            categories = {item.get(ANDROID + "name") for item in intent_filter.findall("category")}
            if "android.intent.action.MAIN" in actions and "android.intent.category.LAUNCHER" in categories:
                result.append(activity)
                break
    return result


class AppMetadataTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.manifest = ET.parse(APP_ROOT / "AndroidManifest.xml").getroot()
        cls.application = cls.manifest.find("application")
        if cls.application is None:
            raise AssertionError("Missing application metadata")
        cls.badging = subprocess.run(
            [OPTIONS.aapt2, "dump", "badging", OPTIONS.apk],
            check=True, capture_output=True, text=True,
        ).stdout

    def test_application_label_matches_reference(self):
        self.assertEqual(EXPECTED_LABEL, self.application.get(ANDROID + "label"))

    def test_launcher_uses_reference_label(self):
        activities = launcher_activities(self.application)
        self.assertTrue(activities, "Missing launcher activity")
        for activity in activities:
            with self.subTest(activity=activity.get(ANDROID + "name")):
                label = activity.get(ANDROID + "label", self.application.get(ANDROID + "label"))
                self.assertEqual(EXPECTED_LABEL, label)

    def test_built_apk_exposes_reference_application_and_launcher_labels(self):
        self.assertRegex(self.badging, r"(?m)^package: name='org[.]smartiscan[.]filemanager' ")
        application_labels = re.findall(r"(?m)^application-label:'([^']*)'$", self.badging)
        self.assertEqual([EXPECTED_LABEL], application_labels)
        launchers = re.findall(r"(?m)^launchable-activity: name='([^']*)'\s+label='([^']*)'", self.badging)
        package = self.manifest.get("package")
        expected = []
        for activity in launcher_activities(self.application):
            name = activity.get(ANDROID + "name")
            if name.startswith("."):
                name = package + name
            elif "." not in name:
                name = package + "." + name
            expected.append((name, EXPECTED_LABEL))
        self.assertTrue(expected)
        # aapt2 emits an empty activity label for an inherited application label.
        effective = [(name, label or application_labels[0]) for name, label in launchers]
        self.assertEqual(sorted(expected), sorted(effective))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, help="APK built from this application source")
    parser.add_argument("--aapt2", required=True, help="Path to the Android aapt2 tool")
    OPTIONS = parser.parse_args()
    unittest.main(argv=[__file__], verbosity=2)
