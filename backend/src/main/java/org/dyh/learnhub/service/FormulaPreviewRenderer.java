package org.dyh.learnhub.service;

import org.scilab.forge.jlatexmath.TeXConstants;
import org.scilab.forge.jlatexmath.TeXFormula;
import org.scilab.forge.jlatexmath.TeXIcon;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A local, headless rendering for comparison. Never execute arbitrary TeX or expand macros. */
final class FormulaPreviewRenderer {
    private static final Pattern TOKEN = Pattern.compile("\\\\([a-zA-Z]+|.)|[{}&%#\\\\]");
    private static final Pattern ENVIRONMENT = Pattern.compile("\\s*\\{([A-Za-z]+\\*?)}");
    // Do not pass repetition counts, commands or arbitrary cell templates to MatrixAtom.
    private static final Pattern ARRAY_COLUMNS = Pattern.compile(
            "\\s*\\{(?:[lcr| \\t]|@\\{\\s*(?:\\\\(?:q?quad|[,;:! ]))?\\s*}){1,64}}");
    private static final Pattern ROW_SPACING = Pattern.compile(
            "\\\\\\\\\\s*\\[\\s*[+-]?(?:\\d{1,3}(?:\\.\\d{1,3})?|\\.\\d{1,3})\\s*(?:pt|em|ex|mm|cm|mu|px)\\s*]");
    private static final Pattern TAG = Pattern.compile("\\\\tag(\\*)?\\s*\\{([0-9A-Za-z() .−–—-]{1,40})}\\s*$");
    private static final Set<String> COMMANDS = Set.of(("""
            begin end hline overline underline bar hat widehat vec tilde widetilde dot ddot check breve acute grave
            overbrace underbrace overrightarrow overleftarrow overset underset stackrel substack
            sqrt frac dfrac tfrac binom dbinom tbinom left right big Big bigg Bigg bigl bigr Bigl Bigr biggl biggr Biggl Biggr
            text textnormal textrm textbf textit mathrm mathit mathbf mathcal mathbb mathsf mathtt mathfrak
            operatorname boldsymbol displaystyle textstyle scriptstyle scriptscriptstyle quad qquad hfill
            sum prod coprod int iint iiint oint lim limits nolimits max min sup inf log ln exp sin cos tan cot sec csc
            arcsin arccos arctan sinh cosh tanh det gcd mod bmod pmod arg dim ker Pr
            alpha beta gamma delta epsilon varepsilon zeta eta theta vartheta iota kappa lambda mu nu xi pi varpi
            rho varrho sigma varsigma tau upsilon phi varphi chi psi omega Gamma Delta Theta Lambda Xi Pi Sigma Upsilon Phi Psi Omega
            infty partial nabla ell imath jmath hbar Re Im pm mp div times cdot ast star circ bullet oplus otimes
            le leq ge geq neq ne approx equiv sim simeq cong propto ll gg in notin ni subset subseteq supset supseteq
            cap cup bigcap bigcup emptyset varnothing forall exists neg land lor wedge vee to mapsto gets
            longrightarrow longleftarrow Longrightarrow Longleftarrow rightarrow leftarrow leftrightarrow
            Rightarrow Leftarrow Leftrightarrow downarrow uparrow updownarrow implies iff
            langle rangle lceil rceil lfloor rfloor vert Vert lvert rvert lVert rVert mid parallel perp top bot
            dots ldots cdots vdots ddots prime space
            """).strip().split("\\s+"));
    private static final int PAD = 14;

    private FormulaPreviewRenderer() { }

    private static IllegalArgumentException unsupported() {
        return new IllegalArgumentException("公式无法安全生成核对图，请对照原图人工核对");
    }

    private static String layout(String latex) {
        FormulaRecognitionService.validateLatex(latex);
        var tag = TAG.matcher(latex);
        if (tag.find()) {
            String label = tag.group(1) == null ? "(" + tag.group(2) + ")" : tag.group(2);
            latex = latex.substring(0, tag.start()) + "\\qquad \\text{" + label + "}";
        }
        // JLaTeXMath otherwise prints e.g. [-2pt] as part of the next row, shifting the rule and the bits.
        latex = ROW_SPACING.matcher(latex).replaceAll(Matcher.quoteReplacement("\\\\"));
        int depth = 0, commands = 0, environments = 0, rows = 0, separators = 0;
        var tokens = TOKEN.matcher(latex);
        while (tokens.find()) {
            String name = tokens.group(1);
            if (name != null) {
                if (++commands > 500 || !(COMMANDS.contains(name) || "\\{}|,;:! %_&#".contains(name))) throw unsupported();
                if ("begin".equals(name) || "end".equals(name)) {
                    var env = ENVIRONMENT.matcher(latex).region(tokens.end(), latex.length());
                    if (!env.lookingAt()) throw unsupported();
                    if ("begin".equals(name)) {
                        if (++environments > 8) throw unsupported();
                        if ("array".equals(env.group(1))
                                && !ARRAY_COLUMNS.matcher(latex).region(env.end(), latex.length()).lookingAt())
                            throw unsupported();
                    } else if (--environments < 0) throw unsupported();
                }
                if ("\\".equals(name) || "hline".equals(name)) {
                    if (++rows > 96) throw unsupported();
                    separators = 0;
                }
            } else if (tokens.group().equals("{")) {
                if (++depth > 32) throw unsupported();
            } else if (tokens.group().equals("}")) {
                if (--depth < 0) throw unsupported();
            } else if (tokens.group().equals("&")) {
                if (++separators > 64) throw unsupported();
            } else throw unsupported(); // raw comments, macro parameters and dangling escapes
        }
        if (depth != 0 || environments != 0) throw unsupported();
        // Avoid comparing an image full of replacement glyphs on a host without CJK fonts.
        Font font = new Font(Font.SERIF, Font.PLAIN, 30);
        if (latex.codePoints().anyMatch(c -> Character.isIdeographic(c) && !font.canDisplay(c))) throw unsupported();
        return latex;
    }

    private static boolean hasInk(BufferedImage image, int top, int height) {
        for (int y = top; y < top + height; y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if ((image.getRGB(x, y) & 0xff) < 220) return true;
            }
        }
        return false;
    }

    // JLaTeXMath uses shared font and parser registries. Serialize construction and painting.
    static synchronized byte[] render(List<String> formulas) {
        if (formulas == null || formulas.isEmpty() || formulas.size() > 12) throw unsupported();
        try {
            if (formulas.stream().mapToLong(String::length).sum() > 4096) throw unsupported();
            var icons = new ArrayList<TeXIcon>();
            int width = 0, height = PAD;
            for (String formula : formulas) {
                var icon = new TeXFormula(layout(formula)).createTeXIcon(TeXConstants.STYLE_DISPLAY, 30);
                int w = icon.getIconWidth(), h = icon.getIconHeight();
                if (w <= 0 || h <= 0 || w > 3800 || h > 3800) throw unsupported();
                width = Math.max(width, w + 2 * PAD);
                height += h + PAD;
                icons.add(icon);
            }
            if (height > 4000 || width * height > 4_000_000) throw unsupported();
            var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics();
            try {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, width, height);
                graphics.setColor(Color.BLACK);
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int y = PAD;
                for (var icon : icons) {
                    icon.paintIcon(null, graphics, (width - icon.getIconWidth()) / 2, y);
                    if (!hasInk(image, y, icon.getIconHeight())) throw unsupported();
                    y += icon.getIconHeight() + PAD;
                }
            } finally {
                graphics.dispose();
            }
            var bytes = new ByteArrayOutputStream();
            if (!ImageIO.write(image, "png", bytes) || bytes.size() > 2_000_000) throw unsupported();
            return bytes.toByteArray();
        } catch (RuntimeException | IOException | StackOverflowError unsupported) {
            throw unsupported();
        }
    }
}
