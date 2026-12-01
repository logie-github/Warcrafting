package com.acpc.port;

import java.io.*;
import java.nio.*;

/** Writes the generator's live-preview snapshots to files so the viewer page can be tested: PreviewDump <dir> */
public final class PreviewDump {
    static int idx = 0;
    static void w(File f, byte[] b) throws Exception { try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); } }
    static byte[] f(float[] a) { ByteBuffer b = ByteBuffer.allocate(a.length * 4).order(ByteOrder.LITTLE_ENDIAN); b.asFloatBuffer().put(a); return b.array(); }
    static byte[] i(int[] a) { ByteBuffer b = ByteBuffer.allocate(a.length * 4).order(ByteOrder.LITTLE_ENDIAN); b.asIntBuffer().put(a); return b.array(); }
    public static void main(String[] a) throws Exception {
        File dir = new File(a[0]); String[] n = {"front", "right", "back", "left"};
        VisualHull.Mask[] raw = new VisualHull.Mask[4];
        for (int k = 0; k < 4; k++) raw[k] = RenderDemo.load(new File(dir, "view_" + n[k] + ".png"));
        VisualHull.Mask[] al = ReferenceAlignment.align(raw, 768);
        SurfaceHull.build(al, 160, 14, .16f, new SurfaceHull.Progress() {
            public boolean update(String s, float fr) { return true; }
            public void mesh(String stage, float[] p, int[] t, float[] c) {
                try {
                    String id = "snap" + (idx++);
                    w(new File(dir, id + ".p"), f(p)); if (t != null) w(new File(dir, id + ".t"), i(t)); if (c != null) w(new File(dir, id + ".c"), f(c));
                    try (PrintWriter pw = new PrintWriter(new File(dir, id + ".txt"))) { pw.print(stage + "|" + (t == null ? "points" : "mesh")); }
                    System.out.println(id + " " + stage + " verts=" + p.length / 3 + (t == null ? "" : " tris=" + t.length / 3));
                } catch (Exception e) { throw new RuntimeException(e); }
            }
        });
    }
}
