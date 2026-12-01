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

    public interface Progress { /** @return false to cancel */ boolean update(String stage, float fraction); }

    public static final class CancelledException extends RuntimeException { CancelledException() { super("Cancelled"); } }

    public static final class Result {
        public final float[] positions, normals, uv;
        public final int[] triangles;
        Result(float[] p, float[] n, float[] uv, int[] t) { positions = p; normals = n; this.uv = uv; triangles = t; }
    }

    private static final int FRONT = 0, RIGHT = 1, BACK = 2, LEFT = 3;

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

    private static final class Field {
        final Cover[] c; final int n;
        Field(Cover[] c, int n) { this.c = c; this.n = n; }
        /** grid coordinates: x, y (down), z in [0, n] */
        float at(float gx, float gy, float gz) {
            float fx = gx / n, fy = 1f - gy / n, fz = gz / n, v = 1f - fy;
            float a = c[FRONT].at(fx, v), b = c[RIGHT].at(1 - fz, v), d = c[BACK].at(1 - fx, v), e = c[LEFT].at(fz, v);
            return Math.min(Math.min(a, b), Math.min(d, e)) - .5f;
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
        if (views == null || views.length != 4) throw new IllegalArgumentException("Four silhouette slots are required");
        for (VisualHull.Mask m : views) if (m == null) throw new IllegalArgumentException("Front, right, back and left silhouettes are required");
        if (resolution < 32 || resolution > 320) throw new IllegalArgumentException("Resolution must be between 32 and 320");
        final int n = resolution, s = n + 1;
        step(progress, "Preparing silhouettes", 0f);
        Cover[] cover = new Cover[4];
        for (int i = 0; i < 4; i++) { cover[i] = new Cover(views[i]); step(progress, "Preparing silhouettes", .05f * (i + 1) / 4f); }
        Field field = new Field(cover, n);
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
        }
        project(field, p, vc);
        // ---- model coordinates, normals, per-triangle texture projection ----
        step(progress, "Projecting the photos", .88f);
        float scaleX = ((float) views[FRONT].width / views[FRONT].height + (float) views[BACK].width / views[BACK].height) * .5f;
        float scaleZ = ((float) views[RIGHT].width / views[RIGHT].height + (float) views[LEFT].width / views[LEFT].height) * .5f;
        float[] mp = new float[p.length];
        for (int v = 0; v < vc; v++) { mp[v * 3] = (p[v * 3] / n - .5f) * scaleX; mp[v * 3 + 1] = 1f - p[v * 3 + 1] / n; mp[v * 3 + 2] = (p[v * 3 + 2] / n - .5f) * scaleZ; }
        float[] vn = new float[mp.length];
        for (int i = 0; i < t.length; i += 3) {
            int a = t[i] * 3, b = t[i + 1] * 3, c = t[i + 2] * 3;
            float ux = mp[b] - mp[a], uy = mp[b + 1] - mp[a + 1], uz = mp[b + 2] - mp[a + 2], wx = mp[c] - mp[a], wy = mp[c + 1] - mp[a + 1], wz = mp[c + 2] - mp[a + 2];
            float nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
            for (int k : new int[]{a, b, c}) { vn[k] += nx; vn[k + 1] += ny; vn[k + 2] += nz; }
        }
        for (int i = 0; i < vn.length; i += 3) { float m = (float) Math.sqrt(vn[i] * vn[i] + vn[i + 1] * vn[i + 1] + vn[i + 2] * vn[i + 2]); if (m > 1e-12f) { vn[i] /= m; vn[i + 1] /= m; vn[i + 2] /= m; } else vn[i + 1] = 1; }
        int tc = t.length / 3;
        float[] op = new float[tc * 9], on = new float[tc * 9], ouv = new float[tc * 6]; int[] ot = new int[tc * 3];
        for (int f = 0; f < tc; f++) {
            int a = t[f * 3] * 3, b = t[f * 3 + 1] * 3, c = t[f * 3 + 2] * 3;
            float nx = vn[a] + vn[b] + vn[c], nz = vn[a + 2] + vn[b + 2] + vn[c + 2];
            // outward directions: front +z, back -z, right -x, left +x
            int view; float az = Math.abs(nz), ax = Math.abs(nx);
            if (az >= ax) view = nz >= 0 ? FRONT : BACK; else view = nx < 0 ? RIGHT : LEFT;
            int[] idx = {a, b, c};
            for (int k = 0; k < 3; k++) {
                int vi = idx[k], o = f * 3 + k;
                op[o * 3] = mp[vi]; op[o * 3 + 1] = mp[vi + 1]; op[o * 3 + 2] = mp[vi + 2];
                on[o * 3] = vn[vi]; on[o * 3 + 1] = vn[vi + 1]; on[o * 3 + 2] = vn[vi + 2];
                float fx = mp[vi] / scaleX + .5f, fz = mp[vi + 2] / scaleZ + .5f, fy = mp[vi + 1];
                float u = view == FRONT ? fx : view == BACK ? 1 - fx : view == RIGHT ? 1 - fz : fz;
                u = Math.max(0f, Math.min(1f, u)); float vv = Math.max(0f, Math.min(1f, 1 - fy));
                ouv[o * 2] = (view % 2 + .001f + .998f * u) * .5f; ouv[o * 2 + 1] = (view / 2 + .001f + .998f * vv) * .5f;
                ot[o] = o;
            }
        }
        step(progress, "Done", 1f);
        return new Result(op, on, ouv, ot);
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
