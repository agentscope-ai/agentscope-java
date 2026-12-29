// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { useState } from "react";
import { useModelOptions } from "./modelOptions";

export function ModelSelect({
  session = false,
  value,
  onChange,
  disabled,
}: {
  session?: boolean;
  value?: string;
  onChange?: (alias: string) => void;
  disabled?: boolean;
}) {
  const { data, isError } = useModelOptions();
  const [choice, setChoice] = useState("");
  const alias = value ?? choice;
  const selected = data?.items.find((item) => item.alias === data.defaultAlias);
  const options = (data?.items ?? []).filter(
    (item) => item.alias !== "default",
  );
  const fallback = selected ? ` · ${selected.id}` : "";
  const picker = (
    <select
      aria-label={session ? "模型" : undefined}
      id="agent-model"
      name="model"
      disabled={disabled}
      className="h-10 w-full rounded-lg border bg-background px-3 text-sm"
      value={alias}
      onChange={(e) => (onChange ?? setChoice)(e.target.value)}
    >
      {session && <option value="">沿用 Agent 的模型</option>}
      <option
        value={session ? "default" : alias === "default" ? "default" : ""}
      >
        {session ? "平台默认" : "Platform default"}
        {fallback}
      </option>
      {alias &&
        alias !== "default" &&
        !options.some((item) => item.alias === alias) && (
          <option value={alias}>
            {alias} {data ? "(unavailable)" : ""}
          </option>
        )}
      {options.map((item) => (
        <option key={item.alias} value={item.alias}>
          {item.alias !== item.id && `${item.alias} · `}
          {item.provider} / {item.id}
        </option>
      ))}
    </select>
  );
  return (
    <>
      {session ? <label>模型{picker}</label> : picker}
      {isError && (
        <small className="text-muted-foreground">
          {session
            ? "暂时无法获取模型列表，可沿用 Agent 配置。"
            : "Model list unavailable. The saved selection is preserved."}
        </small>
      )}
    </>
  );
}
