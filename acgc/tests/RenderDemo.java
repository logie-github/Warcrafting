package com.acpc.port;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import javax.imageio.ImageIO;

/** usage: RenderDemo <dir with view_front/right/back/left.png> — writes mesh_<name>.bin and atlas_<name>.png */
public final class RenderDemo {
    static VisualHull.Mask load(File f) throws Exception {
        BufferedImage bi = ImageIO.read(f); int w = bi.getWidth(), h = bi.getHeight(); int[] px = new int[w * h];
        bi.getRGB(0, 0, w, h, px, 0, w);
        return new VisualHull.Mask(w, h, ReferenceMask.extract(px, w, h, 35), px);
    }
    static void dump(File dir, String name, float[] p, float[] uv, int[] t, VisualHull.Mask[] masks, float[] colors) throws Exception {
        try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(new File(dir, "mesh_" + name + ".bin"))))) {
            int nv = p.length / 3; ByteBuffer b = ByteBuffer.allocate(8 + p.length * 4 + uv.length * 4 + nv * 16 + t.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(nv); b.putInt(t.length / 3); for (float f : p) b.putFloat(f); for (float f : uv) b.putFloat(f);
            for (int i = 0; i < nv * 4; i++) b.putFloat(colors == null ? 1f : colors[i]);
            for (int i : t) b.putInt(i);
            o.write(b.array());
        }
        BufferedImage atlas = new BufferedImage(2048, 2048, BufferedImage.TYPE_INT_ARGB); Graphics2D g = atlas.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        for (int i = 0; i < 4; i++) {
            VisualHull.Mask m = ReferenceAlignment.bleed(masks[i], Math.max(8, masks[i].width / 64));
            BufferedImage panel = new BufferedImage(m.width, m.height, BufferedImage.TYPE_INT_ARGB); panel.setRGB(0, 0, m.width, m.height, m.colors, 0, m.width);
            g.drawImage(panel, (i % 2) * 1024, (i / 2) * 1024, 1024, 1024, null);
        }
        g.setColor(java.awt.Color.WHITE); g.fillRect(2044, 2044, 4, 4);
        g.dispose(); ImageIO.write(atlas, "png", new File(dir, "atlas_" + name + ".png"));
    }
    public static void main(String[] a) throws Exception {
        File dir = new File(a[0]);
        String[] n = {"front", "right", "back", "left"};
        VisualHull.Mask[] raw = new VisualHull.Mask[4];
        for (int i = 0; i < 4; i++) raw[i] = load(new File(dir, "view_" + n[i] + ".png"));
        VisualHull.Mask[] al = ReferenceAlignment.align(raw, 1024);
        // which side order carves more?  (the correct one keeps more consistent volume)
        int c1 = SurfaceHull.build(al, 64, 0, null).triangles.length;
        VisualHull.Mask[] sw = {al[0], al[3], al[2], al[1]};
        int c2 = SurfaceHull.build(sw, 64, 0, null).triangles.length;
        System.out.println("order right/left: " + c1 + "   swapped: " + c2);
        long t0 = System.nanoTime();
        VisualHull.Mesh old = VisualHull.build(al, 96);
        System.out.printf("old voxel hull @96: %d triangles, %.1f s%n", old.triangles.length / 3, (System.nanoTime() - t0) / 1e9);
        dump(dir, "old", old.positions, old.uv, old.triangles, al, null);
        int[][] q = {{160, 14}, {288, 40}}; String[] qn = {"standard", "ultra"};
        for (int k = 0; k < 2; k++) { SurfaceHull.Result r0 = SurfaceHull.build(al, q[k][0], q[k][1], 0f, null); dump(dir, qn[k] + "_boxy", r0.positions, r0.uv, r0.triangles, al, r0.colors); }
        for (int k = 0; k < 2; k++) {
            t0 = System.nanoTime();
            SurfaceHull.Result r = SurfaceHull.build(al, q[k][0], q[k][1], null);
            System.out.printf("new %s grid %d smooth %d: %d triangles, %.1f s%n", qn[k], q[k][0], q[k][1], r.triangles.length / 3, (System.nanoTime() - t0) / 1e9);
            dump(dir, qn[k], r.positions, r.uv, r.triangles, al, r.colors);
        }
    }
}
