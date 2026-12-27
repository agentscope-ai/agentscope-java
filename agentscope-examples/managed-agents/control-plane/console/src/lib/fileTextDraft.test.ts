// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { describe, expect, it } from "vitest";
import { FileTextDraft } from "./fileTextDraft";

describe("FileTextDraft", () => {
  it.each([
    ["delete the text between two line endings", "a\n\nc", 2, "a\r\n\nc"],
    ["replace the text with a blank line", "a\n\n\nc", 3, "a\r\r\n\nc"],
  ] as const)("does not lose a line when edits %s", (_label, value, caret, expected) => {
    const raw = FileTextDraft.from("a\rb\nc").edit(value, caret).serialize();
    expect(raw).toBe(expected);
    expect(raw.replace(/\r\n?/g, "\n")).toBe(value);
  });

  it("remembers the original separators after further editing between two blank lines", () => {
    const original = "a\rb\nc";
    const draft = FileTextDraft.from(original).edit("a\n\nc", 2);
    expect(draft.serialize()).toBe("a\r\n\nc");
    expect(draft.edit("a\nB\nc", 3).serialize()).toBe("a\rB\nc");
    expect(draft.edit("a\nb\nc", 3).serialize()).toBe(original);
  });

  it.each([
    ["first line", "a\n\nb\nc", 2, "a\r\n\r\nb\nc"],
    ["last line", "a\nb\nc\nmore", 10, "a\r\nb\nc\nmore"],
  ] as const)("uses the adjacent separator when inserting on the %s", (_label, value, caret, expected) => {
    const draft = FileTextDraft.from("a\r\nb\nc");
    const inserted = draft.edit(value, caret);
    expect(inserted.serialize()).toBe(expected);
    expect(inserted.edit(draft.value, draft.value.length).serialize()).toBe("a\r\nb\nc");
  });

  it("restores the exact original file when all visible changes are undone", () => {
    const original = "a\rb\nc\r\nd";
    const draft = FileTextDraft.from(original);
    expect(draft.edit("", 0).edit(draft.value, draft.value.length).serialize()).toBe(original);
  });
});

it.each(['\r', '\r\n'])('retains a uniform separator %j after temporarily joining all lines', ending => {
  const opened = FileTextDraft.from('one' + ending + 'two');
  const joined = opened.edit('onetwo', 3);
  expect(joined.edit('onetw\no', 6).serialize()).toBe('onetw' + ending + 'o');
});
