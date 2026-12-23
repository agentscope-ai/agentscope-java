#!/usr/bin/env python3
"""Attribute persisted journal bytes on a single-thread Docker PostgreSQL test database."""

import argparse
import base64
import collections
import json
import re
import struct
import subprocess
import zlib

DESCRIPTOR = struct.Struct(">I32s")


def profile(container, database, user, milestones, detail_turn=None):
    # One MVCC view. Return only metadata for inline values, which can be large.
    query = """
        SELECT record_key, part_key, octet_length(payload),
               CASE
                 WHEN (record_key LIKE 'object:%' OR record_key LIKE 'journal-chunks:%') THEN payload
                 WHEN part_key LIKE 'event:%' THEN
                     json_build_object('turnId', payload::json ->> 'turnId')::text
                 WHEN json_typeof(payload::json -> 'inline') = 'object' THEN
                     json_build_object(
                         'inline', json_build_object(
                             'type', payload::json -> 'inline' ->> 'type',
                             'turnId', payload::json -> 'inline' ->> 'turnId'),
                         'inlineBytes', octet_length((payload::json -> 'inline')::text)
                     )::text
                 ELSE payload
               END
          FROM durable_parts
         WHERE part_key LIKE '%:journal:%' OR part_key LIKE 'journal:%'
            OR (record_key LIKE 'object:%' OR record_key LIKE 'journal-chunks:%') OR part_key LIKE 'event:%'
         ORDER BY record_key, part_key
    """
    command = [
        "docker",
        "exec",
        container,
        "psql",
        "-XqAt",
        "-v",
        "ON_ERROR_STOP=1",
        "-U",
        user,
        "-d",
        database,
        "-F",
        "\t",
        "-c",
        query,
    ]
    object_parts = collections.defaultdict(dict)
    event_bytes = collections.Counter()
    journal = []
    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as process:
        for row in process.stdout:
            record, part, length, payload = row.rstrip("\n").split("\t", 3)
            length = int(length)
            if record.startswith("journal-chunks:"):
                encoded = json.loads(payload)
                data = (
                    zlib.decompress(base64.b64decode(encoded[1:]))
                    if encoded.startswith("~")
                    else base64.b64decode(encoded)
                )
                object_parts[part][0] = (data, length)
            elif record.startswith("object:"):
                if part.startswith("chunk:"):
                    encoded = json.loads(payload)
                    data = (
                        zlib.decompress(base64.b64decode(encoded[1:]))
                        if encoded.startswith("~")
                        else base64.b64decode(encoded)
                    )
                    object_parts[record.rsplit("/", 1)[1]][int(part.split(":")[1])] = (
                        data, length
                    )
            elif part.startswith("event:"):
                event = json.loads(payload)
                event_bytes[event.get("turnId")] += length
            else:
                journal.append(
                    (
                        record,
                        part.split("journal:", 1)[0],
                        json.loads(payload),
                        length,
                    )
                )
        if process.wait():
            raise RuntimeError("Could not read PostgreSQL journal")
    if len({(record, prefix) for record, prefix, _, _ in journal}) != 1:
        raise ValueError("Use a database containing exactly one measured Thread")

    objects = {
        digest: (
            b"".join(parts[index][0] for index in sorted(parts)),
            sum(length for _, length in parts.values()),
        )
        for digest, parts in object_parts.items()
    }
    usage = collections.defaultdict(int)
    manifests = set()
    turns = set()
    detail = {}
    inline_and_roots = [0, 0]

    def report():
        totals = collections.Counter()
        for digest, mask in usage.items():
            totals[("journal", "snapshots", "shared")[mask - 1]] += objects[digest][1]
        totals["journal"] += inline_and_roots[0]
        totals["snapshots"] += inline_and_roots[1]
        print(
            json.dumps(
                {
                    "turns": len(turns),
                    **totals,
                    "public_events": sum(event_bytes[turn] for turn in turns),
                    "index_bytes_included": sum(objects[h][1] for h in manifests),
                },
                sort_keys=True,
            )
        )

    for _, _, stored, length in journal:
        references = set()
        index_references = set()
        if "chunked" in stored:
            root = stored["chunked"]
            key = root["reference"]["digest"]
            def visit(digest, level):
                data = objects[digest][0]
                if digest in references:
                    return
                references.add(digest)
                if level:
                    index_references.add(digest)
                    for _, child in DESCRIPTOR.iter_unpack(data):
                        visit(child.hex(), level - 1)

            visit(key, root["levels"])
            index = objects[key][0]
            for _ in range(root["levels"]):
                _, child = DESCRIPTOR.unpack_from(index)
                index = objects[child.hex()][0]

            def header(field):
                match = re.search(rb'"' + field + rb'":"([^"]+)"', index)
                if not match:
                    raise ValueError("Missing journal header " + field.decode())
                return match[1].decode()

            kind, turn = header(b"type"), header(b"turnId")
            serialized_bytes = root["size"]
        else:
            if stored.get("reference"):
                digest = stored["reference"]["digest"]
                references.add(digest)
                payload = objects[digest][0]
                serialized_bytes = len(payload)
                event = json.loads(payload)
            else:
                event = stored["inline"]
                serialized_bytes = stored["inlineBytes"]
            kind, turn = event["type"], event["turnId"]
        if turn not in turns:
            if len(turns) in milestones:
                report()
            turns.add(turn)
        if detail_turn == len(turns):
            row = detail.setdefault(
                kind, {"entries": 0, "serialized_bytes": 0, "new_stored_payload_bytes": 0}
            )
            row["entries"] += 1
            row["serialized_bytes"] += serialized_bytes
            row["new_stored_payload_bytes"] += length + sum(
                objects[key][1] for key in references if key not in usage
            )
        manifests.update(index_references)
        snapshot = kind == "state/checkpoint"
        inline_and_roots[int(snapshot)] += length
        for key in references:
            usage[key] |= 2 if snapshot else 1
    if len(turns) in milestones:
        report()
    if detail_turn is not None:
        if not detail:
            raise ValueError("Requested detail Turn was not found")
        print(json.dumps({"detail_turn": detail_turn, "types": detail}, sort_keys=True))
    if not milestones or max(milestones) > len(turns):
        raise ValueError(f"Only {len(turns)} Turns have journal entries")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("container")
    parser.add_argument("database")
    parser.add_argument("user")
    parser.add_argument("milestones", nargs="+", type=int)
    parser.add_argument("--detail-turn", type=int, help="attribute new bytes to first-writing journal event types in this Turn")
    args = parser.parse_args()
    profile(args.container, args.database, args.user, set(args.milestones), args.detail_turn)
