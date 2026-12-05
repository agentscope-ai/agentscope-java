# Copyright 2024-2026 the original author or authors.
# SPDX-License-Identifier: Apache-2.0

"""Standalone MCP server for the Brain/Hands example. Requires mcp==1.26.0."""

from mcp.server.fastmcp import FastMCP

server = FastMCP("service-directory", host="127.0.0.1", port=8765)
SERVICES = {"billing": "operational", "search": "under maintenance"}


@server.tool(structured_output=False)
def get_service_status(service: str) -> str:
    """Look up the current status of a service."""
    return f"{service}: {SERVICES[service]}"


if __name__ == "__main__":
    server.run(transport="streamable-http")
