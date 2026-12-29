// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { useQuery } from "@tanstack/react-query";
import { useControlPlaneScope } from "@/app/ScopeContext";
import { api } from "@/lib/apiClient";

export type ModelOption = {
  alias: string;
  id: string;
  provider: string;
  deployed: boolean;
};
export type ModelOptions = {
  revision: number;
  defaultAlias: string;
  items: ModelOption[];
};
export function useModelOptions() {
  const { tenant, namespace } = useControlPlaneScope();
  return useQuery({
    queryKey: ["model-options", tenant, namespace],
    queryFn: () => api.get<ModelOptions>("/api/v1/managed-models"),
    retry: false,
  });
}
