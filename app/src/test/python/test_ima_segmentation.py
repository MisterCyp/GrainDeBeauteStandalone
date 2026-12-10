import os
import sys
import unittest

import cv2
import numpy as np

PYTHON_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "main", "python"))
sys.path.insert(0, PYTHON_DIR)

from ima_segmentation import paint_stroke, resize_probabilities, select_component


class ImaSegmentationTest(unittest.TestCase):
    def test_bilinear_resize_matches_opencv_exp013(self):
        source = np.arange(192 * 192, dtype=np.float32).reshape(192, 192) / (192 * 192)
        expected = cv2.resize(source, (317, 241), interpolation=cv2.INTER_LINEAR)
        np.testing.assert_array_equal(resize_probabilities(source, (241, 317)), expected)

    def test_center_weighted_prefers_central_component(self):
        probabilities = np.zeros((100, 100), np.float32)
        probabilities[45:55, 45:55] = .8
        probabilities[5:25, 5:25] = .8
        selected, threshold = select_component(probabilities, .65)
        self.assertEqual(.65, threshold)
        self.assertTrue(selected[50, 50])
        self.assertFalse(selected[10, 10])

    def test_anchor_is_stable_and_can_lower_threshold(self):
        probabilities = np.zeros((100, 100), np.float32)
        probabilities[42:58, 42:58] = .9
        probabilities[10:20, 75:85] = .55
        selected, used = select_component(probabilities, .65, anchor=(80, 15))
        self.assertTrue(selected[15, 80])
        self.assertLess(used, .65)
        selected_tighter, _ = select_component(probabilities, .9, anchor=(80, 15))
        self.assertTrue(selected_tighter[15, 80])

    def test_empty_prediction_returns_no_mask(self):
        selected, _ = select_component(np.zeros((64, 64), np.float32), .65)
        self.assertIsNone(selected)

    def test_brush_add_remove_and_valid_field(self):
        visible = np.zeros((50, 50), bool)
        cv2.circle(visible.view(np.uint8), (25, 25), 20, 1, cv2.FILLED)
        mask = paint_stroke(np.zeros((50, 50), np.uint8), [(5, 5), (45, 45)], 4, True, visible)
        self.assertTrue(mask[25, 25])
        self.assertFalse(mask[5, 5])
        removed = paint_stroke(mask, [(20, 20), (30, 30)], 3, False, visible)
        self.assertFalse(removed[25, 25])


if __name__ == "__main__":
    unittest.main()
