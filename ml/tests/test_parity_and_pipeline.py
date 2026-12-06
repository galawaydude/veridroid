"""
Cross-language golden fixture parity tests + ML pipeline unit tests.
Runs with Python stdlib `unittest` (zero external dependencies required).
"""

from __future__ import annotations

import json
import unittest
from pathlib import Path

from ml.convert_android_control import ConversionStats, convert_episode
from ml.convert_droidcall import convert_droidcall_row
from ml.eval_parity import evaluate_parity
from ml.merge_datasets import merge_splits
from ml.schema import compute_risk_tier
from ml.serializer import ScreenSerializer, scrub_pii_for_trace, stable_label_hash

GOLDEN_DIR = Path(__file__).resolve().parents[2] / "spec" / "golden"


class GoldenParityTests(unittest.TestCase):
    def setUp(self) -> None:
        self.serializer = ScreenSerializer()

    def test_messaging_screen_matches_golden_byte_for_byte(self) -> None:
        doc = json.loads((GOLDEN_DIR / "messaging_screen.json").read_text(encoding="utf-8"))
        screen = self.serializer.serialize(doc["window"])

        self.assertEqual(doc["expectedScreen"], screen.rendered)
        self.assertEqual(doc["expectedClickableIds"], screen.clickable_ids)
        self.assertEqual(doc["expectedEditableIds"], screen.editable_ids)
        self.assertEqual(doc["expectedScrollableIds"], screen.scrollable_ids)

        send_el = next(e for e in screen.elements if e.id == 7)
        self.assertEqual(
            doc["expectedSendSmsRiskTier"],
            compute_risk_tier("tap", send_el, screen.package_name),
        )

    def test_security_edge_cases_matches_golden_byte_for_byte(self) -> None:
        doc = json.loads((GOLDEN_DIR / "security_edge_cases.json").read_text(encoding="utf-8"))
        screen = self.serializer.serialize(doc["window"])

        self.assertEqual(doc["expectedScreen"], screen.rendered)
        self.assertEqual(doc["expectedClickableIds"], screen.clickable_ids)
        self.assertEqual(doc["expectedEditableIds"], screen.editable_ids)
        self.assertEqual(doc["expectedScrollableIds"], screen.scrollable_ids)
        self.assertNotIn("my-secret-pass-123", screen.rendered)

        allow_el = next(e for e in screen.elements if e.id == 3)
        pass_el = next(e for e in screen.elements if e.id == 2)
        self.assertEqual(
            doc["expectedAllowRiskTier"],
            compute_risk_tier("tap", allow_el, screen.package_name),
        )
        self.assertEqual(
            doc["expectedPasswordRiskTier"],
            compute_risk_tier("type", pass_el, screen.package_name),
        )

    def test_folding_and_webview_matches_golden_byte_for_byte(self) -> None:
        doc = json.loads((GOLDEN_DIR / "folding_and_webview.json").read_text(encoding="utf-8"))
        screen = self.serializer.serialize(doc["window"])

        self.assertEqual(doc["expectedScreen"], screen.rendered)
        self.assertEqual(doc["expectedClickableIds"], screen.clickable_ids)
        self.assertEqual(doc["expectedEditableIds"], screen.editable_ids)
        self.assertEqual(doc["expectedScrollableIds"], screen.scrollable_ids)

        pay_el = next(e for e in screen.elements if e.id == 4)
        self.assertEqual(
            doc["expectedPayRiskTier"],
            compute_risk_tier("tap", pay_el, screen.package_name),
        )


class PipelineTests(unittest.TestCase):
    def test_droidcall_conversion(self) -> None:
        row = {
            "messages": [
                {"role": "system", "content": "You are an expert in composing functions."},
                {"role": "user", "content": "Set an alarm for 7:30 labeled Gym"},
                {"role": "assistant", "content": "set_alarm(hour=7, minute=30, label='Gym')"},
            ]
        }
        converted = convert_droidcall_row(row)
        self.assertIsNotNone(converted)
        assert converted is not None
        target = json.loads(converted["messages"][2]["content"])
        self.assertEqual("intent", target["a"])
        self.assertEqual("set_alarm", target["fn"])
        self.assertEqual({"hour": 7, "minute": 30, "label": "Gym"}, target["args"])
        self.assertEqual("low", target["risk"])

        # Direct call intent must be tagged high risk
        call_row = {
            "messages": [
                {"role": "user", "content": "Call 555-1234"},
                {"role": "assistant", "content": "call(phone='555-1234')"},
            ]
        }
        call_conv = convert_droidcall_row(call_row)
        self.assertIsNotNone(call_conv)
        assert call_conv is not None
        self.assertEqual("high", json.loads(call_conv["messages"][2]["content"])["risk"])

    def test_android_control_click_mapping_and_risk_labeling(self) -> None:
        doc = json.loads((GOLDEN_DIR / "messaging_screen.json").read_text(encoding="utf-8"))
        episode = {
            "episode_id": "ep1",
            "goal": "Send my message to Emil",
            "steps": [
                {
                    "step_instruction": "Tap Send SMS",
                    "window": doc["window"],
                    # Center of Send SMS button [880, 1850, 1040, 2000]
                    "action": {"action_type": "click", "x": 960, "y": 1920},
                },
                {
                    "step_instruction": "Click blank empty space",
                    "window": doc["window"],
                    "action": {"action_type": "click", "x": 5, "y": 5},
                },
            ],
        }
        stats = ConversionStats()
        rows = convert_episode(episode, ScreenSerializer(), stats)

        self.assertEqual(2, stats.total_steps)
        self.assertEqual(1, stats.kept_steps)
        self.assertEqual(1, stats.dropped_unmatched_click)
        self.assertEqual(2, len(rows))  # high-level + low-level
        target = json.loads(rows[0]["messages"][2]["content"])
        self.assertEqual("tap", target["a"])
        self.assertEqual(7, target["id"])
        self.assertEqual("high", target["risk"])

    def test_merge_scrubs_pii_and_eval_parity(self) -> None:
        ac = [{"messages": [{"role": "user", "content": "u"}, {"role": "assistant", "content": '{"t":"x","a":"back","risk":"low"}'}]}]
        dc = [{"messages": [{"role": "user", "content": "d"}, {"role": "assistant", "content": '{"t":"y","a":"home","risk":"low"}'}]}]
        st = [{"messages": [{"role": "user", "content": "Mail bob@example.com"}, {"role": "assistant", "content": '{"t":"z","a":"back","risk":"low"}'}]}]
        merged, summary = merge_splits(ac, dc, st, droidcall_repeat=3, self_repeat=2)
        self.assertEqual(1 + 3 + 2, summary["total_rows"])
        all_user_text = " ".join(m["content"] for r in merged for m in r["messages"] if m["role"] == "user")
        self.assertNotIn("bob@example.com", all_user_text)
        self.assertIn("<EMAIL>", all_user_text)

        rep = evaluate_parity(
            ['{"t":"a","a":"tap","id":7,"risk":"high"}', '{"t":"b","a":"back","risk":"low"}'],
            ['{"t":"different thought","a":"tap","id":7,"risk":"high"}', 'bad json'],
        )
        self.assertEqual(2, rep.total)
        self.assertEqual(1, rep.exact_action_matches)
        self.assertEqual(50.0, rep.exact_match_pct)

    def test_pii_scrubber_and_hash_stability(self) -> None:
        self.assertEqual(
            "Email <EMAIL> or call <PHONE> with card <CARD>",
            scrub_pii_for_trace("Email alice.smith@example.com or call +1 (555) 123-4567 with card 4111-2222-3333-4444"),
        )
        self.assertEqual(stable_label_hash("Send SMS", None), stable_label_hash("  send   sms ", None))


if __name__ == "__main__":
    unittest.main()
