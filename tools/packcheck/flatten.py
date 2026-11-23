import re, sys, os
root = sys.argv[1]; prog = sys.argv[2]; out = sys.argv[3]; defines = sys.argv[4:]
seen = set()
def load(path, rel_dir):
    p = os.path.join(root, path.lstrip('/')) if path.startswith('/') else os.path.join(rel_dir, path)
    p = os.path.normpath(p)
    lines = []
    for line in open(p, encoding='utf-8', errors='replace').read().split('\n'):
        m = re.match(r'\s*#include\s+"([^"]+)"(.*)$', line)
        if m and m.group(2).strip():
            # Iris takes the rest of the line as part of the path ("file not found")
            sys.exit('%s: text after #include (Iris cannot resolve it): %s' % (p, line.strip()))
        if m: lines.extend(load(m.group(1), os.path.dirname(p)))
        else: lines.append(line)
    return lines
src = load(prog, root)
# version line -> 450 core + shims; drop #extension lines that glslang dislikes? keep SSBO ext
body = [l for l in src if not l.startswith('#version')]
shim = ['#version 450', '#extension GL_ARB_shader_storage_buffer_object : enable'] + ['#define %s %s' % tuple((d.split('=') + ['1'])[:2]) for d in defines] + [
 'vec4 rtbTex2D(sampler2D s, vec2 c){ return texture(s, c); }', 'vec4 rtbTex2D(sampler2D s, vec2 c, float b){ return texture(s, c, b); }',
 'vec4 rtbTex2DLod(sampler2D s, vec2 c, float l){ return textureLod(s, c, l); }', 'vec4 rtbTex3D(sampler3D s, vec3 c){ return texture(s, c); }',
 '#define texture2DLod rtbTex2DLod', '#define texture2D rtbTex2D', '#define texture3D rtbTex3D',
 'vec4 shadow2DLod(sampler2DShadow s, vec3 c, float l){ return vec4(textureLod(s, c, l)); }',
 'vec4 shadow2D(sampler2DShadow s, vec3 c){ return vec4(texture(s, c)); }',
 '#define gl_FragData rtbFragData', 'layout(location = 0) out vec4 rtbFragData[8];',
 '#define varying in', '#define attribute in']
open(out, 'w').write('\n'.join(shim + body))
