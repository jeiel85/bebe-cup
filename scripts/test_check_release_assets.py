import unittest

import check_release_assets as assets


class PinnedModelTest(unittest.TestCase):
    def test_reads_the_values_the_app_checks(self):
        pinned = assets.pinned_model(assets.MODEL_STORE.read_text(encoding="utf-8"))
        self.assertTrue(pinned["url"].startswith("https://github.com/"))
        self.assertIn(f"/releases/download/{assets.MODEL_TAG}/", pinned["url"])
        self.assertTrue(pinned["url"].endswith(".tflite"))
        self.assertNotIn("$", pinned["url"])
        self.assertGreater(pinned["size"], 1_000_000)
        self.assertEqual(64, len(pinned["sha256"]))

    def test_a_missing_constant_is_an_error(self):
        with self.assertRaises(ValueError):
            assets.pinned_model('const val URL = "https://example.com/x"')


if __name__ == "__main__":
    unittest.main()
