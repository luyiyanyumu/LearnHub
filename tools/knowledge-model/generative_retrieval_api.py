"""Serve a trained LearnHub chunk-ID model on the local machine."""

import argparse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path

import torch

from generative_retriever import GenerativeRetriever


MAX_REQUEST_BYTES = 16_384
MAX_RESULTS = 50


class RetrievalHandler(BaseHTTPRequestHandler):
    timeout = 5

    def log_message(self, format, *args):
        pass

    def reply(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path != "/healthz":
            self.reply(HTTPStatus.NOT_FOUND, {"error": "Route not found"})
            return
        self.reply(HTTPStatus.OK, {"status": "ready", "corpusSha256": self.server.retriever.corpus_sha256})

    def do_POST(self):
        if self.path != "/v1/retrieve":
            self.reply(HTTPStatus.NOT_FOUND, {"error": "Route not found"})
            return
        try:
            content_length = int(self.headers.get("Content-Length", ""))
            if content_length < 1:
                raise ValueError("Empty request")
            if content_length > MAX_REQUEST_BYTES:
                self.reply(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"error": "Request is too large"})
                return
            body = json.loads(self.rfile.read(content_length))
        except (ValueError, TimeoutError):
            self.reply(HTTPStatus.BAD_REQUEST, {"error": "Expected a JSON object"})
            return
        if not isinstance(body, dict):
            self.reply(HTTPStatus.BAD_REQUEST, {"error": "Expected a JSON object"})
            return
        keywords = body.get("keywords")
        limit = body.get("topK", 5)
        if not isinstance(keywords, list) or not keywords or not all(isinstance(word, str) and word.strip() for word in keywords):
            self.reply(HTTPStatus.BAD_REQUEST, {"error": "keywords must be a non-empty list of text strings"})
            return
        if type(limit) is not int or not 1 <= limit <= MAX_RESULTS:
            self.reply(HTTPStatus.BAD_REQUEST, {"error": f"topK must be an integer from 1 to {MAX_RESULTS}"})
            return
        retriever = self.server.retriever
        try:
            hits = retriever.rank(keywords, limit=limit)
        except RuntimeError:
            self.reply(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "Model inference failed"})
            return
        self.reply(HTTPStatus.OK, {"corpusSha256": retriever.corpus_sha256, "hits": hits})


class RetrievalServer(HTTPServer):
    def __init__(self, retriever, port):
        self.retriever = retriever
        super().__init__(("127.0.0.1", port), RetrievalHandler)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--port", type=int, default=8767)
    parser.add_argument("--device", default="cpu")
    args = parser.parse_args()
    device = args.device
    if device == "auto":
        device = "cuda" if torch.cuda.is_available() else "cpu"
    retriever = GenerativeRetriever(args.model, torch.device(device))
    with RetrievalServer(retriever, args.port) as server:
        print(f"Generative retriever ready at http://127.0.0.1:{server.server_port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
