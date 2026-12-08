package org.dyh.learnhub.service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Reading aids are applied to an ephemeral copy. The image stored and shown for review is always the source. */
final class EpubCodeImage {
    private EpubCodeImage() { }

    static byte[] prepare(byte[] png) {
        try {
            // Inputs are already bounded PNGs decoded and verified by DocumentMediaAssets.
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(png));
            if (source == null) return png;
            try { return padInk(png, source); }
            finally { source.flush(); }
        } catch (IOException invalid) { return png; }
    }

    private static byte[] padInk(byte[] png, BufferedImage source) throws IOException {
        int w = source.getWidth(), h = source.getHeight();
        if ((long) w * h > DocumentMediaAssets.MAX_PIXELS) return png;
        int left = w, right = -1, top = h, bottom = -1;
        byte[] grey = new byte[Math.multiplyExact(w, h)];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            source.getRGB(0,y,w,1,row,0,w);
            for (int x = 0; x < w; x++) {
                int color = row[x], alpha = color >>> 24;
                int luminance = (299 * (color >> 16 & 255) + 587 * (color >> 8 & 255) + 114 * (color & 255)) / 1000;
                int value = (alpha * luminance + (255 - alpha) * 255) / 255;
                grey[y * w + x] = (byte) Math.max(0, Math.min(255, (value - 45) * 255 / 178));
                if (value < 110) {
                    left = Math.min(left,x); right = Math.max(right,x);
                    top = Math.min(top,y); bottom = Math.max(bottom,y);
                }
            }
        }
        if (right < left) return png;
        int pad = 48, width = right-left+1, height = bottom-top+1;
        if ((long) (width + 2*pad) * (height + 2*pad) > DocumentMediaAssets.MAX_PIXELS) return png;
        var prepared = new BufferedImage(width+2*pad, height+2*pad, BufferedImage.TYPE_BYTE_GRAY);
        try {
            byte[] pixels = ((DataBufferByte) prepared.getRaster().getDataBuffer()).getData();
            Arrays.fill(pixels, (byte)255);
            for (int y = 0; y < height; y++)
                System.arraycopy(grey,(y+top)*w+left,pixels,(y+pad)*prepared.getWidth()+pad,width);
            var out = new ByteArrayOutputStream();
            return ImageIO.write(prepared,"png",out) && out.size() <= DocumentMediaAssets.MAX_BYTES ? out.toByteArray() : png;
        } finally { prepared.flush(); }
    }

    static EpubImageOcr.Transcript combine(EpubImageOcr.Transcript standard, EpubImageOcr.Transcript literal, EpubImageOcr.Transcript layout) {
        if (layout.text().isBlank()) return literal;
        if (layout.language() == null) return assess(literal.text(),literal,layout,standard);
        var basic = literal.text().lines().toList();
        var preferred = new ArrayList<>(layout.text().lines().toList());
        if (preferred.size() + 1 == basic.size() && !preferred.isEmpty() && basic.getLast().strip().matches("[};]+")
                && sameIgnoringSpace(preferred.getLast(), basic.get(basic.size()-2))) {
            preferred.add(basic.getLast());
        } else if (preferred.size() * 2 < basic.size() || layout.text().length() * 2 < literal.text().length()) {
            return assess(literal.text(),literal,layout,standard);
        }
        var codeLines = new LineMatches(basic);
        var initial = new LineMatches(standard == null ? List.of() : standard.text().lines().toList());
        boolean blockComment = false;
        for (int i=0;i<preferred.size();i++) {
            String line = preferred.get(i);
            var code = codeLines.next(line);
            var other = initial.next(line);
            boolean comment = blockComment || line.contains("/*") || line.contains("*/");
            if (!comment && code != null) line = reconcileLine(line, code, other);
            if (code != null && !code.isEmpty() && Character.isWhitespace(code.charAt(0)))
                line = code.substring(0, code.length()-code.stripLeading().length()) + line.stripLeading();
            if (line.contains("/*") || line.contains("*/")) blockComment = line.lastIndexOf("/*") > line.lastIndexOf("*/");
            preferred.set(i,line);
        }
        var reference = layout.language().isEmpty() && !literal.language().isEmpty()
                ? new EpubImageOcr.Transcript(layout.text(), layout.confidence(), literal.language(), layout.accepted(),layout.rejected(),layout.reason())
                : layout;
        return assess(String.join("\n",preferred),reference,literal,standard);
    }

    /** Match each observed line, including numbers/literals/operators, before treating a second reading as support. */
    static EpubImageOcr.Transcript assess(String text, EpubImageOcr.Transcript main,
                                           EpubImageOcr.Transcript alternate, EpubImageOcr.Transcript third) {
        List<List<String>> output=signatures(text, main.language());
        int completeReadings=0, readings=0;
        boolean differentLengths=false;
        for (var observed : new EpubImageOcr.Transcript[]{main,alternate,third}) {
            if (observed==null || observed.language()==null || observed.text().isBlank()) continue;
            readings++;
            var observedLines=signatures(observed.text(),main.language());
            if (observedLines.equals(output)) completeReadings++;
            else if (observedLines.size()!=output.size()) differentLengths=true;
        }
        var second=new LineMatches(alternate.text().lines().toList());
        var other=new LineMatches(third == null ? List.of() : third.text().lines().toList());
        var primary=new LineMatches(main.text().lines().toList());
        boolean conflict = completeReadings < 2 && (differentLengths || readings==2);
        for (String line : text.lines().filter(value->!value.isBlank()).toList()) {
            String base=primary.next(line), candidate=second.next(line), last=other.next(line);
            var tokens=EpubOcrConfidence.critical(line);
            int matches=0, differences=0;
            for (String observed : new String[]{base,candidate,last}) {
                if (observed == null) continue;
                if (tokens.equals(EpubOcrConfidence.critical(observed))) matches++;
                else differences++;
            }
            if (matches < 2 && differences > 0) conflict=true;
        }
        return EpubImageOcr.Transcript.code(text,main.confidence(),main.language(),completeReadings>=2,conflict,
                EpubOcrConfidence.LOW.equals(main.reason()));
    }

    private static List<List<String>> signatures(String text, String language) {
        List<List<String>> result=new ArrayList<>();
        for (String line : text.lines().toList()) {
            var tokens=EpubOcrConfidence.critical(line);
            if (tokens.isEmpty()) continue;
            if ("python".equals(language) || "makefile".equals(language) || "yaml".equals(language))
                tokens.addFirst(line.substring(0,line.length()-line.stripLeading().length()));
            result.add(tokens);
        }
        return result;
    }

    private static String reconcileLine(String line, String code, String other) {
        String source = compact(line), alternate = compact(code);
        boolean agreed = other != null && compact(other).equals(alternate)
                && alternate.replace('O','0').equals(source.replace('O','0'));
        StringBuilder result = new StringBuilder(line);
        char quote = 0;
        boolean escaped = false;
        int pos = -1;
        for (int i=0;i<line.length();i++) {
            char ch = line.charAt(i);
            if (Character.isWhitespace(ch)) continue;
            pos++;
            if (quote != 0) {
                if (ch == quote && !escaped) quote = 0;
                escaped = ch == '\\' && !escaped;
            } else if (ch == '"' || ch == '\'') { quote = ch; escaped = false; }
            else if (ch == '/' && i+1 < line.length() && line.charAt(i+1) == '/') break;
            else if (ch == '，' && pos >= 2 && pos + 3 <= source.length()) {
                // Same two-sided neighboring glyphs must occur around an observed ASCII comma.
                String evidence = source.substring(pos-2,pos) + ',' + source.substring(pos+1,Math.min(pos+4,source.length()));
                if (alternate.contains(evidence)) result.setCharAt(i,',');
            } else if (agreed && (ch == 'O' || ch == '0')) result.setCharAt(i, alternate.charAt(pos));
        }
        return result.toString();
    }

    /** Match recognizable neighboring lines monotonically even if one engine dropped a brace or split a paragraph. */
    private static final class LineMatches {
        final List<String> lines;
        int cursor;
        LineMatches(List<String> lines) { this.lines = lines; }
        String next(String line) {
            String source = compact(line);
            if (source.isEmpty() || source.length() > 384) return null;
            for (int i=cursor;i<Math.min(cursor+4,lines.size());i++) {
                String candidate = compact(lines.get(i));
                int max = Math.max(source.length(),candidate.length());
                if (max > 384 || Math.abs(source.length()-candidate.length()) > max*.4) continue;
                if (source.equals(candidate) || (max >= 4 && distance(source,candidate) <= max*.4)) {
                    cursor=i+1;
                    return lines.get(i);
                }
            }
            return null;
        }
    }

    private static int distance(String left, String right) {
        int[] previous = new int[right.length()+1], next = new int[right.length()+1];
        for (int j=0;j<previous.length;j++) previous[j]=j;
        for (int i=0;i<left.length();i++) {
            next[0]=i+1;
            for (int j=0;j<right.length();j++) next[j+1] = Math.min(previous[j+1]+1,Math.min(next[j]+1,
                    previous[j]+(left.charAt(i)==right.charAt(j)?0:1)));
            int[] swap=next; next=previous; previous=swap;
        }
        return previous[right.length()];
    }

    private static String compact(String line) { return line.replaceAll("\\p{javaWhitespace}+",""); }
    private static boolean sameIgnoringSpace(String left, String right) {
        return compact(left).equals(compact(right));
    }
}
