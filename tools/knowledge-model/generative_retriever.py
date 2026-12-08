"""Train a decoder-only model to predict LearnHub chunk IDs from keywords."""

from __future__ import annotations

import argparse
from collections import Counter
from contextlib import nullcontext
from dataclasses import asdict, dataclass
import hashlib
import json
import math
from pathlib import Path
import random
import re
import time
import unicodedata

import torch
from torch import nn
from torch.nn import functional as F


PAD, UNKNOWN, QUERY, DOCUMENT, PREDICT = range(5)
VOCAB_LIMIT = 16384
TOKEN = re.compile(r"[\u3400-\u9fff]|[a-z0-9]+(?:\+\+|#)?")
WORD = re.compile(r"[a-z0-9]")
STOPWORDS = frozenset("a an and are as at be by can do does for from how in is it of on or that the their this to was what when where which who why with would".split())


def tokenize(text: str) -> list[str]:
    return TOKEN.findall(unicodedata.normalize("NFKC", text).casefold())


def read_json(path: Path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write_json(path: Path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


def train_rows(path: Path):
    raw = path.read_bytes()
    rows = [json.loads(line) for line in raw.decode("utf-8-sig").split("\n") if line.strip()]
    keys = [row["key"] for row in rows]
    if len(keys) < 2 or len(set(keys)) != len(keys):
        raise ValueError("Training requires at least two distinct chunk IDs")
    return rows, hashlib.sha256(raw).hexdigest()


@dataclass(frozen=True)
class Config:
    vocabulary_size: int
    chunk_count: int
    source_count: int
    context: int
    width: int = 128
    heads: int = 4
    layers: int = 3


class DecoderLayer(nn.Module):
    def __init__(self, width: int, heads: int):
        super().__init__()
        self.heads = heads
        self.attention_norm = nn.LayerNorm(width)
        self.qkv = nn.Linear(width, width * 3, bias=False)
        self.attention_out = nn.Linear(width, width, bias=False)
        self.ff_norm = nn.LayerNorm(width)
        self.ff = nn.Sequential(nn.Linear(width, width * 4), nn.GELU(approximate="tanh"), nn.Linear(width * 4, width))

    def forward(self, hidden):
        batch, length, width = hidden.shape
        qkv = self.qkv(self.attention_norm(hidden))
        q, k, v = qkv.view(batch, length, 3, self.heads, width // self.heads).permute(2, 0, 3, 1, 4).unbind(0)
        attention = F.scaled_dot_product_attention(q, k, v, is_causal=True)
        hidden = hidden + self.attention_out(attention.transpose(1, 2).reshape(batch, length, width))
        return hidden + self.ff(self.ff_norm(hidden))


class IdDecoder(nn.Module):
    def __init__(self, config: Config):
        super().__init__()
        self.words = nn.Embedding(config.vocabulary_size, config.width, padding_idx=PAD)
        self.positions = nn.Embedding(config.context, config.width)
        self.blocks = nn.Sequential(*(DecoderLayer(config.width, config.heads) for _ in range(config.layers)))
        self.norm = nn.LayerNorm(config.width)
        self.summary_norm = nn.LayerNorm(config.width)
        self.source_logits = nn.Linear(config.width, config.source_count, bias=False)
        # Each class is a single output token reserved for one real chunk ID.
        self.id_token_logits = nn.Linear(config.width, config.chunk_count, bias=False)
        self.apply(self.initialize)

    @staticmethod
    def initialize(module):
        if isinstance(module, (nn.Linear, nn.Embedding)):
            nn.init.normal_(module.weight, std=0.02)
        if isinstance(module, nn.Linear) and module.bias is not None:
            nn.init.zeros_(module.bias)

    def forward(self, tokens, output_positions):
        positions = torch.arange(tokens.size(1), device=tokens.device)
        words = self.words(tokens)
        hidden = self.blocks(words + self.positions(positions))
        content_mask = (positions > 0) & (positions < output_positions[:, None])
        summary = (words * content_mask.unsqueeze(-1)).sum(dim=1) / content_mask.sum(dim=1).clamp_min(1).unsqueeze(-1)
        selected = hidden[torch.arange(hidden.size(0), device=tokens.device), output_positions]
        prediction = self.norm(selected + self.summary_norm(summary))
        return self.source_logits(prediction), self.id_token_logits(prediction)


def source_groups(chunk_ids):
    source_ids = [key.rsplit(":", 1)[0] for key in chunk_ids]
    label = {source: index for index, source in enumerate(dict.fromkeys(source_ids))}
    return [label[source] for source in source_ids], len(label)


def encode(words, mode, vocabulary, context):
    ids = [mode, *(vocabulary.get(word, UNKNOWN) for word in words[:context - 2]), PREDICT]
    return ids + [PAD] * (context - len(ids)), len(ids) - 1


def sample_spans(words: list[str], rng: random.Random, used: set[int], count: int):
    spans = []
    for _ in range(count):
        width = rng.randint(4, 13)
        choices = range(max(1, len(words) - width + 1))
        start = rng.choice(choices)
        if start in used:
            continue
        used.add(start)
        spans.extend(words[start:start + width])
    return spans


def salient_words(words, document_frequency, rng):
    # Use contiguous phrases for Han characters and keep Latin technical words whole.
    candidates = []
    for offset, word in enumerate(words):
        if WORD.match(word):
            if word not in STOPWORDS:
                candidates.append((offset, [word], document_frequency[word]))
        elif offset % 2 == 0:
            phrase = []
            for term in words[offset:offset + rng.randint(2, 4)]:
                if WORD.match(term):
                    break
                phrase.append(term)
            if len(phrase) > 1:
                frequency = sum(document_frequency[term] for term in phrase) / len(phrase)
                candidates.append((offset, phrase, frequency))
    candidates.sort(key=lambda item: item[2])
    pool = candidates[:40]
    chosen = rng.sample(pool, min(len(pool), 12))
    chosen.sort(key=lambda item: item[0])
    return [term for _, phrase, _ in chosen for term in phrase]


def prepare(rows, context, seed):
    rng = random.Random(seed)
    documents = [tokenize(row["text"]) for row in rows]
    headings = [tokenize(f'{row.get("heading") or ""} {row.get("title") or ""}')[:18] for row in rows]
    frequency = Counter()
    for words, metadata in zip(documents, headings):
        frequency.update(set(words + metadata))
    vocabulary = {word: index + 5 for index, (word, _) in enumerate(
        sorted(frequency.items(), key=lambda pair: (-pair[1], pair[0]))[:VOCAB_LIMIT - 5]
    )}
    inputs, positions, labels = [], [], []
    for label, (words, metadata) in enumerate(zip(documents, headings)):
        start = rng.randrange(max(1, len(words) - context + len(metadata) + 2))
        excerpt = words[start:start + context - 2 - len(metadata)]
        offsets = set()
        views = (
            (DOCUMENT, metadata + excerpt),
            (QUERY, sample_spans(words, rng, offsets, 3)),
            (QUERY, metadata + sample_spans(words, rng, offsets, 2)),
            (QUERY, salient_words(words, frequency, rng)),
        )
        unique = set()
        for mode, view in views:
            tokens, position = encode(view, mode, vocabulary, context)
            key = tuple(tokens)
            if position == 1 or key in unique:
                continue
            unique.add(key)
            inputs.append(tokens)
            positions.append(position)
            labels.append(label)
    return vocabulary, (inputs, positions, labels)


def amp(device):
    if device.type == "cuda" and torch.cuda.is_bf16_supported():
        return torch.autocast(device_type="cuda", dtype=torch.bfloat16)
    return nullcontext()


def train(args, device):
    start = time.perf_counter()
    torch.manual_seed(args.seed)
    rows, digest = train_rows(args.corpus)
    vocabulary, examples = prepare(rows, args.context, args.seed)
    chunk_ids = [row["key"] for row in rows]
    source_labels, source_count = source_groups(chunk_ids)
    source_of_chunk = torch.tensor(source_labels, device=device)
    source_sizes = source_of_chunk.bincount()
    source_weights = (source_sizes.float().median() / source_sizes.float()).sqrt()
    config = Config(len(vocabulary) + 5, len(rows), source_count, args.context)
    all_inputs, all_positions, all_labels = (torch.tensor(array, device=device) for array in examples)
    model = IdDecoder(config).to(device)
    optimizer = torch.optim.AdamW(model.parameters(), lr=0.0015, weight_decay=0.01, fused=device.type == "cuda")
    steps = math.ceil(len(all_labels) / args.batch_size) * args.epochs
    warmup = min(75, max(1, steps // 12))
    schedule = torch.optim.lr_scheduler.LambdaLR(optimizer, lambda step: min(1.0, (step + 1) / warmup) if step < warmup
        else 0.15 + 0.85 * (1 + math.cos(math.pi * (step - warmup) / max(steps - warmup, 1))) / 2)
    print(f"{len(rows)} chunks, {len(all_labels)} samples, {config.vocabulary_size} input tokens, {device}", flush=True)
    history = []
    for epoch in range(args.epochs):
        batch_losses, batch_hits, batch_source_hits = [], [], []
        order = torch.randperm(len(all_labels), device=device)
        for batch in order.split(args.batch_size):
            targets = all_labels[batch]
            source_targets = source_of_chunk[targets]
            optimizer.zero_grad(set_to_none=True)
            with amp(device):
                doc_logits, chunk_logits = model(all_inputs[batch], all_positions[batch])
                candidates = source_targets[:, None] == source_of_chunk
                local_logits = chunk_logits.float().masked_fill(~candidates, -torch.inf)
                chunk_loss = F.cross_entropy(local_logits, targets)
                source_loss = F.cross_entropy(doc_logits.float(), source_targets, weight=source_weights)
                loss = source_loss + chunk_loss
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
            schedule.step()
            batch_losses.append(loss.detach() * batch.numel())
            source_hit = doc_logits.detach().argmax(dim=1) == source_targets
            batch_hits.append(((local_logits.detach().argmax(dim=1) == targets) & source_hit).sum())
            batch_source_hits.append(source_hit.sum())
        value = torch.stack(batch_losses).sum().item() / len(all_labels)
        if not math.isfinite(value):
            raise RuntimeError("Training loss is non-finite")
        accuracy = torch.stack(batch_hits).sum().item() / len(all_labels)
        source_accuracy = torch.stack(batch_source_hits).sum().item() / len(all_labels)
        history.append({"loss": value, "trainChunkHit1": accuracy, "trainSourceHit1": source_accuracy})
        print(f"Epoch {epoch + 1}/{args.epochs}, loss {value:.4f}, train source Hit@1 {source_accuracy:.1%}, "
              f"chunk Hit@1 {accuracy:.1%}", flush=True)

    params = sum(param.numel() for param in model.parameters())
    args.model.parent.mkdir(parents=True, exist_ok=True)
    temporary = args.model.with_suffix(args.model.suffix + ".tmp")
    torch.save({
        "version": 2, "config": asdict(config), "state": model.cpu().state_dict(),
        "vocabulary": vocabulary, "chunk_ids": chunk_ids, "corpusSha256": digest,
    }, temporary)
    temporary.replace(args.model)
    write_json(args.model.with_suffix(".training.json"), {
        "method": "randomly initialized causal Transformer, source and grouped chunk ID token prediction",
        "files": len({row["sourceId"] for row in rows}), "chunks": len(rows), "samples": len(all_labels),
        "parameters": params, "config": asdict(config), "seed": args.seed, "epochs": args.epochs,
        "batchSize": args.batch_size, "steps": steps, "history": history, "corpusSha256": digest,
        "device": str(device), "seconds": round(time.perf_counter() - start, 2),
        "peakGpuMiB": round(torch.cuda.max_memory_allocated(device) / 2**20) if device.type == "cuda" else None,
    })


class GenerativeRetriever:
    def __init__(self, path: Path, device: torch.device):
        checkpoint = torch.load(path, map_location="cpu", weights_only=True)
        if checkpoint["version"] != 2:
            raise ValueError("Unsupported checkpoint version")
        self.device = device
        self.config = Config(**checkpoint["config"])
        self.vocabulary = checkpoint["vocabulary"]
        self.chunk_ids = checkpoint["chunk_ids"]
        labels, _ = source_groups(self.chunk_ids)
        self.chunk_sources = torch.tensor(labels, device=device)
        self.corpus_sha256 = checkpoint["corpusSha256"]
        self.model = IdDecoder(self.config)
        self.model.load_state_dict(checkpoint["state"])
        self.model.to(device).eval()

    @torch.inference_mode()
    def rank(self, keywords: list[str], limit: int | None = None) -> list[dict]:
        words = [word for keyword in keywords for word in tokenize(keyword)]
        if not any(word in self.vocabulary for word in words):
            return []
        tokens, position = encode(words, QUERY, self.vocabulary, self.config.context)
        source_logits, chunk_logits = self.model(torch.tensor([tokens[:position + 1]], device=self.device),
                                                torch.tensor([position], device=self.device))
        local_scores = chunk_logits[0]
        source_best = torch.full((self.config.source_count,), -torch.inf, device=self.device)
        source_best.scatter_reduce_(0, self.chunk_sources, local_scores, reduce="amax", include_self=True)
        # Anchor each source's highest-scoring chunk at its source token score.
        # Within a source, the chunk token scores determine the order.
        scores = source_logits[0, self.chunk_sources] + local_scores - source_best[self.chunk_sources]
        ranked = scores.argsort(descending=True, stable=True)
        if limit is not None:
            ranked = ranked[:limit]
        indices = ranked.tolist()
        values = scores[ranked].tolist()
        return [{"chunkId": self.chunk_ids[index], "logit": logit} for index, logit in zip(indices, values)]


def evaluate(args, device):
    retriever = GenerativeRetriever(args.model, device)
    evaluation_bytes = args.evaluation.read_bytes()
    suite = json.loads(evaluation_bytes.decode("utf-8-sig"))
    retriever.rank(["probe"], limit=1)
    cases = []
    for case in suite["cases"]:
        start = time.perf_counter()
        ranked = retriever.rank([case["question"]])
        elapsed = (time.perf_counter() - start) * 1000
        keys = [hit["chunkId"] for hit in ranked]
        sources = list(dict.fromkeys(key.rsplit(":", 1)[0] for key in keys))
        cases.append({"id": case["id"], "rankedSourceIds": sources[:10], "passageKeys": keys[:20],
                      "elapsedMs": round(elapsed, 3)})
    write_json(args.output, {"cases": cases, "corpusSha256": retriever.corpus_sha256,
                             "evaluationSha256": hashlib.sha256(evaluation_bytes).hexdigest()})
    print(f"Evaluated saved model on {len(cases)} fixed questions", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device", default="auto")
    commands = parser.add_subparsers(dest="action", required=True)
    training = commands.add_parser("train")
    training.add_argument("--corpus", type=Path, required=True)
    training.add_argument("--model", type=Path, required=True)
    training.add_argument("--context", type=int, default=72)
    training.add_argument("--epochs", type=int, default=7)
    training.add_argument("--batch-size", type=int, default=96)
    training.add_argument("--seed", type=int, default=20261207)
    evaluation = commands.add_parser("evaluate")
    evaluation.add_argument("--model", type=Path, required=True)
    evaluation.add_argument("--evaluation", type=Path, required=True)
    evaluation.add_argument("--output", type=Path, required=True)
    query = commands.add_parser("query")
    query.add_argument("--model", type=Path, required=True)
    query.add_argument("--keywords", nargs="+", required=True)
    query.add_argument("--top-k", type=int, default=5)
    args = parser.parse_args()
    device = torch.device(args.device if args.device != "auto" else ("cuda" if torch.cuda.is_available() else "cpu"))
    if args.action == "train":
        if args.context < 24 or args.epochs < 1 or args.batch_size < 1:
            parser.error("training requires context >= 24 and positive epochs and batch size")
        train(args, device)
    elif args.action == "evaluate":
        evaluate(args, device)
    else:
        if args.top_k < 1:
            parser.error("top-k must be positive")
        retriever = GenerativeRetriever(args.model, device)
        print(json.dumps({"hits": retriever.rank(args.keywords, limit=args.top_k)}, ensure_ascii=False))


if __name__ == "__main__":
    main()
