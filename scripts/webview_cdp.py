"""Minimal Chrome DevTools client for a debuggable Android WebView (standard library only)."""
import base64, json, os, socket, struct, urllib.request, urllib.parse

class WebViewCDP:
    def __init__(self, port=9222, timeout=12):
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/json", timeout=timeout) as r:
            pages = json.load(r)
        target = next((p for p in pages if p.get("type") == "page" and "sanket-latch-mic" in p.get("url", "")), None)
        if target is None:
            raise RuntimeError("Latch Mic WebView page not found")
        url = urllib.parse.urlparse(target["webSocketDebuggerUrl"])
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=timeout)
        self.sock.settimeout(timeout)
        key = base64.b64encode(os.urandom(16)).decode()
        path = url.path + (("?" + url.query) if url.query else "")
        self.sock.sendall((
            f"GET {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n"
            f"Upgrade: websocket\r\nConnection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
        ).encode())
        header = b""
        while b"\r\n\r\n" not in header:
            c = self.sock.recv(1)
            if not c:
                raise RuntimeError("WebView closed the DevTools handshake")
            header += c
        if b" 101 " not in header.split(b"\r\n")[0]:
            raise RuntimeError("WebView rejected the DevTools handshake")
        self.seq = 0

    def _read(self, n):
        data = b""
        while len(data) < n:
            chunk = self.sock.recv(n - len(data))
            if not chunk:
                raise RuntimeError("WebView closed the DevTools connection")
            data += chunk
        return data

    def _send(self, payload, opcode=1):
        mask = os.urandom(4)
        n = len(payload)
        head = bytes([0x80 | opcode])
        if n < 126:
            head += bytes([0x80 | n])
        elif n < 65536:
            head += bytes([0x80 | 126]) + struct.pack("!H", n)
        else:
            head += bytes([0x80 | 127]) + struct.pack("!Q", n)
        self.sock.sendall(head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))

    def _receive(self):
        message = b""
        while True:
            a, b = self._read(2)
            opcode = a & 15
            n = b & 127
            if n == 126:
                n = struct.unpack("!H", self._read(2))[0]
            elif n == 127:
                n = struct.unpack("!Q", self._read(8))[0]
            mask = self._read(4) if b & 128 else None
            data = self._read(n)
            if mask:
                data = bytes(c ^ mask[i % 4] for i, c in enumerate(data))
            if opcode == 8:
                raise RuntimeError("WebView closed the DevTools connection")
            if opcode == 9:
                self._send(data, 10)
                continue
            if opcode == 10:
                continue
            message += data
            if a & 128:
                return message

    def evaluate(self, expression):
        e = expression.strip()
        if e.startswith("() =>"):
            e = f"({e})()"
        self.seq += 1
        self._send(json.dumps({
            "id": self.seq,
            "method": "Runtime.evaluate",
            "params": {"expression": e, "returnByValue": True, "awaitPromise": True, "userGesture": True}
        }).encode())
        while True:
            msg = json.loads(self._receive())
            if msg.get("id") != self.seq:
                continue
            if "error" in msg:
                raise RuntimeError(str(msg["error"]))
            result = msg.get("result", {})
            if result.get("exceptionDetails"):
                raise RuntimeError("JavaScript evaluation failed: " + str(result["exceptionDetails"].get("text")))
            return result.get("result", {}).get("value")
