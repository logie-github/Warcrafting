package com.acpc.port;

import java.io.FileOutputStream;

/** Builds a humanoid-ish silhouette set, runs the high quality hull at three qualities and checks the outline. */
public final class SurfaceCheck {
    private static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }
    static boolean body(float x, float y) { // x in -1..1 (width), y 0..1 top to bottom
        float cx = Math.abs(x);
        boolean head = ((cx * cx) / .018f + ((y - .09f) * (y - .09f)) / .006f) < 1;
        boolean torso = y > .17f && y < .55f && cx < .19f - (y - .17f) * .06f;
        boolean arm = y > .19f && y < .55f && cx > .2f && cx < .27f + (y - .2f) * .35f && cx > .2f + (y - .2f) * .33f;
        boolean leg = y >= .55f && y < .98f && cx > .02f && cx < .17f;
        return head || torso || arm || leg;
    }
    public static void main(String[] args) throws Exception {
        int w = 512, h = 512;
        VisualHull.Mask[] views = new VisualHull.Mask[4];
        for (int v = 0; v < 4; v++) {
            boolean[] fg = new boolean[w * h]; int[] col = new int[w * h];
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                float nx = (x + .5f) / w * 2 - 1, ny = (y + .5f) / h;
                float sx = (v == 1 || v == 3) ? nx * 2.6f : nx;   // side views are thinner
                fg[y * w + x] = body(sx, ny); col[y * w + x] = 0xff000000 | ((x * 255 / w) << 16) | ((y * 255 / h) << 8) | 0x60;
            }
            views[v] = new VisualHull.Mask(w, h, fg, col);
        }
        VisualHull.Mask[] aligned = ReferenceAlignment.align(views, 512);
        int[] res = {64, 128, 224}; int[] sm = {4, 10, 20};
        for (int q = 0; q < 3; q++) {
            long t0 = System.nanoTime();
            final String[] last = {""};
            SurfaceHull.Result r = SurfaceHull.build(aligned, res[q], sm[q], (stage, f) -> { last[0] = stage; return true; });
            double sec = (System.nanoTime() - t0) / 1e9;
            check(r.triangles.length >= 3000, "mesh too small");
            check(r.uv.length / 2 == r.positions.length / 3 && r.normals.length == r.positions.length, "attribute sizes");
            for (float f : r.positions) check(Float.isFinite(f), "finite positions");
            for (float f : r.uv) check(f >= 0 && f <= 1, "uv range");
            float minY = 9, maxY = -9; for (int i = 1; i < r.positions.length; i += 3) { minY = Math.min(minY, r.positions[i]); maxY = Math.max(maxY, r.positions[i]); }
            check(minY > -.02f && maxY < 1.02f && maxY - minY > .85f, "height " + minY + " " + maxY);
            System.out.println("res " + res[q] + " smooth " + sm[q] + ": " + (r.triangles.length / 3) + " triangles, " + String.format("%.1f", sec) + " s, last stage '" + last[0] + "'");
            if (q == 2) try (FileOutputStream out = new FileOutputStream("/tmp/claude-0/surface_check.glb")) {
                // flat white texture
                java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(64, 64, 1); java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream();
                javax.imageio.ImageIO.write(bi, "png", png);
                RiggedGlbWriter.writeTextured(out, r.positions, r.triangles, r.uv, png.toByteArray(), r.normals);
                try (FileOutputStream raw = new FileOutputStream("/tmp/claude-0/surface_check.xyz")) {
                    java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(r.positions.length * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    for (float f : r.positions) bb.putFloat(f); raw.write(bb.array());
                }
            }
        }
        boolean cancelled = false;
        try { SurfaceHull.build(aligned, 64, 2, (s, f) -> false); } catch (SurfaceHull.CancelledException e) { cancelled = true; }
        check(cancelled, "cancel must stop the build");
        System.out.println("SurfaceCheck passed");
    }
}
