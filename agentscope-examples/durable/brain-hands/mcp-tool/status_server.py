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
