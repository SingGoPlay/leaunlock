#!/usr/bin/env python3
"""极简 DEX 解析器：列出指定类的全部方法与字段（无需 dexlib/aapt2）。
用法: dexparse.py <dex> <类名片段> [--code]
"""
import sys, struct

def uleb(d, p):
    r = 0; s = 0
    while True:
        b = d[p]; p += 1
        r |= (b & 0x7f) << s
        if not (b & 0x80): break
        s += 7
    return r, p

class Dex:
    def __init__(self, path):
        self.d = open(path, 'rb').read()
        d = self.d
        self.string_ids_size, self.string_ids_off = struct.unpack_from('<II', d, 0x38)
        self.type_ids_size, self.type_ids_off = struct.unpack_from('<II', d, 0x40)
        self.proto_ids_size, self.proto_ids_off = struct.unpack_from('<II', d, 0x48)
        self.field_ids_size, self.field_ids_off = struct.unpack_from('<II', d, 0x50)
        self.method_ids_size, self.method_ids_off = struct.unpack_from('<II', d, 0x58)
        self.class_defs_size, self.class_defs_off = struct.unpack_from('<II', d, 0x60)

    def string(self, i):
        off = struct.unpack_from('<I', self.d, self.string_ids_off + 4 * i)[0]
        _, p = uleb(self.d, off)
        e = self.d.index(b'\x00', p)
        return self.d[p:e].decode('utf-8', 'replace')

    def type(self, i):
        return self.string(struct.unpack_from('<I', self.d, self.type_ids_off + 4 * i)[0])

    def proto(self, i):
        o = self.proto_ids_off + 12 * i
        shorty, ret, params_off = struct.unpack_from('<III', self.d, o)
        ps = []
        if params_off:
            n = struct.unpack_from('<I', self.d, params_off)[0]
            for k in range(n):
                ps.append(self.type(struct.unpack_from('<H', self.d, params_off + 4 + 2 * k)[0]))
        return self.type(ret), ps

    def method(self, i):
        o = self.method_ids_off + 8 * i
        cls, pr, name = struct.unpack_from('<HHI', self.d, o)
        ret, ps = self.proto(pr)
        return self.type(cls), self.string(name), ret, ps

    def field(self, i):
        o = self.field_ids_off + 8 * i
        cls, ty, name = struct.unpack_from('<HHI', self.d, o)
        return self.type(cls), self.string(name), self.type(ty)

    def classes(self):
        for k in range(self.class_defs_size):
            o = self.class_defs_off + 32 * k
            (cls_idx, acc, super_idx, ifaces, src, ann, cdata, sv) = struct.unpack_from('<IIIIIIII', self.d, o)
            yield self.type(cls_idx), cdata

    def class_members(self, cdata_off):
        d = self.d; p = cdata_off
        sf, p = uleb(d, p); inf, p = uleb(d, p)
        dm, p = uleb(d, p); vm, p = uleb(d, p)
        for _ in range(sf + inf):
            _, p = uleb(d, p); _, p = uleb(d, p)
        out = []
        for kind, cnt in (('direct', dm), ('virtual', vm)):
            idx = 0
            for _ in range(cnt):
                diff, p = uleb(d, p); acc, p = uleb(d, p); code, p = uleb(d, p)
                idx += diff
                out.append((kind, idx, acc, code))
        return out

def main():
    dex_path, needle = sys.argv[1], sys.argv[2]
    show_code = '--code' in sys.argv
    dx = Dex(dex_path)
    for name, cdata in dx.classes():
        if needle.lower() not in name.lower(): continue
        print('=' * 70)
        print('CLASS', name)
        if not cdata:
            continue
        for kind, midx, acc, code in dx.class_members(cdata):
            c, mn, ret, ps = dx.method(midx)
            st = 'static ' if acc & 0x8 else ''
            print(f'  [{kind:7s}] {st}{ret} {mn}({", ".join(ps)})  code={"y" if code else "-"}')

if __name__ == '__main__':
    main()
