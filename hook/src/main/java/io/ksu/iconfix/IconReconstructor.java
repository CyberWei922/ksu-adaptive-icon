package io.ksu.iconfix;

/**
 * Pure-JVM icon reconstructor implementing:
 *  - Strategy 1 (buildFullBleed): trims halo, scales body to adaptive viewport,
 *    and fills outer 108dp canvas via radial extrapolation.
 *  - Strategy 2 (buildWhitePlateForeground): crops colored logo and normalizes
 *    its visual weight to standard adaptive icon foreground proportions (~56% of 108dp).
 */
public final class IconReconstructor {
    // Android AdaptiveIconDrawable spec: full canvas is 108dp, visible circle mask diameter is 72dp (72/108 = 2/3).
    // Setting square side length = 2/3 of 108dp matches 100% of the circle diameter at any launcher icon size.
    private static final float FULL_BLEED_VIEWPORT_RATIO = 2.0f / 3.0f;
    // Calibrated against real Google white-plate adaptive icons on device (Gmail 0.47, Photos 0.48, YouTube 0.48).
    private static final float WHITE_PLATE_CONTENT_RATIO = 0.47f;

    private IconReconstructor() {}

    /**
     * Fitted 2D linear background color field: C(nx, ny) = a*nx + b*ny + c
     * where (nx, ny) are normalized coordinates relative to the icon plate center.
     * Automatically represents both solid colors (a=b=0) and smooth linear gradients.
     */
    public static final class BackgroundField {
        public final float cx, cy, halfW, halfH;
        public final float ar, br, cr;
        public final float ag, bg, cg;
        public final float ab, bb, cb;
        public final int centerColor;
        public final float inlierRatio;
        public final float meanError;
        public final boolean isGradient;

        BackgroundField(
                float cx, float cy, float halfW, float halfH,
                float ar, float br, float cr,
                float ag, float bg, float cg,
                float ab, float bb, float cb,
                float inlierRatio, float meanError, boolean isGradient) {
            this.cx = cx;
            this.cy = cy;
            this.halfW = halfW;
            this.halfH = halfH;
            this.ar = ar; this.br = br; this.cr = cr;
            this.ag = ag; this.bg = bg; this.cg = cg;
            this.ab = ab; this.bb = bb; this.cb = cb;
            this.centerColor = 0xFF000000
                    | (clampByte(Math.round(cr)) << 16)
                    | (clampByte(Math.round(cg)) << 8)
                    | clampByte(Math.round(cb));
            this.inlierRatio = inlierRatio;
            this.meanError = meanError;
            this.isGradient = isGradient;
        }

        public int sample(float x, float y) {
            if (!isGradient) {
                return centerColor;
            }
            return sampleNormalized((x - cx) / halfW, (y - cy) / halfH);
        }

        public int sampleNormalized(float rawNx, float rawNy) {
            if (!isGradient) {
                return centerColor;
            }
            float nx = softExtrapolate(rawNx);
            float ny = softExtrapolate(rawNy);
            int r = clampByte(Math.round(ar * nx + br * ny + cr));
            int g = clampByte(Math.round(ag * nx + bg * ny + cg));
            int b = clampByte(Math.round(ab * nx + bb * ny + cb));
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }

        /**
         * Exports a CSS background value matching this fitted field:
         *  - Solid backgrounds -> "#rrggbb"
         *  - Smooth linear gradients -> "linear-gradient(<deg>deg, #start 0%, #mid 50%, #end 100%)"
         */
        public String toCssBackground() {
            String midHex = String.format(java.util.Locale.US, "#%06x", centerColor & 0x00FFFFFF);
            if (!isGradient) {
                return midHex;
            }
            // Pick dominant channel gradient to align channel signs, then energy-average direction
            float mR = ar * ar + br * br;
            float mG = ag * ag + bg * bg;
            float mB = ab * ab + bb * bb;
            float refX, refY;
            if (mR >= mG && mR >= mB) {
                refX = ar; refY = br;
            } else if (mG >= mB) {
                refX = ag; refY = bg;
            } else {
                refX = ab; refY = bb;
            }

            float gx = 0f, gy = 0f;
            float[][] grads = {{ar, br}, {ag, bg}, {ab, bb}};
            for (float[] g : grads) {
                float mag = (float) Math.hypot(g[0], g[1]);
                if (mag < 1e-3f) continue;
                float sign = (g[0] * refX + g[1] * refY >= 0f) ? 1f : -1f;
                gx += sign * g[0] * mag;
                gy += sign * g[1] * mag;
            }
            float gNorm = (float) Math.hypot(gx, gy);
            if (gNorm < 1e-3f) {
                return midHex;
            }
            float ux = gx / gNorm;
            float uy = gy / gNorm;

            // CSS angle: 0deg = up (0,-1), 90deg = right (1,0), 180deg = down (0,1)
            int deg = (int) Math.round((Math.toDegrees(Math.atan2(ux, -uy)) + 360.0) % 360.0);
            if (deg == 360) deg = 0;

            // W3C linear-gradient half-axis length in normalized box coords is |ux| + |uy|
            float span = Math.abs(ux) + Math.abs(uy);
            int cStart = sampleNormalized(-ux * span, -uy * span);
            int cEnd = sampleNormalized(ux * span, uy * span);

            return String.format(java.util.Locale.US,
                    "linear-gradient(%ddeg, #%06x 0%%, %s 50%%, #%06x 100%%)",
                    deg, cStart & 0x00FFFFFF, midHex, cEnd & 0x00FFFFFF);
        }

        private static float softExtrapolate(float u) {
            float abs = Math.abs(u);
            if (abs <= 1.0f) return u;
            float extra = Math.min(0.8f, abs - 1.0f);
            float damped = 1.0f + 0.45f * extra;
            return u >= 0f ? damped : -damped;
        }
    }

    /**
     * Builds a full-bleed 108dp-equivalent opaque pixel grid using adaptive background fill
     * (when enabled and border color is uniform/smoothly graded) or radial extrapolation fallback.
     */
    public static PixelGrid buildFullBleed(
            PixelGrid src,
            PixelGrid.Bounds cropBox,
            int outSize,
            float userScale,
            boolean stripWhiteCorners) {
        return buildFullBleed(src, cropBox, outSize, userScale, stripWhiteCorners, true);
    }

    public static PixelGrid buildFullBleed(
            PixelGrid src,
            PixelGrid.Bounds cropBox,
            int outSize,
            float userScale,
            boolean stripWhiteCorners,
            boolean enableAdaptiveBg) {
        float scale = Config.clampScale(userScale);
        // Trim 1-2px of potential anti-aliased fringe on outer boundary
        int trim = Math.max(1, Math.min(3, Math.round(Math.min(cropBox.width(), cropBox.height()) * 0.02f)));
        PixelGrid.Bounds cleanBox = cropBox.inset(trim, trim);

        int cw = cleanBox.width();
        int ch = cleanBox.height();
        int targetSpan = Math.min(outSize, Math.max(16, Math.round(outSize * FULL_BLEED_VIEWPORT_RATIO * scale)));

        int dstW, dstH;
        if (cw >= ch) {
            dstW = targetSpan;
            dstH = Math.max(1, Math.round((float) targetSpan * ch / cw));
        } else {
            dstH = targetSpan;
            dstW = Math.max(1, Math.round((float) targetSpan * cw / ch));
        }

        PixelGrid canvas = new PixelGrid(outSize, outSize);
        int offsetX = (outSize - dstW) / 2;
        int offsetY = (outSize - dstH) / 2;
        blitBilinear(src, cleanBox, canvas, offsetX, offsetY, dstW, dstH);

        // Only strip opaque white corners for FAKE_ADAPTIVE_FULL_BLEED (never for legacy bitmaps
        // whose silver/white body or edge-touching graphics must remain 100% intact).
        if (stripWhiteCorners) {
            stripOuterWhiteCorners(canvas, offsetX, offsetY, dstW, dstH);
        }

        // Adaptive solid/gradient background coverage: avoids radial streaking when scaling down
        // uniform/gradient-background icons with edge-touching foregrounds (e.g. Chaoxing, TIM).
        if (enableAdaptiveBg) {
            BackgroundField bg = fitAdaptiveBackground(canvas, offsetX, offsetY, dstW, dstH);
            if (bg != null) {
                compositeOnAdaptiveBackground(canvas, offsetX, offsetY, dstW, dstH, bg);
                return canvas;
            }
        }

        // Fallback: radial extrapolation for multi-color / complex-border icons (e.g. Amap, Camera)
        return applyRadialExtrapolation(canvas);
    }

    /**
     * Analyzes an icon's crop region to detect if it has a consistent solid or smooth
     * linear-gradient background (used for preview metadata and unit testing).
     */
    public static BackgroundField detectAdaptiveBackground(PixelGrid src, PixelGrid.Bounds box) {
        if (src == null || box == null || box.isEmpty()) return null;
        int trim = Math.max(1, Math.min(3, Math.round(Math.min(box.width(), box.height()) * 0.02f)));
        PixelGrid.Bounds clean = box.inset(trim, trim);
        return fitAdaptiveBackground(src, clean.left, clean.top, clean.width(), clean.height());
    }

    private static void compositeOnAdaptiveBackground(
            PixelGrid canvas, int ox, int oy, int w, int h, BackgroundField bg) {
        int outSize = canvas.width;
        int x1 = ox + w - 1;
        int y1 = oy + h - 1;
        int featherPx = Math.max(3, Math.min(8, Math.min(w, h) / 48));

        for (int y = 0; y < outSize; y++) {
            int row = y * outSize;
            for (int x = 0; x < outSize; x++) {
                int bgColor = bg.sample(x, y);
                if (x < ox || x > x1 || y < oy || y > y1) {
                    canvas.pixels[row + x] = bgColor;
                    continue;
                }
                int p = canvas.pixels[row + x];
                int a = (p >>> 24) & 0xFF;
                if (a <= 4) {
                    canvas.pixels[row + x] = bgColor;
                } else if (a < 245) {
                    canvas.pixels[row + x] = alphaOverOpaque(p, bgColor);
                } else {
                    int edgeDist = Math.min(Math.min(x - ox, x1 - x), Math.min(y - oy, y1 - y));
                    if (edgeDist < featherPx && colorDistSq(p, bgColor) <= 28 * 28) {
                        float t = (float) edgeDist / featherPx;
                        canvas.pixels[row + x] = lerpOpaque(bgColor, p, t);
                    }
                }
            }
        }
    }

    /**
     * Robust 2D linear background fitter:
     *  1. Samples pixels along all 4 inset borders (plus diagonal corner probes).
     *  2. Finds the densest dominant color cluster (rejecting edge-touching foregrounds).
     *  3. Runs 2-pass IRLS 2D plane least-squares fitting for R, G, B channels.
     *  4. Accepts only when >= 62% of border samples, >= 3 edges, and mean error <= 14 match.
     */
    static BackgroundField fitAdaptiveBackground(PixelGrid grid, int ox, int oy, int w, int h) {
        if (w < 16 || h < 16) return null;
        int x0 = Math.max(0, ox);
        int y0 = Math.max(0, oy);
        int x1 = Math.min(grid.width - 1, ox + w - 1);
        int y1 = Math.min(grid.height - 1, oy + h - 1);
        int bw = x1 - x0 + 1;
        int bh = y1 - y0 + 1;
        if (bw < 16 || bh < 16) return null;

        float cx = x0 + (bw - 1) * 0.5f;
        float cy = y0 + (bh - 1) * 0.5f;
        float halfW = Math.max(1f, bw * 0.5f);
        float halfH = Math.max(1f, bh * 0.5f);

        int insetX = Math.max(2, Math.round(bw * 0.035f));
        int insetY = Math.max(2, Math.round(bh * 0.035f));
        int skipX = Math.max(insetX, Math.round(bw * 0.14f));
        int skipY = Math.max(insetY, Math.round(bh * 0.14f));
        int maxProbe = Math.max(4, Math.round(Math.min(bw, bh) * 0.14f));

        final int maxSamples = 256;
        float[] sx = new float[maxSamples];
        float[] sy = new float[maxSamples];
        float[] sr = new float[maxSamples];
        float[] sg = new float[maxSamples];
        float[] sb = new float[maxSamples];
        int[] sEdge = new int[maxSamples];
        int n = 0;

        int perEdge = 48;
        // Top (0) and Bottom (1)
        int spanX = Math.max(1, (x1 - skipX) - (x0 + skipX));
        for (int i = 0; i < perEdge && n + 2 <= maxSamples; i++) {
            int px = x0 + skipX + Math.round((float) i * spanX / Math.max(1, perEdge - 1));
            int topP = probeOpaqueTowardCenter(grid, px, y0 + insetY, cx, cy, maxProbe);
            if (topP != 0) {
                sx[n] = (px - cx) / halfW;
                sy[n] = ((y0 + insetY) - cy) / halfH;
                sr[n] = (topP >>> 16) & 0xFF;
                sg[n] = (topP >>> 8) & 0xFF;
                sb[n] = topP & 0xFF;
                sEdge[n] = 0;
                n++;
            }
            int botP = probeOpaqueTowardCenter(grid, px, y1 - insetY, cx, cy, maxProbe);
            if (botP != 0) {
                sx[n] = (px - cx) / halfW;
                sy[n] = ((y1 - insetY) - cy) / halfH;
                sr[n] = (botP >>> 16) & 0xFF;
                sg[n] = (botP >>> 8) & 0xFF;
                sb[n] = botP & 0xFF;
                sEdge[n] = 1;
                n++;
            }
        }

        // Left (2) and Right (3)
        int spanY = Math.max(1, (y1 - skipY) - (y0 + skipY));
        for (int i = 0; i < perEdge && n + 2 <= maxSamples; i++) {
            int py = y0 + skipY + Math.round((float) i * spanY / Math.max(1, perEdge - 1));
            int leftP = probeOpaqueTowardCenter(grid, x0 + insetX, py, cx, cy, maxProbe);
            if (leftP != 0) {
                sx[n] = ((x0 + insetX) - cx) / halfW;
                sy[n] = (py - cy) / halfH;
                sr[n] = (leftP >>> 16) & 0xFF;
                sg[n] = (leftP >>> 8) & 0xFF;
                sb[n] = leftP & 0xFF;
                sEdge[n] = 2;
                n++;
            }
            int rightP = probeOpaqueTowardCenter(grid, x1 - insetX, py, cx, cy, maxProbe);
            if (rightP != 0) {
                sx[n] = ((x1 - insetX) - cx) / halfW;
                sy[n] = (py - cy) / halfH;
                sr[n] = (rightP >>> 16) & 0xFF;
                sg[n] = (rightP >>> 8) & 0xFF;
                sb[n] = rightP & 0xFF;
                sEdge[n] = 3;
                n++;
            }
        }

        if (n < 40) return null;

        // Find highest-density color cluster seed (O(n^2) with n <= 200 -> <0.15ms)
        int bestSeed = 0;
        int bestNeighbors = -1;
        final float seedRadiusSq = 45f * 45f;
        for (int i = 0; i < n; i++) {
            int count = 0;
            float ri = sr[i], gi = sg[i], bi = sb[i];
            for (int j = 0; j < n; j++) {
                float dr = sr[j] - ri;
                float dg = sg[j] - gi;
                float db = sb[j] - bi;
                if (dr * dr + dg * dg + db * db <= seedRadiusSq) {
                    count++;
                }
            }
            if (count > bestNeighbors) {
                bestNeighbors = count;
                bestSeed = i;
            }
        }

        if (bestNeighbors < n * 0.35f) {
            return null;
        }

        boolean[] inlier = new boolean[n];
        int inlierCount = 0;
        final float initRadiusSq = 68f * 68f;
        for (int i = 0; i < n; i++) {
            float dr = sr[i] - sr[bestSeed];
            float dg = sg[i] - sg[bestSeed];
            float db = sb[i] - sb[bestSeed];
            if (dr * dr + dg * dg + db * db <= initRadiusSq) {
                inlier[i] = true;
                inlierCount++;
            }
        }
        if (inlierCount < 24) return null;

        float[] planeR = new float[3];
        float[] planeG = new float[3];
        float[] planeB = new float[3];

        // 2-pass IRLS: pass 1 captures smooth gradients wider than initRadius; pass 2 refines cleanly
        for (int pass = 0; pass < 2; pass++) {
            if (!solveColorPlanes(sx, sy, sr, sg, sb, inlier, n, planeR, planeG, planeB)) {
                return null;
            }
            float threshSq = (pass == 0) ? (30f * 30f) : (25f * 25f);
            inlierCount = 0;
            for (int i = 0; i < n; i++) {
                float pr = planeR[0] * sx[i] + planeR[1] * sy[i] + planeR[2];
                float pg = planeG[0] * sx[i] + planeG[1] * sy[i] + planeG[2];
                float pb = planeB[0] * sx[i] + planeB[1] * sy[i] + planeB[2];
                float dr = sr[i] - pr;
                float dg = sg[i] - pg;
                float db = sb[i] - pb;
                boolean ok = (dr * dr + dg * dg + db * db) <= threshSq;
                inlier[i] = ok;
                if (ok) inlierCount++;
            }
            if (inlierCount < n * 0.50f) {
                return null;
            }
        }

        // Final refit on strictly clean inliers
        if (!solveColorPlanes(sx, sy, sr, sg, sb, inlier, n, planeR, planeG, planeB)) {
            return null;
        }

        // Strict verification across overall ratio, edge coverage, and mean residual
        int[] edgeTotal = new int[4];
        int[] edgeInliers = new int[4];
        int finalInliers = 0;
        double errSum = 0.0;
        final float verifyThreshSq = 25f * 25f;

        for (int i = 0; i < n; i++) {
            edgeTotal[sEdge[i]]++;
            float pr = planeR[0] * sx[i] + planeR[1] * sy[i] + planeR[2];
            float pg = planeG[0] * sx[i] + planeG[1] * sy[i] + planeG[2];
            float pb = planeB[0] * sx[i] + planeB[1] * sy[i] + planeB[2];
            float dr = sr[i] - pr;
            float dg = sg[i] - pg;
            float db = sb[i] - pb;
            float d2 = dr * dr + dg * dg + db * db;
            if (d2 <= verifyThreshSq) {
                finalInliers++;
                edgeInliers[sEdge[i]]++;
                errSum += Math.sqrt(d2);
            }
        }

        float inlierRatio = (float) finalInliers / n;
        if (inlierRatio < 0.62f) return null;

        int matchedEdges = 0;
        for (int e = 0; e < 4; e++) {
            if (edgeTotal[e] > 0 && edgeInliers[e] >= edgeTotal[e] * 0.45f) {
                matchedEdges++;
            }
        }
        if (matchedEdges < 3) return null;

        float meanErr = (float) (errSum / Math.max(1, finalInliers));
        if (meanErr > 14.0f) return null;

        // Collapse tiny noise slopes (< 2.5 levels across half-icon) into exact flat solid color
        float gradMagR = (float) Math.hypot(planeR[0], planeR[1]);
        float gradMagG = (float) Math.hypot(planeG[0], planeG[1]);
        float gradMagB = (float) Math.hypot(planeB[0], planeB[1]);
        boolean isGradient = gradMagR >= 2.5f || gradMagG >= 2.5f || gradMagB >= 2.5f;
        if (!isGradient) {
            planeR[0] = planeR[1] = 0f;
            planeG[0] = planeG[1] = 0f;
            planeB[0] = planeB[1] = 0f;
        }

        return new BackgroundField(
                cx, cy, halfW, halfH,
                planeR[0], planeR[1], planeR[2],
                planeG[0], planeG[1], planeG[2],
                planeB[0], planeB[1], planeB[2],
                inlierRatio, meanErr, isGradient);
    }

    private static int probeOpaqueTowardCenter(
            PixelGrid grid, int x, int y, float cx, float cy, int maxProbe) {
        if (x < 0 || x >= grid.width || y < 0 || y >= grid.height) return 0;
        int p = grid.get(x, y);
        if (((p >>> 24) & 0xFF) >= 245) return p;

        float vx = cx - x;
        float vy = cy - y;
        float dist = (float) Math.hypot(vx, vy);
        if (dist < 1e-3f) return 0;
        float dx = vx / dist;
        float dy = vy / dist;
        int steps = Math.min(maxProbe, (int) dist);
        for (int s = 1; s <= steps; s++) {
            int px = Math.round(x + dx * s);
            int py = Math.round(y + dy * s);
            if (px < 0 || px >= grid.width || py < 0 || py >= grid.height) break;
            int cand = grid.get(px, py);
            if (((cand >>> 24) & 0xFF) >= 245) {
                int deepX = Math.max(0, Math.min(grid.width - 1, Math.round(x + dx * (s + 2))));
                int deepY = Math.max(0, Math.min(grid.height - 1, Math.round(y + dy * (s + 2))));
                int deep = grid.get(deepX, deepY);
                return (((deep >>> 24) & 0xFF) >= 245) ? deep : cand;
            }
        }
        return 0;
    }

    /**
     * Solves 3x3 regularized normal equations for linear planes R(x,y), G(x,y), B(x,y)
     * simultaneously over the active inlier subset.
     */
    private static boolean solveColorPlanes(
            float[] sx, float[] sy, float[] sr, float[] sg, float[] sb,
            boolean[] inlier, int n,
            float[] outR, float[] outG, float[] outB) {
        double sXX = 1e-3, sYY = 1e-3, sXY = 0.0, sX = 0.0, sY = 0.0, s1 = 0.0;
        double xrR = 0, yrR = 0, cR = 0;
        double xrG = 0, yrG = 0, cG = 0;
        double xrB = 0, yrB = 0, cB = 0;

        for (int i = 0; i < n; i++) {
            if (!inlier[i]) continue;
            double x = sx[i], y = sy[i];
            sXX += x * x;
            sYY += y * y;
            sXY += x * y;
            sX += x;
            sY += y;
            s1 += 1.0;

            double r = sr[i], g = sg[i], b = sb[i];
            xrR += x * r; yrR += y * r; cR += r;
            xrG += x * g; yrG += y * g; cG += g;
            xrB += x * b; yrB += y * b; cB += b;
        }
        if (s1 < 12.0) return false;

        // Cofactors of symmetric 3x3 matrix [[sXX, sXY, sX], [sXY, sYY, sY], [sX, sY, s1]]
        double c00 = sYY * s1 - sY * sY;
        double c01 = -(sXY * s1 - sY * sX);
        double c02 = sXY * sY - sYY * sX;
        double c11 = sXX * s1 - sX * sX;
        double c12 = -(sXX * sY - sXY * sX);
        double c22 = sXX * sYY - sXY * sXY;

        double det = sXX * c00 + sXY * c01 + sX * c02;
        if (Math.abs(det) < 1e-9) return false;
        double invDet = 1.0 / det;

        outR[0] = (float) ((c00 * xrR + c01 * yrR + c02 * cR) * invDet);
        outR[1] = (float) ((c01 * xrR + c11 * yrR + c12 * cR) * invDet);
        outR[2] = (float) ((c02 * xrR + c12 * yrR + c22 * cR) * invDet);

        outG[0] = (float) ((c00 * xrG + c01 * yrG + c02 * cG) * invDet);
        outG[1] = (float) ((c01 * xrG + c11 * yrG + c12 * cG) * invDet);
        outG[2] = (float) ((c02 * xrG + c12 * yrG + c22 * cG) * invDet);

        outB[0] = (float) ((c00 * xrB + c01 * yrB + c02 * cB) * invDet);
        outB[1] = (float) ((c01 * xrB + c11 * yrB + c12 * cB) * invDet);
        outB[2] = (float) ((c02 * xrB + c12 * yrB + c22 * cB) * invDet);
        return true;
    }

    private static PixelGrid applyRadialExtrapolation(PixelGrid canvas) {
        int outSize = canvas.width;
        float cx = (outSize - 1) * 0.5f;
        float cy = (outSize - 1) * 0.5f;
        int[] srcCopy = canvas.pixels.clone();

        for (int y = 0; y < outSize; y++) {
            int row = y * outSize;
            for (int x = 0; x < outSize; x++) {
                int p = srcCopy[row + x];
                if (((p >>> 24) & 0xFF) >= 245) {
                    continue;
                }
                float vx = cx - x;
                float vy = cy - y;
                float dist = (float) Math.hypot(vx, vy);
                if (dist < 1e-3f) continue;

                float stepX = vx / dist;
                float stepY = vy / dist;
                int maxSteps = (int) Math.ceil(dist);
                int sampled = 0xFFFFFFFF;
                boolean found = false;

                // Coarse 3px stride then 1px refine for fast <4ms execution at 432x432
                int hitS = -1;
                for (int s = 1; s <= maxSteps; s += 3) {
                    int sx = Math.round(x + stepX * s);
                    int sy = Math.round(y + stepY * s);
                    if (sx < 0 || sx >= outSize || sy < 0 || sy >= outSize) break;
                    int candidate = srcCopy[sy * outSize + sx];
                    if (((candidate >>> 24) & 0xFF) >= 240) {
                        hitS = s;
                        break;
                    }
                }
                if (hitS > 0) {
                    int refineStart = Math.max(1, hitS - 2);
                    for (int s = refineStart; s <= hitS; s++) {
                        int sx = Math.round(x + stepX * s);
                        int sy = Math.round(y + stepY * s);
                        if (sx < 0 || sx >= outSize || sy < 0 || sy >= outSize) break;
                        int candidate = srcCopy[sy * outSize + sx];
                        if (((candidate >>> 24) & 0xFF) >= 240) {
                            int deepS = Math.min(maxSteps, s + Math.max(2, outSize / 96));
                            int dx = Math.max(0, Math.min(outSize - 1, Math.round(x + stepX * deepS)));
                            int dy = Math.max(0, Math.min(outSize - 1, Math.round(y + stepY * deepS)));
                            int deep = srcCopy[dy * outSize + dx];
                            sampled = (((deep >>> 24) & 0xFF) >= 245) ? (deep | 0xFF000000) : (candidate | 0xFF000000);
                            found = true;
                            break;
                        }
                    }
                }
                if (found) {
                    // Blend semi-transparent anti-aliased border pixels smoothly over extrapolated color
                    int a = (p >>> 24) & 0xFF;
                    if (a > 0) {
                        canvas.pixels[row + x] = alphaOverOpaque(p, sampled);
                    } else {
                        canvas.pixels[row + x] = sampled;
                    }
                }
            }
        }
        return canvas;
    }

    /**
     * Builds a transparent-background 108dp-equivalent foreground pixel grid with the
     * cropped colored logo scaled to standard AdaptiveIcon foreground proportions.
     */
    public static PixelGrid buildWhitePlateForeground(
            PixelGrid src,
            PixelGrid.Bounds cropBox,
            int outSize,
            float userScale) {
        float scale = Config.clampScale(userScale);
        int cw = cropBox.width();
        int ch = cropBox.height();
        int targetSpan = Math.min(
                Math.round(outSize * 0.72f),
                Math.max(16, Math.round(outSize * WHITE_PLATE_CONTENT_RATIO * scale)));

        int dstW, dstH;
        if (cw >= ch) {
            dstW = targetSpan;
            dstH = Math.max(1, Math.round((float) targetSpan * ch / cw));
        } else {
            dstH = targetSpan;
            dstW = Math.max(1, Math.round((float) targetSpan * cw / ch));
        }

        PixelGrid fg = new PixelGrid(outSize, outSize);
        int offsetX = (outSize - dstW) / 2;
        int offsetY = (outSize - dstH) / 2;
        blitBilinear(src, cropBox, fg, offsetX, offsetY, dstW, dstH);
        return fg;
    }

    /**
     * Flood-fills pure near-white pixels starting strictly from the 4 corner pixels
     * of the blitted region (for FAKE_ADAPTIVE_FULL_BLEED only). Aborts if erased area
     * exceeds 22% of the box so interior logos or silver bodies can never be eaten.
     */
    private static void stripOuterWhiteCorners(PixelGrid canvas, int ox, int oy, int w, int h) {
        int x0 = Math.max(0, ox);
        int y0 = Math.max(0, oy);
        int x1 = Math.min(canvas.width - 1, ox + w - 1);
        int y1 = Math.min(canvas.height - 1, oy + h - 1);
        if (x0 > x1 || y0 > y1) return;

        int bw = x1 - x0 + 1;
        int bh = y1 - y0 + 1;
        int maxErase = (int) (bw * bh * 0.22f);
        boolean[] visited = new boolean[bw * bh];
        int[] qx = new int[bw * bh];
        int[] qy = new int[bw * bh];
        int head = 0, tail = 0;

        int[][] corners = {{x0, y0}, {x1, y0}, {x0, y1}, {x1, y1}};
        for (int[] c : corners) {
            int p = canvas.get(c[0], c[1]);
            if (!IconAnalyzer.isTransparent(p) && IconAnalyzer.isNearWhite(p)) {
                int idx = (c[1] - y0) * bw + (c[0] - x0);
                if (!visited[idx]) {
                    visited[idx] = true;
                    qx[tail] = c[0];
                    qy[tail] = c[1];
                    tail++;
                }
            }
        }

        final int[] dx = {1, -1, 0, 0};
        final int[] dy = {0, 0, 1, -1};
        while (head < tail) {
            if (tail > maxErase) {
                return; // Safety abort: would erase too much, keep original pixels untouched
            }
            int cx = qx[head];
            int cy = qy[head];
            head++;
            for (int d = 0; d < 4; d++) {
                int nx = cx + dx[d];
                int ny = cy + dy[d];
                if (nx < x0 || nx > x1 || ny < y0 || ny > y1) continue;
                int idx = (ny - y0) * bw + (nx - x0);
                if (visited[idx]) continue;
                int np = canvas.get(nx, ny);
                if (!IconAnalyzer.isTransparent(np) && IconAnalyzer.isNearWhite(np)) {
                    visited[idx] = true;
                    qx[tail] = nx;
                    qy[tail] = ny;
                    tail++;
                }
            }
        }

        // Safe: commit cleared corner pixels
        for (int i = 0; i < tail; i++) {
            canvas.set(qx[i], qy[i], 0x00000000);
        }
    }

    private static void blitBilinear(
            PixelGrid src,
            PixelGrid.Bounds srcBox,
            PixelGrid dst,
            int dstX,
            int dstY,
            int dstW,
            int dstH) {
        int sw = srcBox.width();
        int sh = srcBox.height();
        if (sw <= 0 || sh <= 0 || dstW <= 0 || dstH <= 0) return;

        for (int y = 0; y < dstH; y++) {
            int oy = dstY + y;
            if (oy < 0 || oy >= dst.height) continue;
            float fy = (y + 0.5f) * sh / dstH - 0.5f;
            int y0 = Math.max(0, Math.min(sh - 1, (int) Math.floor(fy)));
            int y1 = Math.max(0, Math.min(sh - 1, y0 + 1));
            float wy = Math.max(0f, Math.min(1f, fy - y0));

            for (int x = 0; x < dstW; x++) {
                int ox = dstX + x;
                if (ox < 0 || ox >= dst.width) continue;
                float fx = (x + 0.5f) * sw / dstW - 0.5f;
                int x0 = Math.max(0, Math.min(sw - 1, (int) Math.floor(fx)));
                int x1 = Math.max(0, Math.min(sw - 1, x0 + 1));
                float wx = Math.max(0f, Math.min(1f, fx - x0));

                int c00 = src.get(srcBox.left + x0, srcBox.top + y0);
                int c10 = src.get(srcBox.left + x1, srcBox.top + y0);
                int c01 = src.get(srcBox.left + x0, srcBox.top + y1);
                int c11 = src.get(srcBox.left + x1, srcBox.top + y1);

                dst.set(ox, oy, bilerp(c00, c10, c01, c11, wx, wy));
            }
        }
    }

    private static int bilerp(int c00, int c10, int c01, int c11, float wx, float wy) {
        float w00 = (1f - wx) * (1f - wy);
        float w10 = wx * (1f - wy);
        float w01 = (1f - wx) * wy;
        float w11 = wx * wy;

        int a = Math.round(((c00 >>> 24) & 0xFF) * w00 + ((c10 >>> 24) & 0xFF) * w10
                + ((c01 >>> 24) & 0xFF) * w01 + ((c11 >>> 24) & 0xFF) * w11);
        int r = Math.round(((c00 >>> 16) & 0xFF) * w00 + ((c10 >>> 16) & 0xFF) * w10
                + ((c01 >>> 16) & 0xFF) * w01 + ((c11 >>> 16) & 0xFF) * w11);
        int g = Math.round(((c00 >>> 8) & 0xFF) * w00 + ((c10 >>> 8) & 0xFF) * w10
                + ((c01 >>> 8) & 0xFF) * w01 + ((c11 >>> 8) & 0xFF) * w11);
        int b = Math.round((c00 & 0xFF) * w00 + (c10 & 0xFF) * w10
                + (c01 & 0xFF) * w01 + (c11 & 0xFF) * w11);

        return ((clampByte(a) << 24) | (clampByte(r) << 16) | (clampByte(g) << 8) | clampByte(b));
    }

    private static int colorDistSq(int c1, int c2) {
        int dr = ((c1 >>> 16) & 0xFF) - ((c2 >>> 16) & 0xFF);
        int dg = ((c1 >>> 8) & 0xFF) - ((c2 >>> 8) & 0xFF);
        int db = (c1 & 0xFF) - (c2 & 0xFF);
        return dr * dr + dg * dg + db * db;
    }

    private static int lerpOpaque(int c0, int c1, float t) {
        float inv = 1f - t;
        int r = clampByte(Math.round(((c0 >>> 16) & 0xFF) * inv + ((c1 >>> 16) & 0xFF) * t));
        int g = clampByte(Math.round(((c0 >>> 8) & 0xFF) * inv + ((c1 >>> 8) & 0xFF) * t));
        int b = clampByte(Math.round((c0 & 0xFF) * inv + (c1 & 0xFF) * t));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int alphaOverOpaque(int fg, int bg) {
        int a = (fg >>> 24) & 0xFF;
        int inv = 255 - a;
        int r = (((fg >>> 16) & 0xFF) * a + ((bg >>> 16) & 0xFF) * inv) / 255;
        int g = (((fg >>> 8) & 0xFF) * a + ((bg >>> 8) & 0xFF) * inv) / 255;
        int b = ((fg & 0xFF) * a + (bg & 0xFF) * inv) / 255;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int clampByte(int v) {
        return v < 0 ? 0 : (Math.min(v, 255));
    }
}
