#!/usr/bin/env python3
"""Animated 3D preview page for the launcher's character builder (WebView asset).

usage: make_character_preview.py <wc3 root> <out html>
Bakes the four player characters (Peasant, Peon, Sorceress, Dark Ranger) with Stand / Walk / Action frames
exactly as the game does (tools/make_wc3_meshes.py) and embeds them in one WebGL page.
Page API: setCharacter(i) with i = 0 Peasant, 1 Peon, 2 Sorceress, 3 Dark Ranger; setAnim('stand'|'walk'|'act').
"""
import sys, os, io, json, base64
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import numpy as np
import make_wc3_meshes as W
import render_player_candidates as RP

def main(root, out):
    root = root.rstrip('/') + '/'
    RP.R = root
    data = []
    for k, (label, path, dropg, dropc, prefer) in enumerate(W.MODELS[:4]):
        d = W.build(root, label, path, dropg, dropc)
        img = W.find_tex(root, d['tex_path'], prefer)
        if max(img.size) > 256: img.thumbnail((256, 256))
        b = io.BytesIO(); img.save(b, 'PNG')
        s = 1.0 / d['height']
        seqs = {}
        for key, frames in d['seqs'].items():
            seqs[key] = [base64.b64encode((f * s).astype('<f4').tobytes()).decode() for f in frames]
        data.append(dict(name=label, uv=base64.b64encode(d['UV'].astype('<f4').tobytes()).decode(),
                         idx=base64.b64encode(d['T'].astype('<u2').tobytes()).decode(), n=len(d['P0']),
                         tex='data:image/png;base64,' + base64.b64encode(b.getvalue()).decode(), seqs=seqs))
    tpl = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'character_preview_template.html')).read()
    open(out, 'w').write(tpl.replace('/*DATA*/null', json.dumps(data, separators=(',', ':'))))
    print(os.path.getsize(out) / 1e6, 'MB')

if __name__ == '__main__':
    main(*sys.argv[1:3])
