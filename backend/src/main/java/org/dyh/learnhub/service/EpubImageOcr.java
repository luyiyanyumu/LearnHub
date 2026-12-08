package org.dyh.learnhub.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Transcribe the pixels as observed. Language and syntax identify candidates, never certify OCR spelling. */
final class EpubImageOcr {
    static final String PROFILE = "epub-image-v1";
    static final int MAX_TEXT = 60_000;
    private static final Pattern C_FAMILY = Pattern.compile(
            "^\\s*(?:#\\s*(?:include\\s*[<\"]|define\\s+\\w)|(?:typedef|static|const|int|char|void|unsigned|long|float|short|double|struct|enum|volatile)\\s+[^;{}]{1,150}[;({\\[])");
    private static final Pattern STATEMENT = Pattern.compile(
            "(?:[\\w\\])][ \\t]*(?:\\+\\+|--|>>=|<<=|[+*|&^%-]=)|\\b(?:if|for|while|switch|return|printf|scanf|sizeof)\\s*[(;]|^[\\w.>\\[\\]* +\\-]+=[^=].*[;}]|^\\s*[\\w.]+\\s*\\([^)]*\\)\\s*;)");
    private static final Pattern ASM = Pattern.compile("(?i)^\\s*(?:[0-9a-f]+:\\s*)?(?:movs?|push|pop|ldr|str|lea|jmp|cmp|add|subs?|xor|and|orr|blx?|ret)\\b\\s+[\\w$%#\\[{},() +-]+$");
    private static final Pattern SCRIPT = Pattern.compile("^\\s*(?:def\\s+\\w+\\([^)]*\\)\\s*:|class\\s+\\w+.*:|from\\s+[\\w.]+\\s+import\\s+\\w+|(?:async\\s+)?function\\s+\\w*\\([^)]*\\)\\s*\\{|(?:const|let)\\s+\\w+\\s*=|#!\\s*/\\S+)");
    private static final Pattern CLOSER = Pattern.compile("^[\\s{}();]+$");
    private static final Pattern NUMBERED = Pattern.compile("^\\s*\\d{1,4}(?:[.:]\\s*|\\s+)");

    record Piece(String text, Double confidence, String type, String language) { }
    record Transcript(String text, Double confidence, String language, int accepted, int rejected, String reason) {
        Transcript(String text, Double confidence, String language, int accepted, int rejected) {
            this(text,confidence,language,accepted,rejected,rejected == 0 ? "" : EpubOcrConfidence.PARTIAL);
        }

        static Transcript code(String text, Double confidence, String language, boolean agreed, boolean conflict, boolean weakPieces) {
            String reason=EpubOcrConfidence.codeReason(text,confidence,agreed,conflict,weakPieces);
            return new Transcript(text,confidence,language,reason.isEmpty()?1:0,reason.isEmpty()?0:1,reason);
        }
    }

    private final DocumentOcrClient text;
    private final DocumentStructureClient structure;
    private final OcrModelRouting.Endpoint textTarget;
    private final OcrModelRouting.Endpoint structureTarget;

    private EpubImageOcr(DocumentOcrClient text, DocumentStructureClient structure,
                         OcrModelRouting.Endpoint textTarget, OcrModelRouting.Endpoint structureTarget) {
        this.text = text;
        this.structure = structure;
        this.textTarget = textTarget;
        this.structureTarget = structureTarget;
    }

    static EpubImageOcr configured(DocumentOcrClient text, DocumentStructureClient structure) {
        OcrModelRouting.Endpoint basic = null, layout = null;
        try { if (text != null) basic = text.localTarget(); } catch (IllegalStateException unavailable) { /* No usable basic route. */ }
        try { if (structure != null) layout = structure.localTarget(); } catch (IllegalStateException unavailable) { /* No usable layout route. */ }
        return basic == null && layout == null ? null : new EpubImageOcr(text, structure, basic, layout);
    }

    String cacheIdentity() {
        return PROFILE + "\n" + identity(textTarget) + "\n" + identity(structureTarget);
    }

    private static String identity(OcrModelRouting.Endpoint target) {
        return target == null ? "" : target.base() + "\n" + target.model();
    }

    Transcript recognize(byte[] png, Duration budget) {
        long deadline = System.nanoTime() + budget.toNanos();
        if (textTarget == null) {
            var first = structured(png, budget);
            if (first.text().isBlank()) return structured(EpubCodeImage.prepare(png), left(deadline));
            if (first.language() == null) return first;
            return EpubCodeImage.combine(null,first, structured(EpubCodeImage.prepare(png), left(deadline)));
        }
        Transcript first;
        try { first = basic(png, budget, false); }
        catch (RuntimeException failed) {
            if (structureTarget == null) throw failed;
            return structured(EpubCodeImage.prepare(png), left(deadline));
        }
        if (first.language() == null && first.text().isBlank()) {
            // Sparse single-line snippets can be invisible to the normal page segmentation.
            first = structureTarget == null ? basic(png, left(deadline), true)
                    : structured(EpubCodeImage.prepare(png), left(deadline));
            return first;
        }
        if (first.language() == null && (first.rejected() == 0 || structureTarget == null)) return first;
        if (first.language() == null) {
            var second = structured(EpubCodeImage.prepare(png), left(deadline));
            return second.text().isBlank() ? first : second;
        }
        Transcript literal = first;
        try {
            var enhanced = basic(png, left(deadline), true);
            if (enhanced.language() != null) literal = enhanced;
        } catch (RuntimeException unavailable) { /* Keep the observed first pass available for review. */ }
        if (structureTarget != null) {
            try { return EpubCodeImage.combine(literal == first ? null : first, literal, structured(EpubCodeImage.prepare(png), left(deadline))); }
            catch (RuntimeException unavailable) { /* Keep the observed Tesseract transcription. */ }
        }
        if (literal != first && literal.language() != null)
            return EpubCodeImage.assess(literal.text(),literal,first,null);
        return literal;
    }

    private static Duration left(long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0 || Thread.currentThread().isInterrupted()) throw new IllegalStateException("本轮插图识别已到时间上限");
        return Duration.ofNanos(nanos);
    }

    private Transcript basic(byte[] png, Duration budget, boolean codeMode) {
        var result = text.recognize(textTarget, png, budget, codeMode);
        return classify(result.blocks().stream().map(b -> new Piece(b.text(), b.confidence(), b.type(), "")).toList());
    }

    private Transcript structured(byte[] png, Duration budget) {
        var result = structure.recognize(structureTarget, png, budget);
        return classify(result.blocks().stream().filter(b -> !"figure".equals(b.type()))
                .map(b -> new Piece("table".equals(b.type()) ? b.rows().stream().map(row -> String.join("\t", row))
                        .collect(java.util.stream.Collectors.joining("\n")) : b.text(), b.confidence(), b.type(), b.language())).toList());
    }

    static Transcript classify(List<Piece> pieces) {
        List<String> lines = new ArrayList<>(), accepted = new ArrayList<>();
        int rejected = 0, signs = 0, nonblank = 0, assembly = 0, length = 0, scored = 0;
        double scores = 0;
        boolean c = false, script = false, probableCode = false;
        String language = "";
        for (Piece piece : pieces) {
            String raw = piece.text() == null ? "" : piece.text().replace("\r\n", "\n").replace('\r', '\n');
            if (raw.isBlank()) {
                if ("formula".equals(piece.type())) rejected++;
                continue;
            }
            length += raw.length() + 1;
            if (length > MAX_TEXT) return new Transcript("", null, null, 0, pieces.size());
            lines.add(raw);
            if (piece.confidence() != null) { scores += piece.confidence(); scored++; }
            if (piece.confidence() != null && piece.confidence() >= .75 && !"formula".equals(piece.type())
                    && "accepted".equals(DocumentIngestionService.quality(raw, piece.confidence()))) accepted.add(raw);
            else rejected++;
            if ("code".equals(piece.type())) {
                probableCode = true;
                if (piece.language() != null && piece.language().matches("[a-zA-Z0-9_+\\-]{1,24}"))
                    language = piece.language().toLowerCase(Locale.ROOT);
            }
            for (String observed : raw.lines().toList()) {
                String line = NUMBERED.matcher(observed.strip()).replaceFirst(""); // Only used for classification.
                if (line.isBlank() || CLOSER.matcher(line).matches() || line.startsWith("//") || line.startsWith("/*")) continue;
                nonblank++;
                if (line.length() > 2048) continue;
                boolean declaration = C_FAMILY.matcher(line).find(), scriptLine = SCRIPT.matcher(line).find();
                boolean assembler = ASM.matcher(line).matches();
                var existing = DocumentCodeFromFormula.detect(line, null);
                if (declaration || scriptLine || assembler || existing != null || STATEMENT.matcher(line).find()) {
                    signs++;
                    c |= declaration;
                    script |= scriptLine;
                    if (assembler) assembly++;
                    if (language.isEmpty() && existing != null && !"java".equals(existing.language())) language = existing.language();
                }
            }
        }
        Double confidence = scored == 0 ? null : scores / scored;
        String raw = String.join("\n", lines);
        if ((signs > 0 && signs * 3 >= nonblank) || probableCode) {
            if (language.isEmpty()) {
                if (assembly >= 2 && assembly == signs) language = "asm";
                else if (c && !script && (raw.contains("std::") || raw.contains("cout <<"))) language = "cpp";
                else if (c && !script && (raw.contains("#include") || raw.contains("printf(") || raw.contains("int main(")
                        || raw.contains("typedef ") || raw.contains("sizeof("))) language = "c";
                else if (script && raw.stripLeading().startsWith("def ")) language = "python";
            }
            return Transcript.code(raw,confidence,language,false,false,rejected > 0);
        }
        // A short command or code reference in otherwise readable prose does not invalidate the OCR.
        if (rejected==0 && !raw.isBlank()) {
            String reason=EpubOcrConfidence.legacyTextReason(raw,confidence,accepted.size(),0);
            if (!reason.isEmpty()) return new Transcript(raw,confidence,null,0,1,reason);
        }
        return new Transcript(accepted.isEmpty() ? raw : String.join("\n\n", accepted), confidence, null, accepted.size(), rejected);
    }
}
