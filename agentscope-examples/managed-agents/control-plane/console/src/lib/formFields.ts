// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import type { FormEvent } from "react";

export function submit(fn: (data: FormData) => void) {
  return (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    fn(new FormData(e.currentTarget));
  };
}
export function str(data: FormData, key: string) {
  return String(data.get(key) ?? "");
}
