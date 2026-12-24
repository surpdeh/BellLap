"""Run: python3 -m unittest discover -s scripts/fixtures -p 'test_*.py'"""
import json
import unittest

import training_examples as te

FLAG = {"_notes": ["a"], "flagFrames": [[0, 100]], "flagBoxes": [[f, 10, 10, 20, 20] for f in range(0, 100, 10)]}
NEGATIVE = {"distractors": [["furled_flag", 0]]}


def files(bells=("b1",), speech=None, **specs):
    out = {f"{te.SPECS}/{n}.json": json.dumps(s) for n, s in specs.items()}
    out[te.BELLS] = json.dumps({"bells": list(bells), "speechBeforeBellS": speech or {}})
    return out


class ChangedCases(unittest.TestCase):
    def names(self, before, after):
        return [(c.name, c.kind, c.changed) for c in te.changed_cases(before, after)]

    def test_nothing_changed(self):
        self.assertEqual([], self.names(files(a=FLAG), files(a=FLAG)))

    def test_new_flag_negative_and_bell(self):
        self.assertEqual([("b2", "positive", False), ("n", "negative", False)],
                         self.names(files(a=FLAG), files(bells=("b1", "b2"), a=FLAG, n=NEGATIVE)))

    def test_notes_are_not_a_relabel_but_boxes_are(self):
        self.assertEqual([], self.names(files(a=FLAG), files(a={**FLAG, "_notes": ["b"]})))
        self.assertEqual([("a", "positive", True)], self.names(files(a=FLAG), files(a={**FLAG, "flagFrames": [[0, 50]]})))

    def test_bell_with_negative_windows(self):
        self.assertEqual([("b1", "positive and negative", True)], self.names(files(), files(speech={"b1": 3.3})))

    def test_extra_negative_recording(self):
        extra = {te.BELLS: json.dumps({"bells": ["b1"], "extra": [{"name": "x", "file": "x.wav", "kind": "horn"}]})}
        self.assertEqual([("x", "negative", False)], self.names(files(), extra))

    def test_removed_case_is_not_listed(self):
        self.assertEqual([], self.names(files(a=FLAG), files()))


class PickFrames(unittest.TestCase):
    def test_positive_takes_boxes_and_frames_without_the_flag(self):
        picked = te.pick_frames(FLAG, 120)
        self.assertEqual(te.PER_CASE, len(picked))
        self.assertEqual([100, 119], [f for f, caption, _ in picked if caption == "no flag"])

    def test_negative_spans_the_clip(self):
        picked = te.pick_frames(NEGATIVE, 151)
        self.assertEqual((0, 150), (picked[0][0], picked[-1][0]))
        self.assertTrue(all(box is None for _, _, box in picked))


class Comment(unittest.TestCase):
    def setUp(self):
        self.cases = te.changed_cases(files(), files(n=NEGATIVE))

    def test_links_need_a_sign_in(self):
        body = te.comment(self.cases, [], "acct")
        self.assertTrue(body.startswith(te.MARKER))
        self.assertIn("https://dash.cloudflare.com/acct/r2/default/buckets/belllap-fixtures/objects/review%2Fn%2F", body)
        self.assertNotIn("X-Amz", body)
        self.assertNotIn("r2.dev", body)

    def test_missing_sheet_is_named(self):
        self.assertIn("**missing**", te.comment(self.cases, self.cases, "acct"))


if __name__ == "__main__":
    unittest.main()
