package io.ksu.iconfix;

/**
 * Pure-JVM unit tests for Config, IconAnalyzer, and IconReconstructor.
 */
public final class IconFixTest {
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        testConfigParsing();
        testLegacyFullBleedIcon();
        testLegacyWhitePlateWithGreyRing();
        testFakeAdaptiveFullBleed();
        testFakeAdaptiveTinyWhitePlate();
        testNormalWhiteAdaptiveNotTouched();
        testNormalFullBleedAdaptiveNotTouched();
        testIrregularTransparentLegacySkipped();
        testManualOverrides();
        testAdaptiveGradientWithEdgeForeground();
        testMultiColorQuadFallsBackToRadial();
        testAdaptiveBgToggleAndScaleRange();

        System.out.println("========================================");
        System.out.printf("IconFixTest finished: %d passed, %d failed%n", passed, failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
            System.out.println("[PASS] " + msg);
        } else {
            failed++;
            System.err.println("[FAIL] " + msg);
        }
    }

    private static void fillRect(PixelGrid g, int x0, int y0, int x1, int y1, int color) {
        for (int y = Math.max(0, y0); y <= Math.min(g.height - 1, y1); y++) {
            for (int x = Math.max(0, x0); x <= Math.min(g.width - 1, x1); x++) {
                g.set(x, y, color);
            }
        }
    }

    private static void fillRoundedRect(PixelGrid g, int x0, int y0, int x1, int y1, int r, int color) {
        for (int y = Math.max(0, y0); y <= Math.min(g.height - 1, y1); y++) {
            for (int x = Math.max(0, x0); x <= Math.min(g.width - 1, x1); x++) {
                int dx = 0;
                if (x < x0 + r) dx = (x0 + r) - x;
                else if (x > x1 - r) dx = x - (x1 - r);
                int dy = 0;
                if (y < y0 + r) dy = (y0 + r) - y;
                else if (y > y1 - r) dy = y - (y1 - r);
                if (dx * dx + dy * dy <= r * r) {
                    g.set(x, y, color);
                }
            }
        }
    }

    private static void fillCircle(PixelGrid g, int cx, int cy, int r, int color) {
        for (int y = Math.max(0, cy - r); y <= Math.min(g.height - 1, cy + r); y++) {
            for (int x = Math.max(0, cx - r); x <= Math.min(g.width - 1, cx + r); x++) {
                int dx = x - cx, dy = y - cy;
                if (dx * dx + dy * dy <= r * r) {
                    g.set(x, y, color);
                }
            }
        }
    }

    private static void testConfigParsing() {
        String json = "{\n"
                + "  \"enabled\": true,\n"
                + "  \"enableFullBleed\": true,\n"
                + "  \"enableWhitePlate\": false,\n"
                + "  \"defaultFullBleedScale\": 1.08,\n"
                + "  \"overrides\": {\n"
                + "    \"com.tencent.tim\": {\"mode\": \"force_full_bleed\", \"scale\": 1.12},\n"
                + "    \"com.google.android.apps.maps\": {\"mode\": \"exclude\", \"scale\": 1.0}\n"
                + "  }\n"
                + "}";
        Config cfg = Config.fromJson(json);
        check(cfg.enabled && cfg.enableFullBleed && !cfg.enableWhitePlate, "Config booleans parsed");
        check(Math.abs(cfg.defaultFullBleedScale - 1.08f) < 0.001f, "Config defaultFullBleedScale parsed");
        check(cfg.getOverride("com.tencent.tim").mode == Config.Mode.FORCE_FULL_BLEED, "Override mode parsed");
        check(Math.abs(cfg.getOverride("com.tencent.tim").scale - 1.12f) < 0.001f, "Override scale parsed");
        check(cfg.getOverride("com.google.android.apps.maps").mode == Config.Mode.EXCLUDE, "Exclude override parsed");
    }

    private static void testLegacyFullBleedIcon() {
        // Simulates Idlefish / TIM legacy rounded-rect yellow icon with transparent margin
        PixelGrid g = new PixelGrid(192, 192);
        int yellow = 0xFFFFDA00;
        fillRoundedRect(g, 16, 16, 175, 175, 32, yellow);
        fillCircle(g, 96, 96, 36, 0xFF222222);

        IconAnalyzer.AnalysisResult res = IconAnalyzer.analyze(g, false, Config.defaults(), null);
        check(res.classification == IconAnalyzer.Classification.LEGACY_FULL_BLEED,
                "Legacy colored rounded-rect -> LEGACY_FULL_BLEED (got " + res.classification + ")");
        check(res.action == IconAnalyzer.Action.FULL_BLEED, "Action is FULL_BLEED");

        PixelGrid rebuilt = IconReconstructor.buildFullBleed(g, res.cropBox, 192, 1.0f, false);
        // Corners (0,0) and (191,191) must be opaque yellow (radial extrapolated), not transparent or white
        int corner = rebuilt.get(0, 0);
        check(((corner >>> 24) & 0xFF) == 255, "Rebuilt full-bleed corner is opaque");
        check(corner == yellow, String.format("Rebuilt full-bleed corner extrapolated to yellow (got 0x%08X)", corner));
    }

    private static void testLegacyWhitePlateWithGreyRing() {
        // Simulates WeType / Quark legacy icon: white rounded square with thin grey border & green logo in middle
        PixelGrid g = new PixelGrid(192, 192);
        fillRoundedRect(g, 16, 16, 175, 175, 32, 0xFFDADADA); // thin light-grey border
        fillRoundedRect(g, 20, 20, 171, 171, 28, 0xFFFFFFFF); // white interior
        fillCircle(g, 96, 96, 34, 0xFF07C160);                 // green centered logo

        IconAnalyzer.AnalysisResult res = IconAnalyzer.analyze(g, false, Config.defaults(), null);
        check(res.classification == IconAnalyzer.Classification.LEGACY_WHITE_PLATE,
                "Legacy white-plate icon -> LEGACY_WHITE_PLATE (got " + res.classification + ")");
        check(res.action == IconAnalyzer.Action.WHITE_PLATE, "Action is WHITE_PLATE");

        PixelGrid fg = IconReconstructor.buildWhitePlateForeground(g, res.cropBox, 192, 1.0f);
        // Foreground corners must be transparent, center must be green, and span normalized to ~56% (~108px)
        check(IconAnalyzer.isTransparent(fg.get(0, 0)), "White-plate foreground corner is transparent");
        check((fg.get(96, 96) & 0x00FFFFFF) == 0x07C160, "White-plate foreground center is green");
        // Verify scaled up beyond original 68px diameter to ~90px (47% of 192px)
        check(!IconAnalyzer.isTransparent(fg.get(96 - 40, 96)), "White-plate foreground logo scaled up properly");
    }

    private static void testFakeAdaptiveFullBleed() {
        // Simulates TIM / Xunlei fake AdaptiveIconDrawable: white 192x192 bg + blue rounded-rect 120x120 in center
        PixelGrid g = new PixelGrid(192, 192);
        fillRect(g, 0, 0, 191, 191, 0xFFFFFFFF);
        int blue = 0xFF1296DB;
        fillRoundedRect(g, 36, 36, 155, 155, 22, blue);
        fillCircle(g, 96, 96, 20, 0xFFFFFFFF);

        IconAnalyzer.AnalysisResult res = IconAnalyzer.analyze(g, true, Config.defaults(), null);
        check(res.classification == IconAnalyzer.Classification.FAKE_ADAPTIVE_FULL_BLEED,
                "Fake adaptive colored box -> FAKE_ADAPTIVE_FULL_BLEED (got " + res.classification + ")");
        PixelGrid rebuilt = IconReconstructor.buildFullBleed(g, res.cropBox, 192, 1.0f, true);
        check(rebuilt.get(2, 2) == blue, String.format("Fake adaptive corners extrapolated to blue (got 0x%08X)", rebuilt.get(2, 2)));
    }

    private static void testFakeAdaptiveTinyWhitePlate() {
        // Simulates Quark / WeType fake adaptive with tiny 56px colored logo on 192x192 white canvas (29%)
        PixelGrid g = new PixelGrid(192, 192);
        fillRect(g, 0, 0, 191, 191, 0xFFFFFFFF);
        fillCircle(g, 96, 96, 27, 0xFF2B6BFF);

        IconAnalyzer.AnalysisResult res = IconAnalyzer.analyze(g, true, Config.defaults(), null);
        check(res.classification == IconAnalyzer.Classification.FAKE_ADAPTIVE_WHITE_PLATE,
                "Fake adaptive tiny white-plate -> FAKE_ADAPTIVE_WHITE_PLATE (got " + res.classification + ")");
    }

    private static void testNormalWhiteAdaptiveNotTouched() {
        // Simulates Google Maps / Gmail: white 192x192 adaptive bg + irregular colored cross/pin spanning ~104px (54%)
        PixelGrid g = new PixelGrid(192, 192);
        fillRect(g, 0, 0, 191, 191, 0xFFFFFFFF);
        // Irregular pin/M shape: NOT a solid filled square, spans 54% of canvas
        fillRect(g, 44, 44, 62, 147, 0xFFEA4335);
        fillRect(g, 130, 44, 147, 147, 0xFF34A853);
        fillRect(g, 62, 60, 130, 78, 0xFF4285F4);

        IconAnalyzer.AnalysisResult res = IconAnalyzer.analyze(g, true, Config.defaults(), null);
        check(res.classification == IconAnalyzer.Classification.SKIP_NORMAL_WHITE_ADAPTIVE,
                "Normal Google-style white adaptive -> SKIP_NORMAL_WHITE_ADAPTIVE (got " + res.classification + ")");
        check(res.action == IconAnalyzer.Action.NONE, "Normal white adaptive action is NONE");
    }

    private static void testNormalFullBleedAdaptiveNotTouched() {
        PixelGrid g = new PixelGrid(192, 192);
        fillRect(g, 0, 0, 191, 191, 0xFF1DB954);
        fillCircle(g, 96, 96, 40, 0xFF000000);

        IconAnalyzer.AnalysisResult res = IconAnalyzer.analyze(g, true, Config.defaults(), null);
        check(res.classification == IconAnalyzer.Classification.SKIP_NORMAL_ADAPTIVE,
                "Normal colored adaptive -> SKIP_NORMAL_ADAPTIVE (got " + res.classification + ")");
    }

    private static void testIrregularTransparentLegacySkipped() {
        // Simulates an irregular transparent legacy icon (thin cross/key glyph, fillRatio < 0.52)
        PixelGrid g = new PixelGrid(192, 192);
        fillRect(g, 84, 24, 108, 168, 0xFF333333);
        fillRect(g, 24, 84, 168, 108, 0xFF333333);

        IconAnalyzer.AnalysisResult res = IconAnalyzer.analyze(g, false, Config.defaults(), null);
        check(res.classification == IconAnalyzer.Classification.SKIP_IRREGULAR_LEGACY,
                "Irregular transparent legacy -> SKIP_IRREGULAR_LEGACY (got " + res.classification + ")");
    }

    private static void testManualOverrides() {
        PixelGrid g = new PixelGrid(192, 192);
        fillRoundedRect(g, 16, 16, 175, 175, 32, 0xFFFFDA00);
        Config.AppOverride ex = new Config.AppOverride(Config.Mode.EXCLUDE, 1.0f);
        IconAnalyzer.AnalysisResult res = IconAnalyzer.analyze(g, false, Config.defaults(), ex);
        check(res.classification == IconAnalyzer.Classification.MANUAL_EXCLUDE && res.action == IconAnalyzer.Action.NONE,
                "Manual exclude skips legacy icon");

        Config.AppOverride force = new Config.AppOverride(Config.Mode.FORCE_AUTO, 1.0f);
        IconAnalyzer.AnalysisResult resForce = IconAnalyzer.analyze(g, false, Config.defaults(), force);
        check(resForce.action == IconAnalyzer.Action.FULL_BLEED, "FORCE_AUTO picks FULL_BLEED for colored icon");
    }

    private static void testAdaptiveGradientWithEdgeForeground() {
        // Simulates Chaoxing (学习通): orange-red (top-right) to deep-red (bottom-left) gradient
        // with white shooting-star tails touching the bottom edge!
        PixelGrid g = new PixelGrid(192, 192);
        for (int y = 0; y < 192; y++) {
            for (int x = 0; x < 192; x++) {
                float tx = x / 191f;
                float ty = y / 191f;
                int r = Math.round(235 - 40 * ty + 8 * tx);
                int gr = Math.round(68 - 46 * ty + 10 * tx);
                int b = Math.round(36 - 10 * ty);
                g.set(x, y, 0xFF000000 | (r << 16) | (gr << 8) | b);
            }
        }
        // White foreground stripes touching bottom edge (~20% of bottom border)
        fillRect(g, 36, 120, 56, 191, 0xFFFFFFFF);
        fillRect(g, 92, 110, 112, 191, 0xFFFFFFFF);

        PixelGrid.Bounds box = new PixelGrid.Bounds(0, 0, 191, 191);
        IconReconstructor.BackgroundField bg = IconReconstructor.detectAdaptiveBackground(g, box);
        check(bg != null, "Chaoxing-style red gradient with white bottom tail detected as adaptive bg");
        check(bg != null && bg.isGradient, "Detected adaptive bg recognized as smooth linear gradient");
        check(bg != null && bg.toCssBackground().startsWith("linear-gradient("),
                "Gradient background exports CSS linear-gradient (" + (bg != null ? bg.toCssBackground() : "null") + ")");

        // Scale down to 0.72x with adaptive bg ON -> bottom outer area below white tail must stay RED, not white streak!
        PixelGrid rebuiltOn = IconReconstructor.buildFullBleed(g, box, 192, 0.72f, false, true);
        int belowWhiteTail = rebuiltOn.get(102, 185);
        int rOn = (belowWhiteTail >>> 16) & 0xFF;
        int gOn = (belowWhiteTail >>> 8) & 0xFF;
        int bOn = belowWhiteTail & 0xFF;
        check(rOn >= 165 && gOn <= 50 && bOn <= 50,
                String.format("Adaptive bg ON keeps bottom outer area red (got #%06X)", belowWhiteTail & 0xFFFFFF));

        // Compare with adaptive bg OFF -> falls back to radial extrapolation (streaks white from bottom edge)
        PixelGrid rebuiltOff = IconReconstructor.buildFullBleed(g, box, 192, 0.72f, false, false);
        int belowOff = rebuiltOff.get(102, 185);
        int rOff = (belowOff >>> 16) & 0xFF;
        int gOff = (belowOff >>> 8) & 0xFF;
        int bOff = belowOff & 0xFF;
        check(rOff >= 240 && gOff >= 240 && bOff >= 240,
                String.format("Adaptive bg OFF falls back to radial extrapolation (got #%06X)", belowOff & 0xFFFFFF));
    }

    private static void testMultiColorQuadFallsBackToRadial() {
        // Simulates Amap (高德地图): 4 distinct colored quadrants -> must NOT force a single adaptive bg
        PixelGrid g = new PixelGrid(192, 192);
        fillRect(g, 0, 0, 95, 95, 0xFFC5F58E);     // top-left light green
        fillRect(g, 96, 0, 191, 95, 0xFFECEFF1);   // top-right light grey
        fillRect(g, 0, 96, 95, 191, 0xFFF5F5F5);   // bottom-left off-white
        fillRect(g, 96, 96, 191, 191, 0xFF7BE3FF); // bottom-right cyan

        PixelGrid.Bounds box = new PixelGrid.Bounds(0, 0, 191, 191);
        IconReconstructor.BackgroundField bg = IconReconstructor.detectAdaptiveBackground(g, box);
        check(bg == null, "Multi-color quadrant icon (Amap style) rejected by adaptive bg fitter");

        PixelGrid rebuilt = IconReconstructor.buildFullBleed(g, box, 192, 0.85f, false, true);
        int tl = rebuilt.get(2, 2);
        int br = rebuilt.get(189, 189);
        check(((tl >>> 8) & 0xFF) > 220 && (tl & 0xFF) < 170,
                String.format("Amap top-left corner preserved green via radial fallback (got #%06X)", tl & 0xFFFFFF));
        check((br & 0xFF) > 230 && ((br >>> 16) & 0xFF) < 150,
                String.format("Amap bottom-right corner preserved cyan via radial fallback (got #%06X)", br & 0xFFFFFF));
    }

    private static void testAdaptiveBgToggleAndScaleRange() {
        Config def = Config.fromJson("{\"enabled\": true}");
        check(def.enableAdaptiveBg, "enableAdaptiveBg defaults to true for legacy config.json");

        Config off = Config.fromJson("{\"enabled\": true, \"enableAdaptiveBg\": false, \"defaultFullBleedScale\": 0.65}");
        check(!off.enableAdaptiveBg, "enableAdaptiveBg=false parsed properly");
        check(Math.abs(off.defaultFullBleedScale - 0.65f) < 0.001f, "Scale 0.65 allowed");
        check(Math.abs(Config.clampScale(0.40f) - 0.65f) < 0.001f, "Scale clamps lower bound to 0.65");
        check(Math.abs(Config.clampScale(1.80f) - 1.30f) < 0.001f, "Scale clamps upper bound to 1.30");
    }
}
