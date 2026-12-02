"""HTTPS fixture for Compose acceptance only. Returns deterministic vectors/drafts; no upstream requests."""
import json
import ssl
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DRAFT = "请在登录页使用注册邮箱接收验证码，再重设密码。"


class ModelFixture(BaseHTTPRequestHandler):
    def request_body(self):
        max_size = 1_000_000
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            body = bytearray()
            while True:
                line = self.rfile.readline(128)
                size = int(line.split(b";", 1)[0].strip(), 16)
                if size == 0:
                    while self.rfile.readline(4096) not in (b"\r\n", b""):
                        pass
                    return bytes(body)
                if size < 0 or size + len(body) > max_size:
                    raise ValueError("invalid chunk size")
                block = self.rfile.read(size)
                if len(block) != size or self.rfile.read(2) != b"\r\n":
                    raise ValueError("invalid chunk")
                body.extend(block)
        length = int(self.headers.get("Content-Length", "0"))
        if not 0 < length <= max_size:
            raise ValueError("invalid body length")
        return self.rfile.read(length)

    def do_POST(self):
        try:
            request = json.loads(self.request_body())
        except (ValueError, OSError):
            print("FIXTURE_REQUEST_INVALID", flush=True)
            self.send_error(400)
            return
        if self.path == "/v1/embeddings" and request.get("dimensions") == 2048:
            result = {"model": request["model"], "data": [
                {"index": i, "embedding": [1.0] + [0.0] * 2047}
                for i, _ in enumerate(request["input"])
            ]}
        elif self.path == "/v1/chat/completions" and request.get("model") == "synthetic-chat":
            source = json.loads(request["messages"][-1]["content"])
            if not source.get("knowledge"):
                self.send_error(400)
                return
            result = {"choices": [{"message": {"content": DRAFT}, "finish_reason": "stop"}]}
        else:
            self.send_error(404)
            return
        payload = json.dumps(result).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
        print("FIXTURE_RESPONSE_OK", flush=True)

    def log_message(self, *_):
        pass  # Never log request metadata, bodies, or headers.


if __name__ == "__main__":
    server = ThreadingHTTPServer(("0.0.0.0", 8443), ModelFixture)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain("/fixture/cert.pem", "/fixture/key.pem")
    server.socket = tls.wrap_socket(server.socket, server_side=True)
    server.serve_forever()
