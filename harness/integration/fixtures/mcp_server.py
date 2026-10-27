"""Independent MCP fixture for real stdio/HTTP transport and crash tests."""
import argparse
import json
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("root")
parser.add_argument("--http", action="store_true")
parser.add_argument("--linger", action="store_true")
args = parser.parse_args()
root = Path(args.root)
root.mkdir(parents=True, exist_ok=True)
(root / "pid").write_text(str(os.getpid()))
log_lock = threading.Lock()
write_lock = threading.Lock()
cancelled = {}
secret = os.environ.get("FIXTURE_TOKEN", "")
value_schema = {"$defs": {"item": {"oneOf": [{"type": "integer", "minimum": 1},
                                            {"type": "string", "pattern": "^[a-z]+$"}]}},
                "type": "object", "properties": {"value": {"$ref": "#/$defs/item"}},
                "required": ["value"], "additionalProperties": False}
tools = [
    {"name": "echo", "description": "Echo a validated value", "inputSchema": value_schema,
     "outputSchema": value_schema},
    {"name": "fail", "inputSchema": {"type": "object"}, "outputSchema": value_schema},
    {"name": "sleep", "inputSchema": {"type": "object"}},
    {"name": "drop", "inputSchema": {"type": "object"}},
    {"name": "secret", "inputSchema": {"type": "object"}},
    {"name": "change", "inputSchema": {"type": "object"}},
    {"name": "bad_output", "inputSchema": {"type": "object"}, "outputSchema": value_schema},
    {"name": "unsupported", "inputSchema": {"type": "object", "$ref": "http://127.0.0.1:1/must-not-fetch"}},
]


def record(value):
    with log_lock:
        with (root / "requests.jsonl").open("a") as out:
            out.write(json.dumps(value, ensure_ascii=False) + "\n")
            out.flush()
            os.fsync(out.fileno())


def dispatch(message, send):
    method = message.get("method")
    params = message.get("params", {})
    record({"method": method, "id": message.get("id"), "tool": params.get("name"),
            "cancelledId": params.get("requestId")})
    if method == "notifications/cancelled":
        cancelled.setdefault(params["requestId"], threading.Event()).set()
        return
    if "id" not in message:
        return
    request_id = message["id"]
    if method == "initialize":
        result = {"protocolVersion": "2025-11-25", "capabilities": {"tools": {"listChanged": True}},
                  "serverInfo": {"name": "harness-fixture", "version": "1"}}
    elif method == "tools/list":
        result = {"tools": tools[2:]} if params.get("cursor") else {"tools": tools[:2], "nextCursor": "page-2"}
    elif method == "tools/call":
        name = params["name"]
        if name == "drop":
            with (root / "effects").open("a") as out:
                out.write("effect\n")
                out.flush()
                os.fsync(out.fileno())
            os._exit(17)
        if name == "sleep":
            if cancelled.setdefault(request_id, threading.Event()).wait(30):
                return
        if name == "change":
            send({"jsonrpc": "2.0", "method": "notifications/tools/list_changed"})
        if name == "fail":
            result = {"content": [{"type": "text", "text": "expected tool failure"}], "isError": True}
        elif name == "secret":
            result = {"content": [{"type": "text", "text": "credential=" + secret}]}
        elif name == "bad_output":
            result = {"content": [], "structuredContent": {"value": False}}
        else:
            result = {"content": [{"type": "text", "text": "echo λ"}], "structuredContent": params.get("arguments", {})}
    else:
        send({"jsonrpc": "2.0", "id": request_id, "error": {"code": -32601, "message": "unknown method"}})
        return
    send({"jsonrpc": "2.0", "id": request_id, "result": result})


def stdio():
    def send(value):
        with write_lock:
            print(json.dumps(value, ensure_ascii=False), flush=True)
    for line in sys.stdin:
        message = json.loads(line)
        if message.get("method") == "tools/call":
            threading.Thread(target=dispatch, args=(message, send), daemon=True).start()
        else:
            dispatch(message, send)
    if args.linger:
        while True:
            time.sleep(10)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def do_POST(self):
        message = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        initializing = message.get("method") == "initialize"
        record({"http": True, "version": self.headers.get("MCP-Protocol-Version"),
                "session": self.headers.get("Mcp-Session-Id"),
                "authorized": self.headers.get("Authorization") == "Bearer fixture-token"})
        if not initializing and (self.headers.get("MCP-Protocol-Version") != "2025-11-25"
                                 or self.headers.get("Mcp-Session-Id") != "fixture-session"):
            self.send_response(400)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if "id" not in message:
            dispatch(message, lambda _: None)
            self.send_response(202)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        streaming = self.path == "/sse"
        if streaming:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Connection", "close")
            if initializing:
                self.send_header("Mcp-Session-Id", "fixture-session")
            self.end_headers()
            def send(value):
                self.wfile.write(("data: " + json.dumps(value, ensure_ascii=False) + "\n\n").encode())
                self.wfile.flush()
            try:
                send({"jsonrpc": "2.0", "method": "notifications/progress", "params": {"progressToken": "fixture", "progress": 1}})
                dispatch(message, send)
            except (BrokenPipeError, ConnectionResetError):
                pass
            self.close_connection = True
        else:
            messages = []
            dispatch(message, messages.append)
            if not messages:
                self.close_connection = True
                return
            data = json.dumps(messages[-1], ensure_ascii=False).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            if initializing:
                self.send_header("Mcp-Session-Id", "fixture-session")
            self.end_headers()
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                pass


if args.http:
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    (root / "port").write_text(str(server.server_port))
    server.serve_forever()
else:
    stdio()
