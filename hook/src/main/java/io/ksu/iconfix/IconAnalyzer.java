package io.ksu.iconfix;

/**
 * Dual-strategy icon classifier:
 *  - Type 1 (FULL_BLEED): Colored/dark solid-plate icons wrapped with white borders
 *    (e.g., TIM, Idlefish, Xunlei, MIUI Camera).
 *  - Type 2 (WHITE_PLATE): White-background icons shrunk/double-wrapped by Pixel Launcher
 *    or fake-adaptive containers with tiny foreground / inner grey ring (e.g., WeType, Quark).
 *  - Normal Adaptive icons (e.g., Google Maps, Chrome, Gmail) are left untouched.
 */
public final class IconAnalyzer {
    public enum Classification {
        MANUAL_EXCLUDE,
        MANUAL_FULL_BLEED,
        MANUAL_WHITE_PLATE,
        LEGACY_FULL_BLEED,
        LEGACY_WHITE_PLATE,
        FAKE_ADAPTIVE_FULL_BLEED,
        FAKE_ADAPTIVE_WHITE_PLATE,
        SKIP_IRREGULAR_LEGACY,
        SKIP_NORMAL_ADAPTIVE,
        SKIP_NORMAL_WHITE_ADAPTIVE,
        SKIP_DISABLED
    }

    public enum Action {
        NONE,
        FULL_BLEED,
        WHITE_PLATE
    }

    public static final class AnalysisResult {
        public final Classification classification;
        public final Action action;
        public final PixelGrid.Bounds cropBox;
        public final float fillRatio;
        public final float contentRatio;
        public final float whiteBorderRatio;
        public final boolean hasInnerGreyRing;
        public final String reason;

        public AnalysisResult(
                Classification classification,
                Action action,
                PixelGrid.Bounds cropBox,
                float fillRatio,
                float contentRatio,
                float whiteBorderRatio,
                boolean hasInnerGreyRing,
                String reason) {
            this.classification = classification;
            this.action = action;
            this.cropBox = cropBox;
            this.fillRatio = fillRatio;
            this.contentRatio = contentRatio;
            this.whiteBorderRatio = whiteBorderRatio;
            this.hasInnerGreyRing = hasInnerGreyRing;
            this.reason = reason;
        }
    }

    private IconAnalyzer() {}

    public static boolean isTransparent(int argb) {
        return ((argb >>> 24) & 0xFF) <= 12;
    }

    public static boolean isNearWhite(int argb) {
        int a = (argb >>> 24) & 0xFF;
        if (a <= 200) return false;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        return min >= 232 && (max - min) <= 22;
    }

    /**
     * Catches thin light-grey rounded borders or soft drop shadows often drawn
     * around white-background Chinese app icons (e.g., WeType / Quark).
     */
    public static boolean isLightNeutralRim(int argb) {
        int a = (argb >>> 24) & 0xFF;
        if (a <= 12) return true;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        // Blend over white for semi-transparent shadow edges
        if (a < 245) {
            int br = (r * a + 255 * (255 - a)) / 255;
            int bg = (g * a + 255 * (255 - a)) / 255;
            int bb = (b * a + 255 * (255 - a)) / 255;
            max = Math.max(br, Math.max(bg, bb));
            min = Math.min(br, Math.min(bg, bb));
        }
        return min >= 188 && (max - min) <= 24;
    }

    public static AnalysisResult analyze(
            PixelGrid grid,
            boolean isAdaptive,
            Config config,
            Config.AppOverride override) {
        if (!config.enabled) {
            return new AnalysisResult(
                    Classification.SKIP_DISABLED, Action.NONE, null, 0f, 0f, 0f, false, "模块总开关已关闭");
        }

        PixelGrid.Bounds opaqueBox = findOpaqueBounds(grid);
        if (opaqueBox.isEmpty()) {
            return new AnalysisResult(
                    Classification.SKIP_IRREGULAR_LEGACY, Action.NONE, null, 0f, 0f, 0f, false, "空图标");
        }

        // Manual override handling
        if (override != null && override.mode != Config.Mode.AUTO) {
            if (override.mode == Config.Mode.EXCLUDE) {
                return new AnalysisResult(
                        Classification.MANUAL_EXCLUDE, Action.NONE, opaqueBox, 0f, 0f, 0f, false, "已移入不修改组");
            }
            if (override.mode == Config.Mode.FORCE_AUTO) {
                float pw = isAdaptive ? sampleOuterRingWhiteRatio(grid) : samplePerimeterWhiteRatio(grid, opaqueBox);
                PixelGrid.Bounds colored = findColoredBounds(grid, opaqueBox);
                PixelGrid.Bounds target = colored.isEmpty() ? opaqueBox : colored;
                float cr = (float) Math.max(target.width(), target.height()) / grid.width;
                if (pw >= 0.70f) {
                    // Check if interior is a solid colored square vs white-plate logo
                    float coloredFill = computeNonWhiteFillRatio(grid, target);
                    float edgeScore = computeStraightColoredEdgeScore(grid, target);
                    if (coloredFill >= 0.78f && edgeScore >= 0.72f) {
                        return new AnalysisResult(
                                Classification.FAKE_ADAPTIVE_FULL_BLEED, Action.FULL_BLEED, target, coloredFill, cr, pw, false, "已手动移入修改组");
                    }
                    return new AnalysisResult(
                            Classification.MANUAL_WHITE_PLATE, Action.WHITE_PLATE, target, coloredFill, cr, pw, false, "已手动移入修改组");
                }
                return new AnalysisResult(
                        Classification.MANUAL_FULL_BLEED, Action.FULL_BLEED, opaqueBox, 1f, cr, pw, false, "已手动移入修改组");
            }
            if (override.mode == Config.Mode.FORCE_FULL_BLEED) {
                PixelGrid.Bounds colored = findColoredBounds(grid, opaqueBox);
                PixelGrid.Bounds target = colored.isEmpty() ? opaqueBox : colored;
                float cr = (float) Math.max(target.width(), target.height()) / grid.width;
                return new AnalysisResult(
                        Classification.MANUAL_FULL_BLEED, Action.FULL_BLEED, target, 1f, cr, 0f, false, "手动强制满底外推");
            }
            if (override.mode == Config.Mode.FORCE_WHITE_PLATE) {
                PixelGrid.Bounds colored = findColoredBounds(grid, opaqueBox);
                PixelGrid.Bounds target = colored.isEmpty() ? opaqueBox : colored;
                float cr = (float) Math.max(target.width(), target.height()) / grid.width;
                return new AnalysisResult(
                        Classification.MANUAL_WHITE_PLATE, Action.WHITE_PLATE, target, 1f, cr, 1f, false, "手动强制白底放大");
            }
        }

        if (!isAdaptive) {
            return analyzeLegacy(grid, opaqueBox, config);
        } else {
            return analyzeAdaptive(grid, opaqueBox, config);
        }
    }

    private static AnalysisResult analyzeLegacy(PixelGrid grid, PixelGrid.Bounds opaqueBox, Config config) {
        float fillRatio = computeOpaqueFillRatio(grid, opaqueBox);
        float contentRatio = (float) Math.max(opaqueBox.width(), opaqueBox.height()) / grid.width;
        if (fillRatio < 0.52f) {
            return new AnalysisResult(
                    Classification.SKIP_IRREGULAR_LEGACY,
                    Action.NONE,
                    opaqueBox,
                    fillRatio,
                    contentRatio,
                    0f,
                    false,
                    String.format("透明异形旧图标 (填充率 %.0f%%)，自动放行防拉花", fillRatio * 100f));
        }

        float perimeterWhite = samplePerimeterWhiteRatio(grid, opaqueBox);
        if (perimeterWhite < 0.65f) {
            if (!config.enableFullBleed) {
                return new AnalysisResult(
                        Classification.SKIP_DISABLED, Action.NONE, opaqueBox, fillRatio, contentRatio, perimeterWhite, false, "满底外推开关已关闭");
            }
            return new AnalysisResult(
                    Classification.LEGACY_FULL_BLEED,
                    Action.FULL_BLEED,
                    opaqueBox,
                    fillRatio,
                    contentRatio,
                    perimeterWhite,
                    false,
                    String.format("非自适应实心彩底图标 (填充率 %.0f%%，边白 %.0f%%)", fillRatio * 100f, perimeterWhite * 100f));
        }

        // Legacy white-background icon (e.g. WeType / Quark): strip white & faint grey rim to isolate colored logo
        PixelGrid.Bounds coloredBox = findColoredBounds(grid, opaqueBox);
        if (coloredBox.isEmpty()) {
            return new AnalysisResult(
                    Classification.SKIP_IRREGULAR_LEGACY, Action.NONE, opaqueBox, fillRatio, contentRatio, perimeterWhite, false, "纯白旧图标无彩色主体");
        }
        float coloredRatio = (float) Math.max(coloredBox.width(), coloredBox.height()) / grid.width;
        if (!config.enableWhitePlate) {
            return new AnalysisResult(
                    Classification.SKIP_DISABLED, Action.NONE, coloredBox, fillRatio, coloredRatio, perimeterWhite, false, "白底放大开关已关闭");
        }
        return new AnalysisResult(
                Classification.LEGACY_WHITE_PLATE,
                Action.WHITE_PLATE,
                coloredBox,
                fillRatio,
                coloredRatio,
                perimeterWhite,
                true,
                String.format("非自适应白底图标 (边缘纯白 %.0f%%，主体占比 %.0f%%)，去双层白圈并放大主体",
                        perimeterWhite * 100f, coloredRatio * 100f));
    }

    private static AnalysisResult analyzeAdaptive(PixelGrid grid, PixelGrid.Bounds opaqueBox, Config config) {
        if (!config.enableFakeAdaptiveFix) {
            return new AnalysisResult(
                    Classification.SKIP_NORMAL_ADAPTIVE, Action.NONE, opaqueBox, 1f, 1f, 0f, false, "假自适应检测已关闭");
        }

        float outerWhiteRatio = sampleOuterRingWhiteRatio(grid);
        if (outerWhiteRatio < 0.90f) {
            return new AnalysisResult(
                    Classification.SKIP_NORMAL_ADAPTIVE,
                    Action.NONE,
                    opaqueBox,
                    1f,
                    1f,
                    outerWhiteRatio,
                    false,
                    String.format("正常满幅自适应图标 (外圈白度 %.0f%%)", outerWhiteRatio * 100f));
        }

        // Outer ring is solid white -> locate colored interior (skipping white & light neutral rim)
        PixelGrid.Bounds coloredBox = findColoredBounds(grid, opaqueBox);
        if (coloredBox.isEmpty()) {
            return new AnalysisResult(
                    Classification.SKIP_NORMAL_WHITE_ADAPTIVE,
                    Action.NONE,
                    opaqueBox,
                    0f,
                    0f,
                    outerWhiteRatio,
                    false,
                    "白底自适应图标（无明显彩色块）");
        }

        float cw = coloredBox.width();
        float ch = coloredBox.height();
        float contentRatio = Math.max(cw, ch) / grid.width;
        float aspect = cw / Math.max(1f, ch);
        float coloredFill = computeNonWhiteFillRatio(grid, coloredBox);
        float straightEdgeScore = computeStraightColoredEdgeScore(grid, coloredBox);

        // Case B1: White-framed colored rounded-rect (TIM / Idlefish / Xunlei style fake adaptive)
        boolean isFakeFullBleed = contentRatio >= 0.48f
                && contentRatio <= 0.80f
                && aspect >= 0.85f
                && aspect <= 1.18f
                && coloredFill >= 0.82f
                && straightEdgeScore >= 0.78f;

        if (isFakeFullBleed) {
            if (!config.enableFullBleed) {
                return new AnalysisResult(
                        Classification.SKIP_DISABLED, Action.NONE, coloredBox, coloredFill, contentRatio, outerWhiteRatio, false, "满底外推开关已关闭");
            }
            return new AnalysisResult(
                    Classification.FAKE_ADAPTIVE_FULL_BLEED,
                    Action.FULL_BLEED,
                    coloredBox,
                    coloredFill,
                    contentRatio,
                    outerWhiteRatio,
                    false,
                    String.format("假自适应套白框 (实心块占比 %.0f%%，填充 %.0f%%，直边 %.0f%%)",
                            contentRatio * 100f, coloredFill * 100f, straightEdgeScore * 100f));
        }

        // Case B2: White-plate double-shrunk or inner-grey-ring logo (WeType / Quark style fake adaptive)
        boolean hasGreyRing = detectInnerGreyRing(grid, coloredBox);
        boolean isTinyForeground = contentRatio >= 0.14f && contentRatio < 0.35f;

        if (isTinyForeground || (hasGreyRing && contentRatio < 0.62f)) {
            if (!config.enableWhitePlate) {
                return new AnalysisResult(
                        Classification.SKIP_DISABLED, Action.NONE, coloredBox, coloredFill, contentRatio, outerWhiteRatio, hasGreyRing, "白底放大开关已关闭");
            }
            return new AnalysisResult(
                    Classification.FAKE_ADAPTIVE_WHITE_PLATE,
                    Action.WHITE_PLATE,
                    coloredBox,
                    coloredFill,
                    contentRatio,
                    outerWhiteRatio,
                    hasGreyRing,
                    hasGreyRing
                            ? String.format("白底带内灰圈套娃 (主体占比 %.0f%%)，清除内圈并放大主体", contentRatio * 100f)
                            : String.format("白底前景异常偏小 (主体占比 %.0f%%)，归一化放大主体", contentRatio * 100f));
        }

        return new AnalysisResult(
                Classification.SKIP_NORMAL_WHITE_ADAPTIVE,
                Action.NONE,
                coloredBox,
                coloredFill,
                contentRatio,
                outerWhiteRatio,
                false,
                String.format("正常白底自适应图标 (主体占比 %.0f%%)，保持原样", contentRatio * 100f));
    }

    private static PixelGrid.Bounds findOpaqueBounds(PixelGrid grid) {
        int minX = grid.width, minY = grid.height, maxX = -1, maxY = -1;
        for (int y = 0; y < grid.height; y++) {
            int row = y * grid.width;
            for (int x = 0; x < grid.width; x++) {
                if (!isTransparent(grid.pixels[row + x])) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        return new PixelGrid.Bounds(minX, minY, maxX, maxY);
    }

    private static PixelGrid.Bounds findColoredBounds(PixelGrid grid, PixelGrid.Bounds within) {
        int minX = within.right + 1, minY = within.bottom + 1, maxX = -1, maxY = -1;
        for (int y = within.top; y <= within.bottom; y++) {
            int row = y * grid.width;
            for (int x = within.left; x <= within.right; x++) {
                int p = grid.pixels[row + x];
                if (!isTransparent(p) && !isLightNeutralRim(p)) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        return new PixelGrid.Bounds(minX, minY, maxX, maxY);
    }

    private static float computeOpaqueFillRatio(PixelGrid grid, PixelGrid.Bounds box) {
        int total = box.width() * box.height();
        if (total <= 0) return 0f;
        int opaque = 0;
        for (int y = box.top; y <= box.bottom; y++) {
            int row = y * grid.width;
            for (int x = box.left; x <= box.right; x++) {
                if (!isTransparent(grid.pixels[row + x])) opaque++;
            }
        }
        return (float) opaque / total;
    }

    private static float computeNonWhiteFillRatio(PixelGrid grid, PixelGrid.Bounds box) {
        int total = box.width() * box.height();
        if (total <= 0) return 0f;
        int nonWhite = 0;
        for (int y = box.top; y <= box.bottom; y++) {
            int row = y * grid.width;
            for (int x = box.left; x <= box.right; x++) {
                int p = grid.pixels[row + x];
                if (!isTransparent(p) && !isNearWhite(p)) nonWhite++;
            }
        }
        return (float) nonWhite / total;
    }

    /**
     * Samples the inset perimeter of opaqueBox (skipping rounded corners) to see
     * whether the icon's own plate edge is white or colored.
     */
    private static float samplePerimeterWhiteRatio(PixelGrid grid, PixelGrid.Bounds box) {
        int insetX = Math.max(2, Math.round(box.width() * 0.08f));
        int insetY = Math.max(2, Math.round(box.height() * 0.08f));
        int cornerSkipX = Math.max(insetX, Math.round(box.width() * 0.24f));
        int cornerSkipY = Math.max(insetY, Math.round(box.height() * 0.24f));

        int total = 0;
        int white = 0;

        int topY = Math.min(box.bottom, box.top + insetY);
        int botY = Math.max(box.top, box.bottom - insetY);
        for (int x = box.left + cornerSkipX; x <= box.right - cornerSkipX; x++) {
            int pt = grid.get(x, topY);
            if (!isTransparent(pt)) { total++; if (isNearWhite(pt)) white++; }
            int pb = grid.get(x, botY);
            if (!isTransparent(pb)) { total++; if (isNearWhite(pb)) white++; }
        }

        int leftX = Math.min(box.right, box.left + insetX);
        int rightX = Math.max(box.left, box.right - insetX);
        for (int y = box.top + cornerSkipY; y <= box.bottom - cornerSkipY; y++) {
            int pl = grid.get(leftX, y);
            if (!isTransparent(pl)) { total++; if (isNearWhite(pl)) white++; }
            int pr = grid.get(rightX, y);
            if (!isTransparent(pr)) { total++; if (isNearWhite(pr)) white++; }
        }

        return total == 0 ? 0f : (float) white / total;
    }

    /**
     * Checks the outer 12% border of the 108dp canvas (outside the 72dp visible viewport)
     * to determine if the adaptive background is solid white.
     */
    private static float sampleOuterRingWhiteRatio(PixelGrid grid) {
        int band = Math.max(4, Math.round(grid.width * 0.12f));
        int total = 0;
        int white = 0;
        for (int y = 0; y < grid.height; y += 2) {
            int row = y * grid.width;
            for (int x = 0; x < grid.width; x += 2) {
                if (x < band || x >= grid.width - band || y < band || y >= grid.height - band) {
                    total++;
                    if (isNearWhite(grid.pixels[row + x])) white++;
                }
            }
        }
        return total == 0 ? 0f : (float) white / total;
    }

    /**
     * Verifies whether the 4 middle edge segments of coloredBox form crisp straight
     * non-white edges (distinguishing a rounded-rect fake icon from irregular logos like Maps/Gmail).
     */
    private static float computeStraightColoredEdgeScore(PixelGrid grid, PixelGrid.Bounds box) {
        int inset = Math.max(2, Math.round(Math.min(box.width(), box.height()) * 0.04f));
        int skipX = Math.round(box.width() * 0.25f);
        int skipY = Math.round(box.height() * 0.25f);
        int total = 0;
        int solid = 0;

        int ty = Math.min(box.bottom, box.top + inset);
        int by = Math.max(box.top, box.bottom - inset);
        for (int x = box.left + skipX; x <= box.right - skipX; x++) {
            total += 2;
            if (!isLightNeutralRim(grid.get(x, ty))) solid++;
            if (!isLightNeutralRim(grid.get(x, by))) solid++;
        }

        int lx = Math.min(box.right, box.left + inset);
        int rx = Math.max(box.left, box.right - inset);
        for (int y = box.top + skipY; y <= box.bottom - skipY; y++) {
            total += 2;
            if (!isLightNeutralRim(grid.get(lx, y))) solid++;
            if (!isLightNeutralRim(grid.get(rx, y))) solid++;
        }
        return total == 0 ? 0f : (float) solid / total;
    }

    /**
     * Detects a faint light-grey ring/border surrounding a white-plate logo
     * between coloredBox and the outer white margin.
     */
    private static boolean detectInnerGreyRing(PixelGrid grid, PixelGrid.Bounds coloredBox) {
        int cx = grid.width / 2;
        int cy = grid.height / 2;
        int innerR = Math.max(coloredBox.width(), coloredBox.height()) / 2 + 2;
        int outerR = Math.round(grid.width * 0.44f);
        if (innerR >= outerR) return false;

        int ringHits = 0;
        int rays = 16;
        for (int i = 0; i < rays; i++) {
            double angle = (2.0 * Math.PI * i) / rays;
            double dx = Math.cos(angle);
            double dy = Math.sin(angle);
            for (int r = innerR; r <= outerR; r++) {
                int x = cx + (int) Math.round(dx * r);
                int y = cy + (int) Math.round(dy * r);
                if (x < 0 || x >= grid.width || y < 0 || y >= grid.height) break;
                int p = grid.get(x, y);
                if (!isTransparent(p) && !isNearWhite(p) && isLightNeutralRim(p)) {
                    ringHits++;
                    break;
                }
            }
        }
        return ringHits >= 10;
    }
}
