#!/usr/bin/env python3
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

# SPDX-License-Identifier: Apache-2.0
"""Prepare Alibaba Cloud RocketMQ topics and consumer groups through the logged-in aliyun CLI.

Existing incompatible resources are never deleted or silently reconfigured.
This script initializes management resources; credentials remain in Secrets.
"""
import argparse
import json
import os
import re
import subprocess

def channels():
    namespace = os.getenv("MANAGED_DURABLE_MQ_NAMESPACE", "managed")
    if not re.fullmatch(r"[A-Za-z0-9_-]+", namespace):
        raise ValueError("Invalid Durable MQ namespace")
    return [(f"{namespace}-{topic}", f"{namespace}-{group}", kind) for topic, group, kind in (
        ("turn-ready", "turn-ready-runner", "NORMAL"),
        ("platform-changes", "platform-projection", "NORMAL"),
        ("session-changes", "session-index", "NORMAL"),
        ("turn-signal", "turn-signal", "LITE"),
        ("turn-owner", "turn-owner", "LITE"),
        ("hands-commands", "hands-worker", "LITE"),
        ("hands-controls", "hands-worker-controls", "LITE"),
        ("hands-updates", "hands-brain", "LITE"),
    )]


def initialize(instance, region):
    def call(action, *args, missing=None):
        result = subprocess.run(
            ["aliyun", "rocketmq", action, "--region", region,
             "--instanceId", instance, *args], capture_output=True, text=True, check=False
        )
        value = json.loads(result.stdout or result.stderr)
        if result.returncode:
            if missing and value.get("error_code") == missing:
                return None
            raise RuntimeError(json.dumps(value, ensure_ascii=False))
        if value.get("success") is not True:
            raise RuntimeError(json.dumps(value, ensure_ascii=False))
        return value.get("data")

    for topic, group, kind in channels():
        existing = call("GetTopic", "--topicName", topic, missing="Topic.NotFound")
        if existing is None:
            call("CreateTopic", "--topicName", topic, "--body", json.dumps({
                "messageType": kind,
                "remark": "Managed Agents " + topic,
            }))
        elif existing.get("messageType") != kind:
            raise RuntimeError(f"Existing Topic {topic} must be {kind}")
        existing = call("GetConsumerGroup", "--consumerGroupId", group,
                        missing="ConsumerGroup.NotFound")
        owner = topic.endswith("-turn-owner")
        mode = "LITE_SELECTIVE" if owner else "CLUSTERING"
        if existing is None:
            config = {
                "deliveryOrderType": "Concurrently",
                "messageModel": mode,
                "consumeRetryPolicy": {"retryPolicy": "DefaultRetryPolicy", "maxRetryTimes": 16},
                "remark": "Managed Agents Durable consumer",
            }
            if kind == "LITE":
                config["topicName"] = topic
            if owner:
                config["exclusive"] = False
            call("CreateConsumerGroup", "--consumerGroupId", group, "--body", json.dumps(config))
        elif (existing.get("deliveryOrderType") != "Concurrently"
              or existing.get("messageModel") != mode
              or (kind == "LITE" and existing.get("topicName") != topic)
              or (owner and existing.get("exclusive") is not False)):
            raise RuntimeError("Incompatible consumer group: " + group)
        print(topic + " -> " + group + " (" + mode + ")")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--instance", required=True)
    parser.add_argument("--region", default="cn-hangzhou")
    options = parser.parse_args()
    initialize(options.instance, options.region)
