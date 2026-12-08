"""Structured page inference with no coordinate-changing preprocessing."""
from __future__ import annotations

from collections import defaultdict
from dataclasses import dataclass
from html.parser import HTMLParser
from io import BytesIO
import math
import os
from pathlib import Path
import re
from statistics import median
import unicodedata

from PIL import Image, PngImagePlugin

from models import FILES, MODELS

ENGINE = "pp-structurev3"
VERSION = "3.7.0-hq2"
MODEL_PROFILE = "high-quality-v2"
DEVICE = os.environ.get("LEARNHUB_STRUCTURE_DEVICE", "cpu")
MAX_INPUT_BYTES = 12 * 1024 * 1024
MAX_OUTPUT_BYTES = 2 * 1024 * 1024
MAX_PIXELS = 12_000_000
MAX_SIDE = 10_000
MAX_BLOCKS = 5000
MAX_TABLES = 8
MAX_CELL_CHARS = 4096
TIMEOUT_SECONDS = 240
HEADINGS = {"doc_title": 1, "title": 1, "paragraph_title": 2, "heading": 2}
FIGURES = {"image", "chart", "figure"}
PYTHON_LABEL = re.compile(r"(?:`{3})?python", re.IGNORECASE)
PYTHON_HEADER = re.compile(
    r"(?:(?:async\s+)?def\s+\w+\s*\(|class\s+\w+\s*[:(]|"
    r"import\s+[\w.]+|from\s+[\w.]+\s+import\b)"
)
PYTHON_SUITE = re.compile(r"(?:(?:async\s+)?(?:if|elif|for|while|with|except|match|case)\s+.+|else|try|finally)\s*:$")
PYTHON_STATEMENT = re.compile(
    r"(?:[A-Za-z_]\w*(?:\.[A-Za-z_]\w*|\[[^\r\n]*?\])*"
    r"(?:\s*,\s*[A-Za-z_]\w*)*(?:\s*:\s*[\w.\[\], |]+)?\s*"
    r"(?:[+\-*/@%&|^]?=(?!=))\s*\S|"
    r"(?:return|yield|raise|assert)\s+\S|(?:pass|break|continue|return)$|"
    r"[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*\s*\()"
)
PYTHON_COMMENT = re.compile(r"#|@\w+(?:\.\w+)*\s*\(")
PYTHON_DOCSTRING = re.compile(r"(?:\"\"\"|''')")
PYTHON_DAMAGED_QUOTES = re.compile(r"""["'1Il|一二]{2,5}""")
PYTHON_WRAP_END = re.compile(r"(?:[,(+*/&|\\-]|\b(?:in|and|or))\s*$")
PYTHON_WRAP_TAIL = re.compile(r"[\w.]+[)\]}]*")
PYTHON_COMPREHENSION_RETURN = re.compile(r"return\s+[\[({].+\bfor\s+.+\bin\s+.+[\])}]$")

Image.MAX_IMAGE_PIXELS = MAX_PIXELS
PngImagePlugin.MAX_TEXT_CHUNK = 256 * 1024
PngImagePlugin.MAX_TEXT_MEMORY = 1024 * 1024


class PageError(Exception):
    def __init__(self, code: str, message: str, status: int = 400):
        super().__init__(message)
        self.code, self.status = code, status


def read_png(raw):
    if len(raw) > MAX_INPUT_BYTES:
        raise PageError("image_too_large", "PNG body exceeds 12 MiB", 413)
    if not raw.startswith(b"\x89PNG\r\n\x1a\n"):
        raise PageError("invalid_image", "Expected a valid PNG image")
    try:
        with Image.open(BytesIO(raw), formats=["PNG"]) as image:
            width, height = image.size
            if width * height > MAX_PIXELS or max(width, height) > MAX_SIDE:
                raise PageError("image_too_large", "PNG dimensions exceed the page limit", 413)
            if getattr(image, "n_frames", 1) != 1:
                raise PageError("invalid_image", "Multi-frame PNG images are not accepted")
            image.verify()
        with Image.open(BytesIO(raw), formats=["PNG"]) as image:
            if "A" in image.getbands() or "transparency" in image.info:
                rgba = image.convert("RGBA")
                paper = Image.new("RGB", rgba.size, "white")
                paper.paste(rgba, mask=rgba.getchannel("A"))
                return paper
            return image.convert("RGB")
    except Image.DecompressionBombError:
        raise PageError("image_too_large", "PNG dimensions exceed the page limit", 413) from None
    except (OSError, ValueError, SyntaxError):
        raise PageError("invalid_image", "PNG is corrupt or truncated") from None


def clean_text(value):
    if not isinstance(value, str):
        return ""
    return "".join(char for char in value if char in "\n\t" or ord(char) >= 32 and ord(char) != 127).strip()


def normalized_text(value):
    return "".join(unicodedata.normalize("NFKC", value).split())


def rectangle(value, width, height):
    """Accept a four-number rectangle or a flattened/nested quadrilateral."""
    if not isinstance(value, (list, tuple)):
        return None
    if value and isinstance(value[0], (list, tuple)):
        if not all(isinstance(point, (list, tuple)) and len(point) == 2 for point in value):
            return None
        value = [number for point in value for number in point]
    if len(value) not in {4, 8} or not all(
        isinstance(number, (int, float)) and math.isfinite(number) for number in value
    ):
        return None
    x, y = value[0::2], value[1::2]
    box = (max(0, min(x)), max(0, min(y)), min(width, max(x)), min(height, max(y)))
    return box if area(box) else None


def area(box):
    return max(0, box[2] - box[0]) * max(0, box[3] - box[1])


def coverage(box, other):
    overlap = (max(box[0], other[0]), max(box[1], other[1]), min(box[2], other[2]), min(box[3], other[3]))
    return area(overlap) / area(box)


def union(boxes):
    return (
        min(box[0] for box in boxes), min(box[1] for box in boxes),
        max(box[2] for box in boxes), max(box[3] for box in boxes),
    )


def score(value):
    return value if isinstance(value, (int, float)) and 0 <= value <= 1 else None


@dataclass(frozen=True)
class Line:
    text: str
    rect: tuple
    confidence: float


@dataclass(frozen=True)
class Region:
    label: str
    rect: tuple
    text: str = ""


def page_lines(payload, width, height, warnings):
    ocr = payload.get("overall_ocr_res", {})
    texts = ocr.get("rec_texts", [])
    boxes = ocr.get("rec_boxes") or ocr.get("rec_polys", [])
    scores = ocr.get("rec_scores", [])
    if max(len(texts), len(boxes), len(scores)) > MAX_BLOCKS:
        raise PageError("output_too_large", "Page contains too many OCR lines", 502)
    if not len(texts) == len(boxes) == len(scores):
        warnings.add("pp_ocr_line_invalid")
    lines = []
    for text, box, confidence in zip(texts, boxes, scores):
        text, rect, confidence = clean_text(text), rectangle(box, width, height), score(confidence)
        if text and rect and confidence is not None:
            lines.append(Line(text, rect, confidence))
        elif text:
            warnings.add("pp_ocr_line_invalid")
    return lines


def page_regions(payload, width, height):
    regions = []
    for block in payload.get("parsing_res_list", []):
        rect = rectangle(block.get("block_bbox"), width, height)
        if rect:
            regions.append(Region(block["block_label"], rect, clean_text(block.get("block_content"))))
    if len(regions) > MAX_BLOCKS:
        raise PageError("output_too_large", "Page contains too many layout regions", 502)
    return regions


def line_order(line):
    return (line.rect[1], line.rect[0])


def orphan_position(box, regions):
    """Insert a missed line by its closest same-column region, respecting PP's column order."""
    if not regions:
        return 0, 0

    def distance(index):
        rect = regions[index].rect
        horizontal = min(box[2], rect[2]) - max(box[0], rect[0])
        gap = max(0, box[1] - rect[3], rect[1] - box[3])
        return horizontal < .25 * (box[2] - box[0]), gap, abs(box[0] - rect[0])

    anchor = min(range(len(regions)), key=distance)
    return anchor, -1 if box[1] < regions[anchor].rect[1] else 1


class GridParser(HTMLParser):
    """Read only SLANet cell topology. Never forward its markup."""
    def __init__(self):
        super().__init__()
        self.rows = []
        self.row = None
        self.ambiguous = False

    def handle_starttag(self, tag, attrs):
        if tag == "tr":
            self.ambiguous |= self.row is not None
            self.row = 0
        elif tag in {"td", "th"}:
            self.ambiguous |= self.row is None or any(
                key in {"rowspan", "colspan"} and value != "1" for key, value in attrs
            )
            if self.row is not None:
                self.row += 1

    def handle_endtag(self, tag):
        if tag == "tr" and self.row is not None:
            self.rows.append(self.row)
            self.row = None

    def grid(self):
        if self.ambiguous or self.row is not None or not self.rows or len(self.rows) > 64:
            return None
        columns = self.rows[0]
        return (len(self.rows), columns) if 0 < columns <= 48 and all(n == columns for n in self.rows) else None


def table_cells(result, crop, lines):
    parser = GridParser()
    parser.feed("".join(result.get("structure", [])))
    parser.close()
    grid = parser.grid()
    if not grid or not lines:
        return None
    rows, columns = grid
    local = [rectangle(box, crop[2] - crop[0], crop[3] - crop[1]) for box in result.get("bbox", [])]
    if len(local) != rows * columns or not all(local):
        return None
    cells = [(x1 + crop[0], y1 + crop[1], x2 + crop[0], y2 + crop[1]) for x1, y1, x2, y2 in local]
    text = [[] for _ in cells]
    for line in lines:
        options = sorted(((coverage(line.rect, cell), index) for index, cell in enumerate(cells)), reverse=True)
        best, index = options[0]
        if best < .45 or len(options) > 1 and best - options[1][0] < .10:
            return None
        text[index].append(line)
    values = [" ".join(line.text for line in sorted(cell, key=line_order)) for cell in text]
    if any(len(value) > MAX_CELL_CHARS for value in values):
        return None
    confidence = min(line.confidence for line in lines)
    structure_score = score(result.get("structure_score"))
    if structure_score is not None:
        confidence = min(confidence, structure_score)
    if confidence < .65:
        return None
    return [values[i:i+columns] for i in range(0, len(values), columns)], confidence


def text_block(lines, heading=None):
    text = "\n".join(line.text for line in lines)
    weights = [len(line.text) for line in lines]
    block = {
        "type": "heading" if heading else "para",
        "text": text,
        "rect": union([line.rect for line in lines]),
        "confidence": sum(line.confidence * weight for line, weight in zip(lines, weights)) / sum(weights),
        "words": len(text.split()),
    }
    if heading:
        block["level"] = heading
    return block


def python_line_kind(text):
    if PYTHON_HEADER.match(text):
        return "header"
    if PYTHON_SUITE.fullmatch(text):
        return "suite"
    if PYTHON_STATEMENT.match(text):
        return "statement"
    if PYTHON_COMMENT.match(text) or PYTHON_DOCSTRING.match(text):
        return "detail"
    return None


def adjacent_code_lines(first, second):
    height = max(first.rect[3] - first.rect[1], second.rect[3] - second.rect[1])
    vertical = second.rect[1] - first.rect[1]
    # Large horizontal jumps can be neighboring columns; same-baseline hits are not lines of code.
    return .45 * height <= vertical <= 3.4 * height and abs(second.rect[0] - first.rect[0]) <= 18 * height


def wraps_python_line(first, second):
    return PYTHON_WRAP_END.search(first.text) and PYTHON_WRAP_TAIL.fullmatch(second.text)


def python_docstring_end(lines, kinds, start):
    prefix = PYTHON_DOCSTRING.match(lines[start].text)
    if prefix is None or prefix.group() in lines[start].text[3:]:
        return start + 1
    for index in range(start + 1, min(len(lines), start + 9)):
        if not adjacent_code_lines(lines[index - 1], lines[index]) or kinds[index] in {"header", "suite", "statement"}:
            break
        if prefix.group() in lines[index].text:
            return index + 1
        if (PYTHON_DAMAGED_QUOTES.fullmatch(lines[index].text) and index + 1 < len(lines)
                and kinds[index + 1] in {"suite", "statement"}):
            # Preserve visible OCR evidence without guessing which quotation marks were printed.
            return index + 1
    return start + 1


def python_glyph_width(lines):
    # OCR boxes track visible glyphs, so their widths can recover a monospace cell even after trim.
    heights = [line.rect[3] - line.rect[1] for line in lines]
    typical_height = median(heights)
    samples = [(line.rect[2] - line.rect[0]) / len(line.text) for line in lines
               if len(line.text) >= 8 and line.text.isascii()]
    plausible = [sample for sample in samples if .35 * typical_height <= sample <= 1.05 * typical_height]
    return median(plausible) if plausible else .6 * typical_height


def python_code_block(lines, baseline=None):
    glyph_width = python_glyph_width(lines)
    wraps = {index for index in range(1, len(lines))
             if wraps_python_line(lines[index - 1], lines[index])
             and lines[index - 1].rect[0] - lines[index].rect[0] >= 2 * glyph_width}
    first_column = min(line.rect[0] for index, line in enumerate(lines) if index not in wraps)
    if baseline is not None and 0 <= first_column - baseline <= 24 * glyph_width:
        first_column = baseline
    pitch = median([lines[index].rect[1] - lines[index - 1].rect[1] for index in range(1, len(lines))])
    output = []
    for index, line in enumerate(lines):
        if index in wraps:
            output[-1] += " " + line.text
            continue
        if index and line.rect[1] - lines[index - 1].rect[1] >= 1.6 * pitch:
            output.append("")
        measured = (line.rect[0] - first_column) / glyph_width
        python_indent = round(measured / 4) * 4
        spaces = python_indent if abs(measured - python_indent) <= 1 else round(measured)
        output.append(" " * max(0, spaces) + line.text)
    block = text_block(lines)
    block.update(type="code", language="python", text="\n".join(output))
    return block


def looks_like_python(lines, kinds, labeled, page_height):
    count = sum(kind in {"header", "suite", "statement"} for kind in kinds)
    if count < 2 or min(line.confidence for line in lines) < .72:
        return False
    if labeled or "header" in kinds:
        return True
    # A function body can resume at the next page without repeating its definition.
    if lines[0].rect[1] > .25 * page_height:
        return False
    if PYTHON_COMPREHENSION_RETURN.fullmatch(lines[-1].text):
        return True
    return (count >= 3 and "suite" in kinds and any(line.text.startswith(("return ", "yield ")) for line in lines)
            and max(line.rect[0] for line in lines) - min(line.rect[0] for line in lines)
            >= median(line.rect[3] - line.rect[1] for line in lines))


def text_and_code_blocks(lines, heading, page_height):
    if heading:
        return [text_block(lines, heading)]
    kinds = [python_line_kind(line.text) for line in lines]
    # Another top-level example in the same layout region gives a column reference.
    baseline = min((line.rect[0] for line, kind in zip(lines, kinds) if kind == "header"), default=None)
    blocks, plain_start, index = [], 0, 0
    while index < len(lines):
        labeled = bool(PYTHON_LABEL.fullmatch(lines[index].text))
        start = index + labeled
        if start >= len(lines) or kinds[start] is None:
            index += 1
            continue
        end = python_docstring_end(lines, kinds, start)
        while end < len(lines) and adjacent_code_lines(lines[end - 1], lines[end]):
            if kinds[end] is not None:
                end = python_docstring_end(lines, kinds, end)
            elif wraps_python_line(lines[end - 1], lines[end]):
                end += 1
            else:
                break
        candidate = lines[start:end]
        if looks_like_python(candidate, kinds[start:end], labeled, page_height):
            if index > plain_start:
                blocks.append(text_block(lines[plain_start:index]))
            blocks.append(python_code_block(candidate, None if labeled or "header" in kinds[start:end] else baseline))
            plain_start = end
        index = end
    if plain_start < len(lines):
        blocks.append(text_block(lines[plain_start:]))
    return blocks


def assemble_page(payload, width, height, recognize_table):
    warnings = set()
    regions = page_regions(payload, width, height)
    lines = page_lines(payload, width, height, warnings)
    assigned, orphans = defaultdict(list), defaultdict(list)
    formula_indices = {index for index, region in enumerate(regions) if region.label == "formula"}
    table_indices = {index for index, region in enumerate(regions) if region.label == "table"}
    semantic = formula_indices | table_indices
    parsed_text = normalized_text("".join(region.text for region in regions if region.label not in {"formula", "table"}))
    recognized_text = normalized_text("".join(line.text for line in lines))
    for line in lines:
        # Keep OCR lines assigned to a formula available as evidence without duplicating them in the body.
        matches = [(coverage(line.rect, region.rect), -area(region.rect), index)
                   for index, region in enumerate(regions)]
        formula = max((matches[index] for index in formula_indices), default=(0, 0, -1))
        table = max((matches[index] for index in table_indices), default=(0, 0, -1))
        ordinary = max((item for item in matches if item[2] not in semantic), default=(0, 0, -1))
        if formula[0] >= .50:
            assigned[formula[2]].append(line)
        elif table[0] >= .60:
            assigned[table[2]].append(line)
        elif ordinary[0] >= .55:
            assigned[ordinary[2]].append(line)
            if normalized_text(line.text) not in parsed_text:
                warnings.add("pp_ocr_lines_recovered")
        else:
            orphans[orphan_position(line.rect, regions)].append(line)
            warnings.add("pp_ocr_lines_recovered")

    formulae = [(rectangle(result.get("dt_polys"), width, height), clean_text(result.get("rec_formula")))
                for result in payload.get("formula_res_list", [])]
    blocks = []
    table_attempts = 0
    for index, region in enumerate(regions):
        blocks.extend(text_block([line]) for line in sorted(orphans.pop((index, -1), []), key=line_order))
        part = sorted(assigned[index], key=line_order)
        if region.label == "formula":
            candidates = [(coverage(box, region.rect), value) for box, value in formulae if box and value]
            overlap, latex = max(candidates, default=(0, ""))
            block = {"type": "formula", "text": "", "rect": region.rect, "words": 0}
            if overlap >= .60 and len(latex) <= MAX_CELL_CHARS:
                block["latex"] = latex
            if part and all(line.confidence >= .80 and coverage(line.rect, region.rect) >= .80 for line in part):
                evidence = "\n".join(line.text for line in part)
                if len(evidence) <= MAX_CELL_CHARS:
                    block["text"] = evidence
                    block["confidence"] = min(line.confidence for line in part)
            blocks.append(block)
            warnings.add("pp_formula_needs_review")
        elif region.label == "table":
            table_attempts += 1
            table = recognize_table(region.rect, part) if part and table_attempts <= MAX_TABLES else None
            if table:
                rows, confidence = table
                blocks.append({"type": "table", "text": "", "rows": rows, "rect": region.rect, "confidence": confidence,
                               "words": sum(len(value.split()) for row in rows for value in row)})
            else:
                warnings.add("pp_table_uncertain")
                blocks.extend(text_block([line]) for line in part)
        elif region.label in FIGURES:
            # Preserve the source crop even when a diagram contains no readable text.
            # Assigned labels remain separate, located OCR evidence; never copy model markup.
            blocks.append({"type": "figure", "text": "", "rect": region.rect, "words": 0})
            blocks.extend(text_block([line]) for line in part)
        elif part:
            blocks.extend(text_and_code_blocks(part, HEADINGS.get(region.label), height))
        elif region.text and normalized_text(region.text) not in recognized_text:
            warnings.add("pp_layout_text_unconfirmed")
        blocks.extend(text_block([line]) for line in sorted(orphans.pop((index, 1), []), key=line_order))
    for part in orphans.values():
        blocks.extend(text_block([line]) for line in sorted(part, key=line_order))
    if len(blocks) > MAX_BLOCKS:
        raise PageError("output_too_large", "Page contains too many output blocks", 502)
    for index, block in enumerate(blocks, 1):
        block["id"] = f"b{index}"
    return {"engine": ENGINE, "version": VERSION, "profile": MODEL_PROFILE,
            "width": width, "height": height, "blocks": blocks,
            "warnings": sorted(warnings)}


class ModelEngine:
    def __init__(self, model_root=Path("/opt/models")):
        if DEVICE not in {"cpu", "gpu:0"}:
            raise RuntimeError("LEARNHUB_STRUCTURE_DEVICE must be cpu or gpu:0")
        for name in MODELS:
            if not all((model_root / name / file).is_file() for file in FILES):
                raise RuntimeError("Required local model files are absent")
        import numpy as np
        from paddleocr import PPStructureV3, TableStructureRecognition

        self.np = np
        inference = {"device": DEVICE, "cpu_threads": 4, "enable_mkldnn": False}
        self.page = PPStructureV3(
            **inference,
            layout_detection_model_name="PP-DocLayout_plus-L",
            layout_detection_model_dir=str(model_root / "PP-DocLayout_plus-L"),
            text_detection_model_name="PP-OCRv5_server_det",
            text_detection_model_dir=str(model_root / "PP-OCRv5_server_det"),
            # Bound detector activations without resizing the source raster or recognition crops.
            # Paddle rescales detected boxes back to source pixels before text recognition.
            text_det_limit_side_len=1920,
            text_det_limit_type="max",
            text_recognition_model_name="PP-OCRv5_server_rec",
            text_recognition_model_dir=str(model_root / "PP-OCRv5_server_rec"),
            text_recognition_batch_size=4,
            formula_recognition_model_name="PP-FormulaNet_plus-L",
            formula_recognition_model_dir=str(model_root / "PP-FormulaNet_plus-L"),
            formula_recognition_batch_size=1,
            use_region_detection=False,
            use_doc_orientation_classify=False,
            use_doc_unwarping=False,
            use_textline_orientation=False,
            use_seal_recognition=False,
            use_chart_recognition=False,
            use_table_recognition=False,
            use_formula_recognition=True,
        )
        self.table = TableStructureRecognition(**inference, model_name="SLANet_plus",
                                               model_dir=str(model_root / "SLANet_plus"))

    @staticmethod
    def predict(model, image):
        results = list(model.predict(input=image))
        if len(results) != 1:
            raise PageError("invalid_output", "Model did not return a single image result", 502)
        return results[0].json["res"]

    def recognize(self, raw):
        image = read_png(raw)
        width, height = image.size
        # PaddleX expects BGR ndarray. Raster dimensions and coordinates are unchanged.
        pixels = self.np.asarray(image)[:, :, ::-1].copy()
        page = self.predict(self.page, pixels)
        if (page.get("width"), page.get("height")) != (width, height):
            raise PageError("invalid_output", "Model page coordinates do not match the source image", 502)

        def recognize_table(box, lines):
            crop = (max(0, math.floor(box[0]) - 12), max(0, math.floor(box[1]) - 12),
                    min(width, math.ceil(box[2]) + 12), min(height, math.ceil(box[3]) + 12))
            try:
                result = self.predict(self.table, pixels[crop[1]:crop[3], crop[0]:crop[2]].copy())
                return table_cells(result, crop, lines)
            except Exception:
                # A model failure in one table should retain its located OCR text.
                return None

        return assemble_page(page, width, height, recognize_table)
