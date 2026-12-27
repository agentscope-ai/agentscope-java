# Copyright 2024-2026 the original author or authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Regression cases for the process fixture's database-clock assertions."""

import unittest

from active_lease import _check_takeover


class TakeoverClockTest(unittest.TestCase):
    def setUp(self):
        self.a = dict(owner='A', epoch=2, lastRunId='old', observedAt=99_000, expiresAt=130_000)
        self.stopped = dict(self.a, observedAt=100_000)
        self.b = dict(owner='B', epoch=3, lastRunId='new', observedAt=145_000, expiresAt=160_000)

    def check(self, claim, second):
        events = [('model.request.started', 'old', 98_000), ('run.lost', 'old', claim),
                  ('model.request.started', 'new', second)]
        return _check_takeover(self.a, self.stopped, self.b, events)

    def test_claim_at_expiry(self):
        evidence = self.check(130_000, 130_001)
        self.assertEqual(evidence['aRunLostAt'], 130_000)
        self.assertEqual(evidence['bModelRequestAt'], 130_001)

    def test_early_takeover_observed_late(self):
        with self.assertRaises(AssertionError):
            self.check(101_000, 101_001)

    def test_late_model_call_cannot_hide_early_claim(self):
        with self.assertRaises(AssertionError):
            self.check(101_000, 140_000)

    def test_final_heartbeat_extends_deadline(self):
        self.stopped['expiresAt'] = 135_000
        with self.assertRaises(AssertionError):
            self.check(131_000, 140_000)
        self.check(135_000, 140_000)

    def test_model_request_before_claim(self):
        with self.assertRaises(AssertionError):
            self.check(135_000, 129_000)

    def test_missing_post_kill_witness(self):
        self.stopped = self.b
        with self.assertRaises(AssertionError):
            self.check(130_000, 140_000)
