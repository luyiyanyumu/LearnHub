"""Compare three retrieval runs on the same frozen questions and corpus."""

import argparse
import hashlib
import json
import math
import re
import statistics
import tempfile
import unicodedata
from pathlib import Path


LIMITS = (1, 3, 5, 10)
SOURCE_PATTERN = re.compile(r"file:\d+")
CHUNK_PATTERN = re.compile(r"file:\d+:\d+")
LABELS = {
    "learnhub-kb-fixed-v1": ("goldQuoteAt5Passages", "quotes"),
    "learnhub-rag-eval": ("keywordAnchorAt5Passages", "verifiedWords"),
}
REFERENCE_FILES = ("corpus.jsonl", "evaluation.json", "local-results.json", "rag-baseline.json")


class EvaluationError(ValueError):
    """A comparison contract error whose message contains no input text."""


def load_json(raw):
    return json.loads(raw.decode("utf-8-sig"))


def load_corpus(raw):
    chunks = {}
    for line in raw.decode("utf-8-sig").split("\n"):
        if not line.strip():
            continue
        row = json.loads(line)
        key = row.get("key")
        body = row.get("text")
        if not isinstance(key, str) or not CHUNK_PATTERN.fullmatch(key) or key in chunks:
            raise EvaluationError("Corpus chunk keys must be unique file passage IDs")
        if not isinstance(body, str) or not body.strip():
            raise EvaluationError("Corpus chunks need nonempty text")
        chunks[key] = body
    if not chunks:
        raise EvaluationError("The frozen corpus is empty")
    return chunks


def index_cases(document, arm):
    rows = document.get("cases")
    if not isinstance(rows, list) or not rows:
        raise EvaluationError(f"{arm} needs a nonempty cases array")
    cases = {}
    for row in rows:
        case_id = row.get("id")
        if not isinstance(case_id, str) or not case_id or case_id in cases:
            raise EvaluationError(f"{arm} contains a missing or duplicate case ID")
        if row.get("error"):
            raise EvaluationError(f"{arm} has a failed request")
        cases[case_id] = row
    return cases


def source_of(key):
    return key.rsplit(":", 1)[0]


def unique_ids(values, available, arm, field, max_size=None):
    if (
        not isinstance(values, list)
        or (max_size is not None and len(values) > max_size)
        or any(not isinstance(value, str) or value not in available for value in values)
        or len(set(values)) != len(values)
    ):
        raise EvaluationError(f"{arm} has an invalid {field} array")
    return values


def scored_inputs(row, chunks, sources, arm):
    elapsed = row.get("elapsedMs")
    if type(elapsed) not in (int, float) or not math.isfinite(elapsed) or elapsed < 0:
        raise EvaluationError(f"{arm} has an invalid latency")
    ranking = unique_ids(row.get("rankedSourceIds"), sources, arm, "rankedSourceIds", 10)
    if arm == "currentRag":
        passages = row.get("passages")
        if not isinstance(passages, list):
            raise EvaluationError("currentRag needs a passages array")
        keys = []
        for passage in passages:
            ref = passage.get("ref")
            if isinstance(ref, str) and SOURCE_PATTERN.fullmatch(ref):
                key = passage.get("passageKey")
                if not isinstance(key, str) or key not in chunks or source_of(key) != ref:
                    raise EvaluationError("A live RAG result is outside the frozen corpus")
                if chunks[key] != passage.get("text"):
                    raise EvaluationError("A live RAG result differs from the frozen corpus")
                keys.append(key)
        unique_ids(keys, chunks, arm, "file passage keys")
    else:
        keys = unique_ids(row.get("passageKeys"), chunks, arm, "passageKeys")
    returned_sources = list(dict.fromkeys(source_of(key) for key in keys))[:10]
    if ranking[:len(returned_sources)] != returned_sources or (not keys and ranking):
        raise EvaluationError(f"{arm} source and passage order disagree")
    return ranking, [(source_of(key), chunks[key]) for key in keys[:5]], elapsed, len(keys)


def normalize(body):
    return "".join(unicodedata.normalize("NFKC", body).lower().split())


def matched(group, passages, label):
    for alternative in group["alternatives"]:
        labels = [normalize(value) for value in alternative.get(label, [])]
        snippets = [text for source, text in passages if source == alternative["ref"]]
        if labels and all(any(value in text for text in snippets) for value in labels):
            return True
    return False


def score_case(case, inputs):
    ranking, passages, elapsed, passage_count = inputs
    ranks = {source: rank for rank, source in enumerate(ranking, start=1)}
    groups = case["evidenceGroups"]
    group_ranks = [
        min((ranks.get(alt["ref"], 11) for alt in group["alternatives"]), default=11)
        for group in groups
    ]
    first = min(group_ranks)
    report = {
        "firstSourceRank": first if first <= 10 else None,
        "allGroupsSourceAt5": all(rank <= 5 for rank in group_ranks),
        "goldQuoteAt5Passages": None,
        "keywordAnchorAt5Passages": None,
        "elapsedMs": elapsed,
        "distinctSourcesReturned": len(ranking),
        "filePassagesReturned": passage_count,
    }
    metric, label = LABELS[case["source"]]
    snippets = [(source, normalize(body)) for source, body in passages]
    report[metric] = all(matched(group, snippets, label) for group in groups)
    return report


def summarize(results):
    ranks = [row["firstSourceRank"] for row in results]
    scores = {
        "sourceHits": {str(k): sum(rank is not None and rank <= k for rank in ranks) for k in LIMITS},
        "allGroupsSourceAt5": sum(row["allGroupsSourceAt5"] for row in results),
        "mrrAt10": sum(1 / rank for rank in ranks if rank is not None) / len(results),
        "latencyMsMedian": statistics.median(row["elapsedMs"] for row in results),
    }
    for metric, _ in LABELS.values():
        eligible = [row[metric] for row in results if row[metric] is not None]
        scores[metric] = {"hits": sum(eligible), "eligible": len(eligible)}
    return scores


def validate_labels(case, sources):
    if case.get("source") not in LABELS:
        raise EvaluationError("Unknown evidence label category")
    groups = case.get("evidenceGroups")
    if not isinstance(groups, list) or not groups:
        raise EvaluationError("Each frozen case needs evidence groups")
    _, label = LABELS[case["source"]]
    for group in groups:
        alternatives = group.get("alternatives")
        if not isinstance(alternatives, list) or not alternatives:
            raise EvaluationError("Each frozen evidence group needs alternatives")
        for alternative in alternatives:
            values = alternative.get(label)
            if (
                alternative.get("ref") not in sources
                or not isinstance(values, list)
                or not values
                or any(not isinstance(value, str) or not normalize(value) for value in values)
            ):
                raise EvaluationError("Frozen labels need known sources and nonempty evidence")


def evaluate(reference_dir, prediction_file):
    corpus = (reference_dir / "corpus.jsonl").read_bytes()
    manifest = (reference_dir / "evaluation.json").read_bytes()
    chunks = load_corpus(corpus)
    sources = {source_of(key) for key in chunks}
    suite = load_json(manifest)
    corpus_digest = hashlib.sha256(corpus).hexdigest()
    evaluation_digest = hashlib.sha256(manifest).hexdigest()
    experiments = {
        "generative": load_json(prediction_file.read_bytes()),
        "localVector": load_json((reference_dir / "local-results.json").read_bytes()),
        "currentRag": load_json((reference_dir / "rag-baseline.json").read_bytes()),
    }
    for arm in ("generative", "localVector"):
        if (
            experiments[arm].get("evaluationSha256") != evaluation_digest
            or experiments[arm].get("corpusSha256") != corpus_digest
        ):
            raise EvaluationError(f"{arm} used a different evaluation manifest or corpus")
    if suite.get("frozenAt") is None or experiments["currentRag"].get("manifestFrozenAt") != suite["frozenAt"]:
        raise EvaluationError("currentRag used a different frozen manifest")
    cases = index_cases(suite, "frozen manifest")
    predictions = {arm: index_cases(document, arm) for arm, document in experiments.items()}
    if any(cases.keys() != rows.keys() for rows in predictions.values()):
        raise EvaluationError("The three retrieval runs need exactly the same frozen case IDs")

    reports = []
    for case_id, case in cases.items():
        validate_labels(case, sources)
        row = {"id": case_id}
        for arm, arm_cases in predictions.items():
            row[arm] = score_case(case, scored_inputs(arm_cases[case_id], chunks, sources, arm))
        reports.append(row)
    gold_sources = {
        alt["ref"]
        for case in cases.values()
        for group in case["evidenceGroups"]
        for alt in group["alternatives"]
    }
    return {
        "questions": len(cases),
        "goldFiles": len(gold_sources),
        "corpusSha256": corpus_digest,
        "evaluationSha256": evaluation_digest,
        "summaries": {arm: summarize([row[arm] for row in reports]) for arm in experiments},
        "cases": reports,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reference-dir", required=True, type=Path)
    parser.add_argument("--prediction-file", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    inputs = {args.reference_dir / name for name in REFERENCE_FILES}
    inputs.add(args.prediction_file)
    if any(args.output.resolve() == path.resolve() for path in inputs):
        parser.error("The output must be separate from all evaluation inputs")
    try:
        report = evaluate(args.reference_dir, args.prediction_file)
    except EvaluationError as error:
        parser.exit(1, f"Evaluation failed: {error}\n")
    except (OSError, ValueError, TypeError, AttributeError, KeyError) as error:
        parser.exit(1, f"Evaluation failed ({type(error).__name__})\n")

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(
        mode="w", dir=args.output.parent, encoding="utf-8", delete=False
    ) as output:
        temporary = Path(output.name)
        json.dump(report, output, ensure_ascii=False, indent=2)
        output.write("\n")
    try:
        temporary.replace(args.output)
    finally:
        temporary.unlink(missing_ok=True)
    print(json.dumps({"questions": report["questions"], **report["summaries"]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
