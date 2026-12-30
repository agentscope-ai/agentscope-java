// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.

function countBreaks(value: string, start: number, end: number) {
  let count = 0;
  for (let i = start; i < end; i++) if (value[i] === "\n") count++;
  return count;
}

// Textareas expose LF. Keep the source separator for each newline until serialization.
export class FileTextDraft {
  private constructor(
    readonly value: string,
    private readonly endings?: string | readonly string[],
    private readonly opened?: FileTextDraft,
  ) {}

  static from(raw: string) {
    if (!raw.includes("\r")) return new FileTextDraft(raw);
    const endings = raw.match(/\r\n?|\n/g)!;
    const first = endings[0];
    return new FileTextDraft(raw.replace(/\r\n?/g, "\n"), endings.every(e => e === first) ? first : endings);
  }

  edit(value: string, caret: number): FileTextDraft {
    if (value === this.value) return this;
    const opened = this.opened ?? this;
    if (value === opened.value) return opened;
    if (!this.endings || typeof this.endings === "string") return new FileTextDraft(value, this.endings, opened);

    // Anchor the edit at the caret when several adjacent lines have identical text.
    const delta = value.length - this.value.length;
    const limit = Math.max(0, caret - Math.max(0, delta));
    let start = limit, end = caret, oldEnd = caret - delta;
    // A simple insertion or deletion needs only native prefix/suffix comparisons.
    if (oldEnd < start || !this.value.startsWith(value.slice(0, start)) || !this.value.endsWith(value.slice(end))) {
      start = 0;
      while (start < limit && this.value[start] === value[start]) start++;
      oldEnd = this.value.length;
      end = value.length;
      while (oldEnd > start && end > start && this.value[oldEnd - 1] === value[end - 1]) {
        oldEnd--;
        end--;
      }
    }
    const removed = countBreaks(this.value, start, oldEnd);
    const added = countBreaks(value, start, end);
    if (removed === added) return new FileTextDraft(value, this.endings, opened);
    const before = countBreaks(this.value, 0, start);
    const reused = Math.min(added, removed);
    const fallback = this.endings[Math.max(0, before + removed - 1)] ?? "\n";
    return new FileTextDraft(value, [
      ...this.endings.slice(0, before + reused),
      ...Array<string>(added - reused).fill(fallback),
      ...this.endings.slice(before + removed),
    ], opened);
  }

  serialize() {
    const endings = this.endings;
    if (!endings) return this.value;
    if (typeof endings === "string") return this.value.replaceAll("\n", endings);
    let line = 0;
    return this.value.replace(/\n/g, (_match, offset: number) => {
      const previous = endings[line - 1];
      const ending = endings[line++];
      // Two independent separators can become neighbors after text is deleted.
      // Disambiguate them on disk without changing the separator map used for later edits.
      if (ending === "\n" && previous === "\r" && this.value[offset - 1] === "\n") return "\n\n";
      return ending;
    });
  }
}
