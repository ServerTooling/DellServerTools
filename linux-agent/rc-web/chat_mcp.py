#!/usr/bin/env python3
"""The MCP server an in-app chat's Claude starts (stdio, newline-delimited JSON-RPC). Two tools:

  approve      Claude's permission prompt (`--permission-prompt-tool mcp__claude_rc__approve`): asks the phone
               through the chat runner and waits for Allow once / Deny.
  share_file   puts a file Claude made into the chat, so the phone can open or download it.

Both go to the chat runner over its unix socket (chat_runner.py). Standard library only.

Usage: chat_mcp.py RUNNER_SOCKET
"""
import json
import socket
import sys

SERVER_INFO = {"name": "claude_rc", "version": "1"}
TOOLS = [
    {"name": "approve",
     "description": "Asks the user on their phone whether Claude may use a tool.",
     "inputSchema": {"type": "object", "properties": {
         "tool_name": {"type": "string"}, "input": {"type": "object"}, "tool_use_id": {"type": "string"}},
         "required": ["tool_name", "input"]}},
    {"name": "share_file",
     "description": "Shares a file you created or changed with the user's phone, where they can open or download "
                    "it. Use it for anything the user should look at: reports, images, logs, archives.",
     "inputSchema": {"type": "object", "properties": {
         "path": {"type": "string", "description": "Path of the file on this PC (absolute or relative to the "
                                                   "project folder)."},
         "caption": {"type": "string", "description": "One short line saying what it is."}},
         "required": ["path"]}},
]


def runner(sock_path, req, timeout=None):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    with s:
        s.connect(sock_path)
        s.sendall((json.dumps(req) + "\n").encode())
        buf = b""
        while not buf.endswith(b"\n"):
            chunk = s.recv(65536)
            if not chunk:
                break
            buf += chunk
    return json.loads(buf or b"{}")


def text(t, error=False):
    return {"content": [{"type": "text", "text": t}], "isError": error}


def call_tool(sock_path, name, args):
    if name == "approve":
        inp = args.get("input") if isinstance(args.get("input"), dict) else {}
        try:
            r = runner(sock_path, {"op": "ask", "tool": args.get("tool_name"), "input": inp,
                                   "toolUseId": args.get("tool_use_id")})
        except (OSError, ValueError):
            r = {"allow": False, "message": "The phone app couldn't be asked."}
        if r.get("allow"):
            return text(json.dumps({"behavior": "allow", "updatedInput": inp}))
        return text(json.dumps({"behavior": "deny", "message": r.get("message") or "Denied from the phone."}))
    if name == "share_file":
        try:
            r = runner(sock_path, {"op": "share", "path": args.get("path"), "caption": args.get("caption")}, 120)
        except (OSError, ValueError) as e:
            return text(f"Couldn't share it: {e}", True)
        if r.get("ok"):
            return text(f"Shared {r.get('name')} with the user's phone.")
        return text(f"Couldn't share it: {r.get('error')}", True)
    return None


def handle(sock_path, msg):
    method, mid = msg.get("method"), msg.get("id")
    if mid is None:
        return None  # a notification (e.g. notifications/initialized): nothing to answer
    if method == "initialize":
        version = (msg.get("params") or {}).get("protocolVersion") or "2025-06-18"
        result = {"protocolVersion": version, "capabilities": {"tools": {}}, "serverInfo": SERVER_INFO}
    elif method == "ping":
        result = {}
    elif method == "tools/list":
        result = {"tools": TOOLS}
    elif method == "tools/call":
        p = msg.get("params") or {}
        result = call_tool(sock_path, p.get("name"), p.get("arguments") or {})
        if result is None:
            return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32602, "message": "unknown tool"}}
    else:
        return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "method not found"}}
    return {"jsonrpc": "2.0", "id": mid, "result": result}


def main(argv):
    if len(argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    import threading
    out_lock = threading.Lock()

    def reply(msg):
        resp = handle(argv[1], msg)
        if resp is not None:
            with out_lock:
                sys.stdout.write(json.dumps(resp) + "\n")
                sys.stdout.flush()

    for line in sys.stdin:
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        if isinstance(msg, dict):
            # Tool calls can wait minutes for the phone; answer each on its own thread so pings still work.
            threading.Thread(target=reply, args=(msg,), daemon=True).start()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
