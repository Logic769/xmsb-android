import struct, sys, collections

def uleb128(d, p):
    r = 0; s = 0
    while True:
        b = d[p]; p += 1
        r |= (b & 0x7f) << s
        if not (b & 0x80): break
        s += 7
    return r, p

def read_string(d, string_ids_off, idx):
    soff = struct.unpack_from('<I', d, string_ids_off + idx*4)[0]
    n, p = uleb128(d, soff)
    return d[p:p+n].decode('utf-8', 'replace')

path = sys.argv[1]
d = open(path,'rb').read()
print('magic', d[:8], 'file_size', struct.unpack_from('<I', d, 32)[0])
(hdr, endian, map_off) = struct.unpack_from('<III', d, 36)
s_size, s_off, t_size, t_off = struct.unpack_from('<IIII', d, 56)
print('string_ids', s_size, 'type_ids', t_size)
cls_size, cls_off = struct.unpack_from('<II', d, 96)
print('class_defs', cls_size, 'percent', 100.0*cls_off/len(d))
# class descriptors
descs = []
for i in range(cls_size):
    cidx = struct.unpack_from('<I', d, cls_off + i*32)[0]
    tidx = struct.unpack_from('<I', d, t_off + cidx*4)[0]
    descs.append(read_string(d, s_off, tidx))
print('sample classes:', descs[:10])
c = collections.Counter()
for x in descs:
    parts = x.lstrip('L').split('/')
    c['/'.join(parts[:3]) if len(parts) > 3 else '/'.join(parts[:2])] += 1
for k, v in c.most_common(40):
    print('%6d %s' % (v, k))
if len(sys.argv) > 2:
    kw = sys.argv[2].lower()
    hits = [x for x in descs if kw in x.lower()]
    print('keyword hits:', len(hits))
    for h in hits[:80]: print(' ', h)
