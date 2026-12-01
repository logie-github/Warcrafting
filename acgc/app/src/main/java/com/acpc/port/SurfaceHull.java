package com.acpc.port;

import java.util.Arrays;

/**
 * High quality shape from four orthographic silhouettes.  Each silhouette becomes a soft coverage image; the
 * volume is the intersection of the four (their minimum).  The surface is extracted with naive surface nets at
 * sub-voxel accuracy, then smoothed with Taubin passes that are projected back onto the silhouettes after every
 * step, so it gets smooth without losing the outline of any view.  Triangles are textured from the view that faces
 * them best.  Higher resolutions take real time (tens of seconds to minutes) and give a visibly better mesh.
 */
public final class SurfaceHull {
    private SurfaceHull() {}

    public interface Progress {
        /** @return false to cancel */
        boolean update(String stage, float fraction);
        /** Live preview: model-space positions (indexed mesh when triangles != null, otherwise a point cloud), optional RGB colours. */
        default void mesh(String stage, float[] positions, int[] triangles, float[] colors) { }
    }

    public static final class CancelledException extends RuntimeException { CancelledException() { super("Cancelled"); } }

    public static final class Result {
        public final float[] positions, normals, uv, colors;   // colors: RGBA per vertex (linear), white where the atlas is used
        public final int[] triangles;
        /** shared-vertex version for previews: positions, triangle indices and one linear RGB colour per vertex */
        public float[] previewPositions, previewColors; public int[] previewTriangles;
        Result(float[] p, float[] n, float[] uv, float[] c, int[] t) { positions = p; normals = n; this.uv = uv; colors = c; triangles = t; }
    }

    private static final int FRONT = 0, RIGHT = 1, BACK = 2, LEFT = 3;
    /** UV of the white 4x4 block the caller paints at the bottom right of the 2048 atlas */
    public static final float WHITE_TEXEL = 2046f / 2048f;

    /** Soft coverage of a mask: 1 inside, 0 outside, blurred so the 0.5 contour is smooth at sub-pixel accuracy. */
    private static final class Cover {
        final int w, h; final float[] a;
        Cover(VisualHull.Mask m) {
            w = m.width; h = m.height; float[] c = new float[w * h];
            for (int i = 0; i < c.length; i++) c[i] = m.foreground[i] ? 1f : 0f;
            float[] t = new float[c.length];
            for (int pass = 0; pass < 3; pass++) { box(c, t, w, h, true); box(t, c, w, h, false); }
            a = c;
        }
        private static void box(float[] src, float[] dst, int w, int h, boolean horizontal) {
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                float s = 0;
                for (int d = -1; d <= 1; d++) {
                    int xx = horizontal ? Math.max(0, Math.min(w - 1, x + d)) : x, yy = horizontal ? y : Math.max(0, Math.min(h - 1, y + d));
                    s += src[yy * w + xx];
                }
                dst[y * w + x] = s * (1f / 3f);
            }
        }
        float at(float u, float v) {
            if (u < 0 || u > 1 || v < 0 || v > 1) return 0f;
            float x = u * w - .5f, y = v * h - .5f;
            int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
            float fx = x - x0, fy = y - y0;
            int x1 = Math.min(w - 1, x0 + 1), y1 = Math.min(h - 1, y0 + 1); x0 = Math.max(0, x0); y0 = Math.max(0, y0);
            float top = a[y0 * w + x0] * (1 - fx) + a[y0 * w + x1] * fx, bot = a[y1 * w + x0] * (1 - fx) + a[y1 * w + x1] * fx;
            return top * (1 - fy) + bot * fy;
        }
    }

    /** Row-wise cross-section prior: each horizontal slice of the hull is a set of rectangles (spans from the front/back
     *  views times spans from the side views).  Replacing each rectangle by a superellipse removes the boxy look while
     *  keeping every row's width and depth, so all four outlines stay exact. */
    private static final class Rounding {
        final int rows; final float[][] cx, cz, rx, rz; final float p;
        Rounding(Cover[] c, int n, float p) {
            rows = n + 1; this.p = p; cx = new float[rows][]; cz = new float[rows][]; rx = new float[rows][]; rz = new float[rows][];
            for (int j = 0; j < rows; j++) {
                float v = Math.min(.999f, j / (float) n);
                float[] fx = spans(c[FRONT], v, false), bx = spans(c[BACK], v, true);   // x spans (BACK is mirrored)
                float[] rzs = spans(c[RIGHT], v, true), lzs = spans(c[LEFT], v, false); // z spans (RIGHT is mirrored)
                float[] sx = intersect(fx, bx), sz = intersect(rzs, lzs);
                int cnt = (sx.length / 2) * (sz.length / 2);
                cx[j] = new float[cnt]; cz[j] = new float[cnt]; rx[j] = new float[cnt]; rz[j] = new float[cnt];
                int k = 0;
                for (int a = 0; a < sx.length; a += 2) for (int b = 0; b < sz.length; b += 2) {
                    float rxv = Math.max(1e-4f, (sx[a + 1] - sx[a]) * .5f), rzv = Math.max(1e-4f, (sz[b + 1] - sz[b]) * .5f);
                    // a narrow limb cannot be much deeper than it is wide (the side views only show the torso's depth)
                    rzv = Math.min(rzv, rxv * 1.2f);
                    cx[j][k] = (sx[a] + sx[a + 1]) * .5f; rx[j][k] = rxv;
                    cz[j][k] = (sz[b] + sz[b + 1]) * .5f; rz[j][k] = rzv; k++;
                }
            }
        }
        /** foreground spans of a row in the view's u coordinate; mirrored flips them to the model axis */
        private static float[] spans(Cover c, float v, boolean mirrored) {
            int y = Math.min(c.h - 1, Math.max(0, (int) (v * c.h)));
            float[] tmp = new float[64]; int cnt = 0; boolean in = false; float start = 0;
            for (int x = 0; x <= c.w; x++) {
                boolean fg = x < c.w && c.a[y * c.w + x] > .5f;
                if (fg && !in) { in = true; start = x / (float) c.w; }
                if (!fg && in) { in = false; if (cnt + 2 <= tmp.length && (x / (float) c.w - start) > 1.5f / c.w) { tmp[cnt++] = start; tmp[cnt++] = x / (float) c.w; } }
            }
            float[] out = Arrays.copyOf(tmp, cnt);
            if (mirrored) { float[] m = new float[cnt]; for (int i = 0; i < cnt; i += 2) { m[cnt - 2 - i] = 1 - out[i + 1]; m[cnt - 1 - i] = 1 - out[i]; } out = m; }
            return out;
        }
        private static float[] intersect(float[] a, float[] b) {
            float[] out = new float[Math.max(2, a.length + b.length)]; int n = 0;
            for (int i = 0; i < a.length; i += 2) for (int j = 0; j < b.length; j += 2) {
                float lo = Math.max(a[i], b[j]), hi = Math.min(a[i + 1], b[j + 1]);
                if (hi > lo && n + 2 <= out.length) { out[n++] = lo; out[n++] = hi; }
            }
            return Arrays.copyOf(out, n);
        }
        float at(float fx, float fz, int row) {
            row = Math.max(0, Math.min(rows - 1, row));
            float best = -1f;
            for (int k = 0; k < cx[row].length; k++) {
                float ux = Math.abs(fx - cx[row][k]) / rx[row][k], uz = Math.abs(fz - cz[row][k]) / rz[row][k];
                float r = 1f - (float) Math.cbrt(ux * ux * ux + uz * uz * uz);
                if (r > best) best = r;
            }
            return best;
        }
    }

    private static final class Field {
        final Cover[] c; final int n; final Rounding round; final float roundness;
        Field(Cover[] c, int n, Rounding round, float roundness) { this.c = c; this.n = n; this.round = round; this.roundness = roundness; }
        /** grid coordinates: x, y (down), z in [0, n] */
        float at(float gx, float gy, float gz) {
            float fx = gx / n, fy = 1f - gy / n, fz = gz / n, v = 1f - fy;
            float a = c[FRONT].at(fx, v), b = c[RIGHT].at(1 - fz, v), d = c[BACK].at(1 - fx, v), e = c[LEFT].at(fz, v);
            float sil = Math.min(Math.min(a, b), Math.min(d, e)) - .5f;
            if (round == null) return sil;
            float r = round.at(fx, fz, Math.round(gy)) ;
            return Math.min(sil, .5f * (r + roundness));
        }
    }

    private static void step(Progress p, String stage, float f) { if (p != null && !p.update(stage, f)) throw new CancelledException(); }

    /** Open addressing map from cell index to vertex index. */
    private static final class CellMap {
        long[] keys; int[] vals; int size, mask;
        CellMap(int cap) { int c = 1; while (c < cap * 2) c <<= 1; keys = new long[c]; vals = new int[c]; Arrays.fill(keys, -1L); mask = c - 1; }
        void put(long k, int v) {
            if (size * 2 > keys.length) grow();
            int i = (int) ((k * 0x9E3779B97F4A7C15L) >>> 40) & mask;
            while (keys[i] != -1L && keys[i] != k) i = (i + 1) & mask;
            if (keys[i] == -1L) size++;
            keys[i] = k; vals[i] = v;
        }
        int get(long k) {
            int i = (int) ((k * 0x9E3779B97F4A7C15L) >>> 40) & mask;
            while (keys[i] != -1L) { if (keys[i] == k) return vals[i]; i = (i + 1) & mask; }
            return -1;
        }
        private void grow() {
            long[] ok = keys; int[] ov = vals; keys = new long[ok.length * 2]; vals = new int[ok.length * 2]; Arrays.fill(keys, -1L); mask = keys.length - 1; size = 0;
            for (int i = 0; i < ok.length; i++) if (ok[i] != -1L) put(ok[i], ov[i]);
        }
    }

    private static final class Buf { float[] a = new float[1 << 16]; int n; void add(float x, float y, float z) { if (n + 3 > a.length) a = Arrays.copyOf(a, a.length * 2); a[n++] = x; a[n++] = y; a[n++] = z; } }
    private static final class IBuf { int[] a = new int[1 << 16]; int n; void add(int x, int y, int z) { if (n + 3 > a.length) a = Arrays.copyOf(a, a.length * 2); a[n++] = x; a[n++] = y; a[n++] = z; } }

    /**
     * @param views aligned masks (front, right, back, left), same scale, upright
     * @param resolution grid cells along each axis, 32..320
     * @param smoothing Taubin iteration pairs (0..60)
     */
    public static Result build(VisualHull.Mask[] views, int resolution, int smoothing, Progress progress) {
        return build(views, resolution, smoothing, .16f, progress);
    }

    /** @param roundness 0 = plain silhouette intersection; about .1-.3 rounds the cross-sections (bigger keeps more of the box) */
    public static Result build(VisualHull.Mask[] views, int resolution, int smoothing, float roundness, Progress progress) {
        if (views == null || views.length != 4) throw new IllegalArgumentException("Four silhouette slots are required");
        for (VisualHull.Mask m : views) if (m == null) throw new IllegalArgumentException("Front, right, back and left silhouettes are required");
        if (resolution < 32 || resolution > 320) throw new IllegalArgumentException("Resolution must be between 32 and 320");
        final int n = resolution, s = n + 1;
        step(progress, "Preparing silhouettes", 0f);
        Cover[] cover = new Cover[4];
        for (int i = 0; i < 4; i++) { cover[i] = new Cover(views[i]); step(progress, "Preparing silhouettes", .05f * (i + 1) / 4f); }
        Rounding round = roundness > 0 ? new Rounding(cover, n, 2.6f) : null;
        Field field = new Field(cover, n, round, roundness);
        final float scaleX = ((float) views[FRONT].width / views[FRONT].height + (float) views[BACK].width / views[BACK].height) * .5f;
        final float scaleZ = ((float) views[RIGHT].width / views[RIGHT].height + (float) views[LEFT].width / views[LEFT].height) * .5f;
        // ---- field on the grid corners, sign bits, cell vertices ----
        java.util.BitSet inside = new java.util.BitSet(s * s * s);
        float[] prev = new float[s * s], cur = new float[s * s];
        Buf pos = new Buf(); CellMap cells = new CellMap(1 << 16);
        int vcount = 0;
        for (int k = 0; k <= n; k++) {
            for (int j = 0; j <= n; j++) for (int i = 0; i <= n; i++) {
                float f = field.at(i, j, k); cur[j * s + i] = f; if (f > 0) inside.set((k * s + j) * s + i);
            }
            if (k >= 1) {
                int z = k - 1;
                for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
                    float c000 = prev[y * s + x], c100 = prev[y * s + x + 1], c010 = prev[(y + 1) * s + x], c110 = prev[(y + 1) * s + x + 1];
                    float c001 = cur[y * s + x], c101 = cur[y * s + x + 1], c011 = cur[(y + 1) * s + x], c111 = cur[(y + 1) * s + x + 1];
                    int mask = (c000 > 0 ? 1 : 0) | (c100 > 0 ? 2 : 0) | (c010 > 0 ? 4 : 0) | (c110 > 0 ? 8 : 0) | (c001 > 0 ? 16 : 0) | (c101 > 0 ? 32 : 0) | (c011 > 0 ? 64 : 0) | (c111 > 0 ? 128 : 0);
                    if (mask == 0 || mask == 255) continue;
                    float[] cv = {c000, c100, c010, c110, c001, c101, c011, c111};
                    float sx = 0, sy = 0, sz = 0; int cnt = 0;
                    // 12 cube edges as pairs of corner bits (corner index = x + 2y + 4z)
                    int[][] edges = {{0, 1}, {2, 3}, {4, 5}, {6, 7}, {0, 2}, {1, 3}, {4, 6}, {5, 7}, {0, 4}, {1, 5}, {2, 6}, {3, 7}};
                    for (int[] e : edges) {
                        float fa = cv[e[0]], fb = cv[e[1]];
                        if ((fa > 0) == (fb > 0)) continue;
                        float t = fa / (fa - fb);
                        float ax = e[0] & 1, ay = (e[0] >> 1) & 1, az = (e[0] >> 2) & 1, bx = e[1] & 1, by = (e[1] >> 1) & 1, bz = (e[1] >> 2) & 1;
                        sx += ax + (bx - ax) * t; sy += ay + (by - ay) * t; sz += az + (bz - az) * t; cnt++;
                    }
                    pos.add(x + sx / cnt, y + sy / cnt, z + sz / cnt);
                    cells.put(((long) z * n + y) * n + x, vcount++);
                }
            }
            float[] t = prev; prev = cur; cur = t;
            if ((k & 7) == 0) step(progress, "Carving the volume", .05f + .35f * k / n);
            if (progress != null && (k == n / 4 || k == n / 2 || k == (3 * n) / 4)) progress.mesh("Carving the volume", toModel(Arrays.copyOf(pos.a, pos.n), n, scaleX, scaleZ), null, null);
        }
        if (vcount == 0) throw new IllegalArgumentException("The four silhouettes do not overlap; align the images and try again");
        // ---- quads ----
        step(progress, "Building the surface", .40f);
        IBuf tri = new IBuf();
        int[][] ox = {{0, 0, 0, 0}, {0, 0, 0, 0}}; // placeholder to keep arrays small
        for (int k = 0; k <= n; k++) {
            for (int j = 0; j <= n; j++) for (int i = 0; i <= n; i++) {
                boolean a = inside.get((k * s + j) * s + i);
                // edge along +x
                if (i < n && j >= 1 && j <= n - 1 && k >= 1 && k <= n - 1 && a != inside.get((k * s + j) * s + i + 1))
                    quad(cells, pos, tri, n, new int[][]{{i, j - 1, k - 1}, {i, j, k - 1}, {i, j, k}, {i, j - 1, k}}, a ? 1 : -1, 0);
                if (j < n && i >= 1 && i <= n - 1 && k >= 1 && k <= n - 1 && a != inside.get((k * s + j + 1) * s + i))
                    quad(cells, pos, tri, n, new int[][]{{i - 1, j, k - 1}, {i, j, k - 1}, {i, j, k}, {i - 1, j, k}}, a ? 1 : -1, 1);
                if (k < n && i >= 1 && i <= n - 1 && j >= 1 && j <= n - 1 && a != inside.get(((k + 1) * s + j) * s + i))
                    quad(cells, pos, tri, n, new int[][]{{i - 1, j - 1, k}, {i, j - 1, k}, {i, j, k}, {i - 1, j, k}}, a ? 1 : -1, 2);
            }
            if ((k & 7) == 0) step(progress, "Building the surface", .40f + .15f * k / n);
        }
        float[] p = Arrays.copyOf(pos.a, pos.n);
        int[] t = Arrays.copyOf(tri.a, tri.n);
        if (t.length > 3_000_000) throw new IllegalArgumentException("Surface is too complex for this quality. Use a cleaner background or a lower quality.");
        if (progress != null) progress.mesh("Building the surface", toModel(Arrays.copyOf(pos.a, pos.n), n, scaleX, scaleZ), t, null);
        // ---- constrained Taubin smoothing ----
        int vc = p.length / 3;
        int[] start = new int[vc + 1]; for (int i = 0; i < t.length; i++) start[t[i] + 1] += 2;
        for (int i = 0; i < vc; i++) start[i + 1] += start[i];
        int[] fill = Arrays.copyOf(start, vc), nb = new int[start[vc]];
        for (int i = 0; i < t.length; i += 3) for (int c = 0; c < 3; c++) { int v = t[i + c]; nb[fill[v]++] = t[i + (c + 1) % 3]; nb[fill[v]++] = t[i + (c + 2) % 3]; }
        float[] q = new float[p.length];
        float[] lam = {.55f, -.58f};
        for (int it = 0; it < smoothing * 2; it++) {
            float l = lam[it & 1];
            for (int v = 0; v < vc; v++) {
                int a = start[v], b = start[v + 1]; if (a == b) { q[v * 3] = p[v * 3]; q[v * 3 + 1] = p[v * 3 + 1]; q[v * 3 + 2] = p[v * 3 + 2]; continue; }
                float mx = 0, my = 0, mz = 0;
                for (int e = a; e < b; e++) { int u = nb[e] * 3; mx += p[u]; my += p[u + 1]; mz += p[u + 2]; }
                float inv = 1f / (b - a);
                q[v * 3] = p[v * 3] + l * (mx * inv - p[v * 3]); q[v * 3 + 1] = p[v * 3 + 1] + l * (my * inv - p[v * 3 + 1]); q[v * 3 + 2] = p[v * 3 + 2] + l * (mz * inv - p[v * 3 + 2]);
            }
            float[] sw = p; p = q; q = sw;
            if ((it & 1) == 0) project(field, p, vc);
            if ((it & 3) == 0) step(progress, "Smoothing without losing the outline", .55f + .30f * it / Math.max(1, smoothing * 2));
            if (progress != null && smoothing > 0 && (it + 1) % Math.max(2, (smoothing * 2) / 4) == 0 && it + 1 < smoothing * 2) progress.mesh("Smoothing without losing the outline", toModel(p.clone(), n, scaleX, scaleZ), t, null);
        }
        project(field, p, vc);
        // ---- model coordinates, normals, per-triangle texture projection ----
        step(progress, "Projecting the photos", .88f);
        float[] mp = new float[p.length];
        for (int v = 0; v < vc; v++) { mp[v * 3] = (p[v * 3] / n - .5f) * scaleX; mp[v * 3 + 1] = 1f - p[v * 3 + 1] / n; mp[v * 3 + 2] = (p[v * 3 + 2] / n - .5f) * scaleZ; }
        // the grid's y axis points down, so make sure the triangles wind counter-clockwise seen from outside
        double volume = 0;
        for (int i = 0; i < t.length; i += 3) {
            int a = t[i] * 3, b = t[i + 1] * 3, c = t[i + 2] * 3;
            volume += mp[a] * (mp[b + 1] * mp[c + 2] - mp[b + 2] * mp[c + 1]) - mp[a + 1] * (mp[b] * mp[c + 2] - mp[b + 2] * mp[c]) + mp[a + 2] * (mp[b] * mp[c + 1] - mp[b + 1] * mp[c]);
        }
        if (volume < 0) for (int i = 0; i < t.length; i += 3) { int tmp = t[i + 1]; t[i + 1] = t[i + 2]; t[i + 2] = tmp; }
        float[] vn = new float[mp.length];
        for (int i = 0; i < t.length; i += 3) {
            int a = t[i] * 3, b = t[i + 1] * 3, c = t[i + 2] * 3;
            float ux = mp[b] - mp[a], uy = mp[b + 1] - mp[a + 1], uz = mp[b + 2] - mp[a + 2], wx = mp[c] - mp[a], wy = mp[c + 1] - mp[a + 1], wz = mp[c + 2] - mp[a + 2];
            float nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
            for (int k : new int[]{a, b, c}) { vn[k] += nx; vn[k + 1] += ny; vn[k + 2] += nz; }
        }
        for (int i = 0; i < vn.length; i += 3) { float m = (float) Math.sqrt(vn[i] * vn[i] + vn[i + 1] * vn[i + 1] + vn[i + 2] * vn[i + 2]); if (m > 1e-12f) { vn[i] /= m; vn[i + 1] /= m; vn[i + 2] /= m; } else vn[i + 1] = 1; }
        int tc = t.length / 3;
        // ---- which view really sees each triangle (depth maps), vertex colours for the rest ----
        step(progress, "Checking what each photo can see", .90f);
        final int ds = 512;
        float[][] depth = new float[4][ds * ds];
        for (float[] d : depth) Arrays.fill(d, -1e9f);
        for (int v = 0; v < 4; v++) for (int f = 0; f < tc; f++) rasterDepth(mp, t, f, v, scaleX, scaleZ, ds, depth[v]);
        int[] viewOf = new int[tc]; boolean[] seen = new boolean[tc];
        // ---- relief from the photos: darker than the surroundings sinks in, lighter stands out (folds, creases, edges) ----
        step(progress, "Adding relief from shading", .895f);
        float[][] lum = new float[4][];
        for (int v = 0; v < 4; v++) lum[v] = relief(views[v]);
        float[] push = new float[vc]; int[] pcnt = new int[vc];
        for (int f = 0; f < tc; f++) {
            if (!seen[f]) continue;
            for (int k = 0; k < 3; k++) {
                int vid = t[f * 3 + k], vi = vid * 3;
                int vv = viewOf[f]; float u = Math.max(0f, Math.min(.999f, uOf(vv, mp[vi], mp[vi + 2], scaleX, scaleZ))), y = Math.max(0f, Math.min(.999f, 1 - mp[vi + 1]));
                push[vid] += lum[vv][(int) (y * views[vv].height) * views[vv].width + (int) (u * views[vv].width)]; pcnt[vid]++;
            }
        }
        float amp = .0055f;
        for (int v = 0; v < vc; v++) if (pcnt[v] > 0) { float d = amp * push[v] / pcnt[v]; mp[v * 3] += vn[v * 3] * d; mp[v * 3 + 1] += vn[v * 3 + 1] * d; mp[v * 3 + 2] += vn[v * 3 + 2] * d; }
        float[] oc = new float[tc * 12];
        final float eps = .02f;
        for (int f = 0; f < tc; f++) {
            int a = t[f * 3] * 3, b = t[f * 3 + 1] * 3, c = t[f * 3 + 2] * 3;
            float nx = vn[a] + vn[b] + vn[c], ny = vn[a + 1] + vn[b + 1] + vn[c + 1], nz = vn[a + 2] + vn[b + 2] + vn[c + 2];
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz); if (len > 1e-9f) { nx /= len; ny /= len; nz /= len; }
            int best = -1; float bestAlign = .15f;
            for (int v = 0; v < 4; v++) {
                float align = v == FRONT ? nz : v == BACK ? -nz : v == RIGHT ? -nx : nx;
                if (align <= bestAlign) continue;
                if (!visible(mp, a, b, c, v, scaleX, scaleZ, ds, depth[v], eps)) continue;
                best = v; bestAlign = align;
            }
            if (best >= 0) { viewOf[f] = best; seen[f] = true; }
            else { float az = Math.abs(nz), ax = Math.abs(nx); viewOf[f] = az >= ax ? (nz >= 0 ? FRONT : BACK) : (nx < 0 ? RIGHT : LEFT); }
            if ((f & 0xffff) == 0) step(progress, "Checking what each photo can see", .90f + .04f * f / tc);
        }
        // colours of vertices touched by seen triangles
        float[] vcol = new float[vc * 3]; int[] vcnt = new int[vc];
        for (int f = 0; f < tc; f++) {
            if (!seen[f]) continue;
            for (int k = 0; k < 3; k++) {
                int vi = t[f * 3 + k] * 3, vid = t[f * 3 + k];
                int col = viewColor(views, viewOf[f], mp[vi], mp[vi + 1], mp[vi + 2], scaleX, scaleZ);
                vcol[vid * 3] += lin((col >>> 16) & 255); vcol[vid * 3 + 1] += lin((col >>> 8) & 255); vcol[vid * 3 + 2] += lin(col & 255); vcnt[vid]++;
            }
        }
        boolean[] have = new boolean[vc];
        for (int i = 0; i < vc; i++) if (vcnt[i] > 0) { vcol[i * 3] /= vcnt[i]; vcol[i * 3 + 1] /= vcnt[i]; vcol[i * 3 + 2] /= vcnt[i]; have[i] = true; }
        for (int pass = 0; pass < 200; pass++) {          // spread colours into the parts no photo sees
            boolean any = false; boolean[] nh = have.clone(); float[] nc = vcol.clone();
            for (int v = 0; v < vc; v++) {
                if (have[v]) continue;
                float r = 0, g = 0, bl = 0; int n2 = 0;
                for (int e = start[v]; e < start[v + 1]; e++) { int u = nb[e]; if (have[u]) { r += vcol[u * 3]; g += vcol[u * 3 + 1]; bl += vcol[u * 3 + 2]; n2++; } }
                if (n2 > 0) { nc[v * 3] = r / n2; nc[v * 3 + 1] = g / n2; nc[v * 3 + 2] = bl / n2; nh[v] = true; any = true; }
            }
            have = nh; vcol = nc; if (!any) break;
        }
        float[] op = new float[tc * 9], on = new float[tc * 9], ouv = new float[tc * 6]; int[] ot = new int[tc * 3];
        for (int f = 0; f < tc; f++) {
            int[] idx = {t[f * 3], t[f * 3 + 1], t[f * 3 + 2]}; int view = viewOf[f];
            for (int k = 0; k < 3; k++) {
                int vid = idx[k], vi = vid * 3, o = f * 3 + k;
                op[o * 3] = mp[vi]; op[o * 3 + 1] = mp[vi + 1]; op[o * 3 + 2] = mp[vi + 2];
                on[o * 3] = vn[vi]; on[o * 3 + 1] = vn[vi + 1]; on[o * 3 + 2] = vn[vi + 2];
                if (seen[f]) {
                    float fx = mp[vi] / scaleX + .5f, fz = mp[vi + 2] / scaleZ + .5f, fy = mp[vi + 1];
                    float u = view == FRONT ? fx : view == BACK ? 1 - fx : view == RIGHT ? 1 - fz : fz;
                    u = Math.max(0f, Math.min(1f, u)); float vv = Math.max(0f, Math.min(1f, 1 - fy));
                    ouv[o * 2] = (view % 2 + .001f + .998f * u) * .5f; ouv[o * 2 + 1] = (view / 2 + .001f + .998f * vv) * .5f;
                    oc[o * 4] = 1; oc[o * 4 + 1] = 1; oc[o * 4 + 2] = 1; oc[o * 4 + 3] = 1;
                } else {
                    ouv[o * 2] = WHITE_TEXEL; ouv[o * 2 + 1] = WHITE_TEXEL;   // white block painted into the atlas corner
                    oc[o * 4] = vcol[vid * 3]; oc[o * 4 + 1] = vcol[vid * 3 + 1]; oc[o * 4 + 2] = vcol[vid * 3 + 2]; oc[o * 4 + 3] = 1;
                }
                ot[o] = o;
            }
        }
        Result result = new Result(op, on, ouv, oc, ot);
        result.previewPositions = mp; result.previewTriangles = t;
        float[] pc = new float[vc * 3];
        for (int i = 0; i < vc * 3; i++) pc[i] = vcol[i];
        result.previewColors = pc;
        if (progress != null) progress.mesh("Finished", mp, t, pc);
        step(progress, "Done", 1f);
        return result;
    }

    private static float lin(int v) { float s = v / 255f; return s <= .04045f ? s / 12.92f : (float) Math.pow((s + .055f) / 1.055f, 2.4); }

    private static float depthOf(int view, float x, float z) { return view == FRONT ? z : view == BACK ? -z : view == RIGHT ? -x : x; }
    private static float uOf(int view, float x, float z, float scaleX, float scaleZ) {
        float fx = x / scaleX + .5f, fz = z / scaleZ + .5f;
        return view == FRONT ? fx : view == BACK ? 1 - fx : view == RIGHT ? 1 - fz : fz;
    }

    private static int viewColor(VisualHull.Mask[] views, int view, float x, float y, float z, float scaleX, float scaleZ) {
        float u = uOf(view, x, z, scaleX, scaleZ);
        return views[view].color(Math.max(0f, Math.min(.999f, u)), Math.max(0f, Math.min(.999f, 1 - y)));
    }

    private static void rasterDepth(float[] mp, int[] t, int f, int view, float scaleX, float scaleZ, int size, float[] depth) {
        float[] xs = new float[3], ys = new float[3], zs = new float[3];
        for (int k = 0; k < 3; k++) {
            int vi = t[f * 3 + k] * 3;
            xs[k] = uOf(view, mp[vi], mp[vi + 2], scaleX, scaleZ) * size; ys[k] = (1 - mp[vi + 1]) * size; zs[k] = depthOf(view, mp[vi], mp[vi + 2]);
        }
        int x0 = Math.max(0, (int) Math.floor(Math.min(xs[0], Math.min(xs[1], xs[2])))), x1 = Math.min(size - 1, (int) Math.ceil(Math.max(xs[0], Math.max(xs[1], xs[2]))));
        int y0 = Math.max(0, (int) Math.floor(Math.min(ys[0], Math.min(ys[1], ys[2])))), y1 = Math.min(size - 1, (int) Math.ceil(Math.max(ys[0], Math.max(ys[1], ys[2]))));
        float d = (ys[1] - ys[2]) * (xs[0] - xs[2]) + (xs[2] - xs[1]) * (ys[0] - ys[2]);
        if (Math.abs(d) < 1e-9f) return;
        for (int y = y0; y <= y1; y++) for (int x = x0; x <= x1; x++) {
            float px = x + .5f, py = y + .5f;
            float w0 = ((ys[1] - ys[2]) * (px - xs[2]) + (xs[2] - xs[1]) * (py - ys[2])) / d, w1 = ((ys[2] - ys[0]) * (px - xs[2]) + (xs[0] - xs[2]) * (py - ys[2])) / d, w2 = 1 - w0 - w1;
            if (w0 < -.02f || w1 < -.02f || w2 < -.02f) continue;
            float z = w0 * zs[0] + w1 * zs[1] + w2 * zs[2];
            if (z > depth[y * size + x]) depth[y * size + x] = z;
        }
    }

    private static boolean visible(float[] mp, int a, int b, int c, int view, float scaleX, float scaleZ, int size, float[] depth, float eps) {
        int[] ids = {a, b, c};
        float cx = 0, cy = 0, cz = 0;
        for (int vi : ids) { cx += mp[vi] / 3; cy += mp[vi + 1] / 3; cz += mp[vi + 2] / 3; }
        float[][] pts = {{mp[a], mp[a + 1], mp[a + 2]}, {mp[b], mp[b + 1], mp[b + 2]}, {mp[c], mp[c + 1], mp[c + 2]}, {cx, cy, cz}};
        int ok = 0;
        for (float[] q : pts) {
            int x = (int) (uOf(view, q[0], q[2], scaleX, scaleZ) * size), y = (int) ((1 - q[1]) * size);
            if (x < 0 || y < 0 || x >= size || y >= size) continue;
            // a point is seen when nothing nearer to the camera covers its pixel (look at the pixel and its neighbours)
            float near = depth[y * size + x];
            for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) { int xx = x + dx, yy = y + dy; if (xx >= 0 && yy >= 0 && xx < size && yy < size) near = Math.max(near, depth[yy * size + xx] - (dx == 0 && dy == 0 ? 0 : eps * .5f)); }
            if (depthOf(view, q[0], q[2]) >= near - eps) ok++;
        }
        return ok >= 2;
    }

    /** grid coordinates (y down) to the model coordinates used everywhere else (y up, aspect-scaled) */
    private static float[] toModel(float[] g, int n, float scaleX, float scaleZ) {
        float[] m = new float[g.length];
        for (int i = 0; i + 2 < g.length; i += 3) { m[i] = (g[i] / n - .5f) * scaleX; m[i + 1] = 1f - g[i + 1] / n; m[i + 2] = (g[i + 2] / n - .5f) * scaleZ; }
        return m;
    }

    /** High-pass luminance in [-1, 1]: how much darker or lighter each pixel is than its neighbourhood. */
    private static float[] relief(VisualHull.Mask m) {
        int w = m.width, h = m.height; float[] l = new float[w * h];
        if (m.colors == null) return l;
        for (int i = 0; i < l.length; i++) { int c = m.colors[i]; l[i] = (.3f * ((c >> 16) & 255) + .59f * ((c >> 8) & 255) + .11f * (c & 255)) / 255f; }
        float[] a = l.clone(), b = new float[l.length]; int r = Math.max(2, w / 90);
        for (int pass = 0; pass < 2; pass++) { blur(a, b, w, h, r, true); blur(b, a, w, h, r, false); }
        float[] out = new float[l.length];
        for (int i = 0; i < out.length; i++) out[i] = m.foreground[i] ? Math.max(-1f, Math.min(1f, (l[i] - a[i]) * 4f)) : 0f;
        return out;
    }
    private static void blur(float[] src, float[] dst, int w, int h, int r, boolean horizontal) {
        for (int y = 0; y < h; y++) {
            float sum = 0; int n = 0;
            for (int x = 0; x < w + r; x++) {
                if (horizontal) {
                    if (x < w) { sum += src[y * w + x]; n++; } if (x - 2 * r - 1 >= 0 && x - 2 * r - 1 < w) { sum -= src[y * w + x - 2 * r - 1]; n--; }
                    int c = x - r; if (c >= 0 && c < w) dst[y * w + c] = sum / Math.max(1, n);
                }
            }
        }
        if (!horizontal) {
            for (int x = 0; x < w; x++) {
                float sum = 0; int n = 0;
                for (int y = 0; y < h + r; y++) {
                    if (y < h) { sum += src[y * w + x]; n++; } if (y - 2 * r - 1 >= 0 && y - 2 * r - 1 < h) { sum -= src[(y - 2 * r - 1) * w + x]; n--; }
                    int c = y - r; if (c >= 0 && c < h) dst[c * w + x] = sum / Math.max(1, n);
                }
            }
        }
    }

    private static void quad(CellMap cells, Buf pos, IBuf tri, int n, int[][] c, int sign, int axis) {
        int[] v = new int[4];
        for (int i = 0; i < 4; i++) { v[i] = cells.get(((long) c[i][2] * n + c[i][1]) * n + c[i][0]); if (v[i] < 0) return; }
        float[] p = pos.a;
        int a = v[0] * 3, b = v[1] * 3, d = v[2] * 3;
        float ux = p[b] - p[a], uy = p[b + 1] - p[a + 1], uz = p[b + 2] - p[a + 2], wx = p[d] - p[a], wy = p[d + 1] - p[a + 1], wz = p[d + 2] - p[a + 2];
        float nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
        float outward = (axis == 0 ? nx : axis == 1 ? ny : nz) * sign;   // inside corner is the lower one when sign > 0
        if (outward >= 0) { tri.add(v[0], v[1], v[2]); tri.add(v[0], v[2], v[3]); } else { tri.add(v[0], v[2], v[1]); tri.add(v[0], v[3], v[2]); }
    }

    /** Moves each vertex onto the zero level set of the field with a few Newton steps (never more than a cell). */
    private static void project(Field f, float[] p, int vc) {
        final float h = .5f;
        for (int v = 0; v < vc; v++) {
            float x = p[v * 3], y = p[v * 3 + 1], z = p[v * 3 + 2];
            for (int it = 0; it < 2; it++) {
                float val = f.at(x, y, z);
                float gx = f.at(x + h, y, z) - f.at(x - h, y, z), gy = f.at(x, y + h, z) - f.at(x, y - h, z), gz = f.at(x, y, z + h) - f.at(x, y, z - h);
                float g2 = gx * gx + gy * gy + gz * gz;
                if (g2 < 1e-9f) break;
                float k = val * 2f * h / g2; float dx = -k * gx, dy = -k * gy, dz = -k * gz, m = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (m > 1f) { dx /= m; dy /= m; dz /= m; }
                x += dx; y += dy; z += dz;
            }
            p[v * 3] = x; p[v * 3 + 1] = y; p[v * 3 + 2] = z;
        }
    }
}
