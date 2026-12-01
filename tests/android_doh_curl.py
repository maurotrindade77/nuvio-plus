#!/usr/bin/env python3
"""Exercise the same resolver hook used by the APK against loopback HTTP."""
import ctypes as C
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import socket
import sys
from threading import Thread


class Origin(BaseHTTPRequestHandler):
    def do_GET(self):
        requests.append((self.headers["Host"], self.headers["Range"],
                         self.headers["Authorization"], self.headers["X-Addon-Key"]))
        if self.path == "/redirect":
            self.send_response(302)
            self.send_header("Location", f"http://cdn.invalid:{self.server.server_port}/range")
        else:
            self.send_response(206)
            self.send_header("Content-Range", "bytes 42-44/100")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, *_):
        pass


curl = C.CDLL(sys.argv[1])
libc = C.CDLL(None)
libc.strdup.argtypes = [C.c_char_p]
libc.strdup.restype = C.c_void_p
Callback = C.CFUNCTYPE(C.c_void_p, C.c_char_p)
requests, names = [], []


@Callback
def resolver(host):
    names.append(host)
    if host in (b"addon.invalid", b"cdn.invalid"):
        return libc.strdup(b"127.0.0.1")
    return None


curl.nuvio_curl_resolver_v1.argtypes = [Callback]
curl.nuvio_curl_resolver_v1.restype = None
curl.curl_easy_init.restype = C.c_void_p
curl.curl_easy_cleanup.argtypes = [C.c_void_p]
curl.curl_easy_perform.argtypes = [C.c_void_p]
curl.curl_easy_setopt.argtypes = [C.c_void_p, C.c_int]
curl.curl_slist_append.argtypes = [C.c_void_p, C.c_char_p]
curl.curl_slist_append.restype = C.c_void_p
curl.curl_slist_free_all.argtypes = [C.c_void_p]

curl.nuvio_curl_resolver_v1(resolver)
assert curl.curl_global_init(C.c_long(3)) == 0
with ThreadingHTTPServer(("127.0.0.1", 0), Origin) as server:
    worker = Thread(target=server.serve_forever, daemon=True)
    worker.start()
    port = server.server_port

    def get(host, path):
        handle = curl.curl_easy_init()
        headers = None
        try:
            for header in (b"Range: bytes=42-44", b"Authorization: example", b"X-Addon-Key: example"):
                headers = curl.curl_slist_append(headers, header)
                assert headers
            for option, value in (
                (10002, C.c_char_p(f"http://{host}:{port}{path}".encode())),
                (10004, C.c_char_p(b"")),
                (52, C.c_long(1)),
                (99, C.c_long(1)),
                (155, C.c_long(4000)),
                (10023, C.c_void_p(headers)),
            ):
                assert curl.curl_easy_setopt(handle, option, value) == 0
            return curl.curl_easy_perform(handle)
        finally:
            curl.curl_easy_cleanup(handle)
            curl.curl_slist_free_all(headers)

    try:
        assert get("addon.invalid", "/redirect") == 0
        assert list(dict.fromkeys(names)) == [b"addon.invalid", b"cdn.invalid"], names
        assert requests == [(f"addon.invalid:{port}", "bytes=42-44", "example", "example"),
                            (f"cdn.invalid:{port}", "bytes=42-44", None, None)], requests
        assert get("missing.invalid", "/range") == 6
        assert names[-1:] == [b"missing.invalid"]
        queries = len(names)
        assert len(requests) == 2
        # When this fixture alias is in /etc/hosts, the platform resolver
        # can answer it. A failure from the hook must still prevent curl
        # from acquiring the platform answer.
        if "ip6-localhost" in Path("/etc/hosts").read_text().split():
            assert socket.getaddrinfo("ip6-localhost", port, socket.AF_INET6)
            assert get("ip6-localhost", "/range") == 6
            assert names[-1:] == [b"ip6-localhost"]
            assert len(requests) == 2
            queries = len(names)
        assert get("127.0.0.1", "/range") == 0
        assert len(names) == queries
    finally:
        server.shutdown()
        worker.join()

print("PASS: curl resolves both redirect hosts through the hook, preserves Range, strips credentials and fails closed.")
