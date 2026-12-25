package triage;

import javax.swing.*;
import java.awt.*;
import java.util.Locale;

/** Colours and fonts for the FirstPick tab. It follows Burp: its light or dark theme, its display font for the
 *  interface and its editor font for paths and requests. Every colour comes as a light and a dark pair, and every
 *  label that carries meaning (priority, status, risk) also says it in words, never by colour alone. */
final class Look {
    final boolean dark;
    final Font ui, mono;

    Look(boolean dark, Font ui, Font mono) {
        this.dark = dark;
        this.ui = ui != null ? ui : UIManager.getFont("Label.font") != null ? UIManager.getFont("Label.font") : new Font(Font.SANS_SERIF, Font.PLAIN, 13);
        this.mono = mono != null ? mono : new Font(Font.MONOSPACED, Font.PLAIN, this.ui.getSize());
    }

    static Look fallback() { return new Look(false, null, null); }

    private Color c(int light, int darkRgb) { return new Color(dark ? darkRgb : light); }

    // ---- type scale: everything is relative to Burp's display font, never under 12 px ----
    int base() { return Math.max(12, ui.getSize()); }
    Font text() { return ui.deriveFont((float) base()); }
    Font small() { return ui.deriveFont((float) Math.max(12, base() - 1)); }
    Font bold() { return ui.deriveFont(Font.BOLD, (float) base()); }
    Font caption() { return ui.deriveFont(Font.BOLD, (float) Math.max(12, base() - 1)); }
    Font title() { return ui.deriveFont(Font.BOLD, base() * 1.4f); }
    Font code() { return mono.deriveFont((float) base()); }

    // ---- surfaces and text ----
    Color accent() { return new Color(0xE8601C); }
    Color onAccent() { return Color.WHITE; }
    Color text1() { return c(0x1F2328, 0xDFE1E5); }
    Color muted() { return c(0x57606A, 0xA0A6AD); }               // 4.5:1 or better on both backgrounds
    Color line() { return c(0xD8DCE1, 0x3C3F44); }
    Color surface() { return c(0xFFFFFF, 0x2B2D30); }
    Color subtle() { return c(0xFAFBFC, 0x26282B); }
    Color selection() { return c(0xFFF3EC, 0x3A2A20); }
    Color warnBg() { return c(0xFFF8E6, 0x3A3220); }
    Color warnFg() { return c(0x7A5A00, 0xF0D27A); }
    Color errorFg() { return c(0xB42318, 0xFF9B95); }
    Color focus() { return new Color(0x1F6FEB); }

    /** Background and text colour for a label; the label text itself always says what it means. */
    record Tone(Color bg, Color fg) {}

    Tone priority(String bucket) {
        return switch (bucket.toLowerCase(Locale.ROOT)) {
            case "test now" -> new Tone(c(0xFDE3D6, 0x5A2A14), c(0xB93D06, 0xFFB38A));
            case "check by hand" -> new Tone(c(0xF1E3F7, 0x43234F), c(0x7D2BA0, 0xE3A8F5));
            case "later" -> new Tone(c(0xFBF1D0, 0x4A3D10), c(0x8A6A00, 0xF0D27A));
            default -> new Tone(c(0xEEF0F3, 0x3C3F44), c(0x57606A, 0xC9CCD1));
        };
    }

    static String shortPriority(String bucket) {
        return switch (bucket.toLowerCase(Locale.ROOT)) {
            case "test now" -> "NOW";
            case "check by hand" -> "HAND";
            case "later" -> "LATER";
            default -> "SKIP";
        };
    }

    Tone status(String status) {
        return switch (status) {
            case "Pass" -> new Tone(c(0xDCF3E2, 0x1B3A25), c(0x1E7B34, 0x7EE2A0));
            case "Fail" -> new Tone(c(0xFDE2E1, 0x4A1F1F), c(0xB42318, 0xFF9B95));
            case "Not applicable" -> new Tone(c(0xEEF0F3, 0x34363A), c(0x57606A, 0xC9CCD1));
            default -> new Tone(c(0xEEF0F3, 0x3C3F44), c(0x424A53, 0xDFE1E5));
        };
    }

    static String shortStatus(String status) {
        return switch (status) {
            case "Pass" -> "PASS";
            case "Fail" -> "FAIL";
            case "Not applicable" -> "N/A";
            default -> "TO DO";
        };
    }

    Color risk(String risk) {
        return switch (risk.toLowerCase(Locale.ROOT)) {
            case "high" -> c(0xC2410C, 0xFF9A66);
            case "low" -> muted();
            default -> c(0x8A6A00, 0xF0D27A);
        };
    }

    Color method(String m) {
        return switch (m.toUpperCase(Locale.ROOT)) {
            case "GET" -> c(0x0550AE, 0x79B8FF);
            case "POST" -> c(0x0A7D3E, 0x7EE2A0);
            case "PUT", "PATCH" -> c(0x8A6A00, 0xF0D27A);
            case "DELETE" -> c(0xB42318, 0xFF9B95);
            default -> muted();
        };
    }

    Color badge() { return new Color(0xD9480F); }
    Tone progress() { return new Tone(c(0xE8F6EC, 0x1B3A25), c(0x1E7B34, 0x7EE2A0)); }
    Color pass() { return new Color(0x2DA44E); }
    Color fail() { return new Color(0xD1242F); }
    Color na() { return c(0xADB5BD, 0x6E7681); }
    Color track() { return c(0xECEFF2, 0x3C3F44); }
}
